package io.github.kernelpilot.data

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.boot.BootGuard
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.flash.KernelConfigFile
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Props
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.khz
import io.github.kernelpilot.kernel.migrateSaved
import io.github.kernelpilot.profiles.PerAppService
import io.github.kernelpilot.profiles.ProfileControls
import io.github.kernelpilot.scripts.SCRIPT_SIZE_LIMIT
import io.github.kernelpilot.ui.validCustomPath
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal enum class RestoreStatus { RESTORED, UNAVAILABLE, PERMISSION, FAILED }

internal data class RestoreEntry(val status: RestoreStatus, val name: String, val reason: String? = null)

internal data class RestoreResult(
    val entries: List<RestoreEntry>,
    val invalid: String? = null,
    val refreshNotifications: Boolean = false,
    val refreshKernelChecks: Boolean = false,
) {
    val counts = entries.groupingBy { it.status }.eachCount()
}

internal class InvalidBackup(message: String) : IllegalArgumentException(message)

internal class BackupDocument private constructor(val version: Int, val prefs: JsonObject?, val stores: JsonObject?) {
    companion object {
        const val VERSION = 3
        internal const val LIMIT = 4 * 1024 * 1024

        fun read(input: InputStream): BackupDocument {
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > LIMIT) throw InvalidBackup("Backup exceeds 4 MiB")
                bytes.write(buffer, 0, count)
            }
            return try {
                parse(bytes.toByteArray().decodeToString(throwOnInvalidSequence = true))
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw InvalidBackup("Backup is not UTF-8")
            }
        }

        fun parse(source: String): BackupDocument {
            // Bound parser recursion even if the oversize structures are in ignored fields.
            var depth = 0
            var quoted = false
            var escaped = false
            for (char in source) when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                !quoted && (char == '[' || char == '{') -> {
                    if (++depth > 32) throw InvalidBackup("Backup contains too many nested levels")
                }
                !quoted && (char == ']' || char == '}') -> depth--
            }
            val root = try {
                Json.parseToJsonElement(source.removePrefix("\uFEFF")) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: throw InvalidBackup("Expected a JSON backup object")
            val version = (root["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                ?.takeIf { it in 1..VERSION } ?: throw InvalidBackup("Unknown or missing backup version")
            val prefs = root["prefs"] as? JsonObject
            val stores = root["stores"] as? JsonObject
            if (prefs == null && stores == null) throw InvalidBackup("Expected a preferences or stores object")
            // A malformed group should not hide a valid sibling group.
            val malformed = JsonObject(mapOf("" to JsonNull))
            return BackupDocument(version,
                prefs ?: malformed.takeIf { "prefs" in root },
                stores ?: malformed.takeIf { "stores" in root })
        }

        fun encode(prefs: Map<String, String>, stores: JsonObject): ByteArray {
            val root = buildJsonObject {
                put("version", VERSION)
                put("prefs", JsonObject(prefs.mapValues { JsonPrimitive(it.value) }))
                put("stores", stores)
            }
            return AppJson.encodeToString(JsonObject.serializer(), root).encodeToByteArray().also {
                require(it.size <= LIMIT) { "Settings exceed the backup size limit" }
            }
        }
    }
}

/** App settings archive. Restore saves configuration and only queries capabilities on the target. */
internal class SettingsBackup(private val graph: AppGraph) {
    private val lock = Mutex()

    suspend fun export(output: OutputStream) = withContext(Dispatchers.IO) {
        lock.withLock {
            val prefs = graph.settings.export()
            val (kernel, url) = KernelUpdates.exportConfiguration(graph)
            val (library, tiles) = graph.scripts.backupSnapshot()
            val stores = buildJsonObject {
                put("boot", buildJsonObject {
                    put("values", JsonObject(graph.boot.value.values.mapValues { JsonPrimitive(it.value) }))
                })
                put("custom", AppJson.encodeToJsonElement(CustomTunables.serializer(), graph.custom.value))
                put("profiles", AppJson.encodeToJsonElement(ProfilesConfig.serializer(), graph.profiles.value))
                put("props", AppJson.encodeToJsonElement(PropConfig.serializer(),
                    PropConfig(props = graph.propertyEditor.exportConfiguration())).let {
                        buildJsonObject { put("props", (it as JsonObject).getValue("props")) }
                    })
                put("governor_profiles", AppJson.encodeToJsonElement(GovernorProfiles.serializer(), graph.governorProfiles.value))
                put("tiles", buildJsonObject {
                    put("library", JsonObject(library.mapValues { JsonPrimitive(it.value) }))
                    put("configured", JsonObject(tiles.mapKeys { it.key.toString() }.mapValues {
                        AppJson.encodeToJsonElement(ScriptTileConfig.serializer(), it.value)
                    }))
                })
                put("kernel_source", buildJsonObject {
                    put("kernel", kernel?.let { AppJson.encodeToJsonElement(KernelSource.serializer(), it) } ?: JsonNull)
                    put("configUrl", url?.let(::JsonPrimitive) ?: JsonNull)
                })
            }
            output.write(BackupDocument.encode(prefs, stores))
        }
    }

    suspend fun restore(input: InputStream): RestoreResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val document = try {
                BackupDocument.read(input)
            } catch (e: InvalidBackup) {
                return@withLock RestoreResult(emptyList(), invalid = e.message)
            }
            val report = RestoreReport()
            val target = Target()
            var bootStoreReplaced = false
            val bootPreferences = mutableMapOf<Pref<*>, Any>()
            var refreshNotifications = false
            var refreshKernelChecks = false
            document.prefs?.let { values ->
                report.group("Application preferences") {
                    val decoded = preferences(values)
                    for (pref in listOf(Settings.bootEnabled, Settings.bootProtection, Settings.bootDelaySec)) {
                        decoded.remove(pref)?.let { bootPreferences[pref] = it }
                    }
                    graph.settings.restore(decoded)
                    refreshNotifications = decoded.keys.any { it == Settings.tempNotification || it == Settings.batteryService }
                    refreshKernelChecks = Settings.dailyKernelCheck in decoded
                    for ((pref, value) in decoded) {
                        val missing = preferencePermission(pref, value)
                        if (missing == null) restored(pref.key.name)
                        else add(RestoreStatus.PERMISSION, pref.key.name, missing)
                    }
                }
            }

            document.stores?.forEach { (name, value) ->
                report.group(name.ifBlank { "Configuration stores" }) {
                    val group = value as? JsonObject ?: invalid("Expected a configuration object")
                    when (name) {
                        "boot" -> bootStoreReplaced = restoreBoot(group, target, document.version)
                        "custom" -> restoreCustom(group, target)
                        "profiles" -> restoreProfiles(group, target, document.version)
                        "props" -> restoreProperties(group, target)
                        "governor_profiles" -> restoreGovernors(group, target)
                        "tiles" -> restoreTiles(group, document.version)
                        "kernel_source" -> {
                            restoreKernelSource(group, document.version)
                            refreshKernelChecks = true
                        }
                        else -> add(RestoreStatus.UNAVAILABLE, name, "Unknown configuration group")
                    }
                }
            }
            report.group("Apply on boot preferences") {
                if (bootPreferences[Settings.bootEnabled] == true && !graph.settings.get(Settings.bootEnabled)) {
                    val guardLatched = graph.settings.get(Settings.bootStrikes) >= BootGuard.MAX_STRIKES ||
                        graph.settings.get(Settings.bootDisabledReason).isNotBlank()
                    if (guardLatched || !bootStoreReplaced) {
                        bootPreferences.remove(Settings.bootEnabled)
                        add(RestoreStatus.UNAVAILABLE, Settings.bootEnabled.key.name,
                            if (guardLatched) "Boot-loop protection is active on this device"
                            else "Review the target's saved entries before enabling apply on boot")
                    }
                }
                graph.settings.restore(bootPreferences)
                bootPreferences.keys.forEach { restored(it.key.name) }
            }
            RestoreResult(report.entries, refreshNotifications = refreshNotifications, refreshKernelChecks = refreshKernelChecks)
        }
    }

    private fun RestoreReport.preferences(values: JsonObject): MutableMap<Pref<*>, Any> {
        val known = portablePreferences.associateBy { it.key.name }
        val internal = Settings.ALL.mapTo(HashSet()) { it.key.name } - known.keys
        val decoded = mutableMapOf<Pref<*>, Any>()
        for ((key, element) in values) {
            val pref = known[key]
            if (pref == null) {
                if (key !in internal) add(if (key.isEmpty()) RestoreStatus.FAILED else RestoreStatus.UNAVAILABLE,
                    key.ifEmpty { "Application preferences" }, "Unknown preference or malformed preference group")
                continue
            }
            val value = (element as? JsonPrimitive).backupString()?.let { decodePreference(pref, it) }
            if (value == null) failed(key, "Wrong type or value outside the supported range")
            else decoded[pref] = value
        }
        return decoded
    }

    private suspend fun preferencePermission(pref: Pref<*>, value: Any): String? = when {
        value != true -> null
        pref == Settings.perAppService && !PerAppService.isAllowed(graph.app) -> "Enable the KernelPilot accessibility service"
        pref == Settings.perAppService && !graph.priv.isRoot -> "Per-app automation requires root access"
        (pref == Settings.tempNotification || pref == Settings.batteryService ||
            pref in batteryNotificationPreferences && graph.settings.get(Settings.batteryService)) &&
            !NotificationManagerCompat.from(graph.app).areNotificationsEnabled() ->
            if (Build.VERSION.SDK_INT >= 33 && graph.app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) "Grant notification permission" else "Enable notifications for KernelPilot"
        else -> null
    }

    private suspend fun RestoreReport.restoreBoot(group: JsonObject, target: Target, version: Int): Boolean {
        val values = tunableValues(group.obj("values"), "Apply on boot")
        val live = target.controls(values.keys, perApp = false)
        val accepted = mutableMapOf<String, String>()
        for ((id, raw) in values) {
            val item = live[id]
            val value = if (version == 1) item?.spec?.migrateSaved(raw) ?: raw else raw
            val issue = target.check(item, value, boot = true)
            if (issue == null) accepted[id] = value
            else add(issue.first, "Apply on boot / $id", issue.second)
        }
        for (id in incompatibleLimits(accepted, live)) {
            accepted.remove(id)
            add(RestoreStatus.UNAVAILABLE, "Apply on boot / $id", "Minimum frequency exceeds maximum")
        }
        val replace = entries.isEmpty()
        if (replace || accepted.isNotEmpty()) graph.boot.restore {
            if (replace) BootConfig(accepted, accepted)
            else it.copy(values = it.values + accepted, imported = it.imported + accepted)
        }
        accepted.keys.forEach { restored("Apply on boot / $it") }
        if (replace && accepted.isEmpty()) restored("Apply on boot")
        return replace
    }

    private suspend fun RestoreReport.restoreCustom(group: JsonObject, target: Target) {
        val items = linkedMapOf<String, CustomTunable>()
        for ((index, element) in group.array("items").withIndex()) {
            val obj = element as? JsonObject
            val path = (obj?.get("path") as? JsonPrimitive).backupString().orEmpty()
            val label = if (obj?.containsKey("label") == true) (obj["label"] as? JsonPrimitive).backupString()
                else path.substringAfterLast('/')
            val saved = obj?.get("savedValue")?.takeUnless { it == JsonNull }
            val value = (saved as? JsonPrimitive).backupString()
            if (path.length > 1024 || path != path.trim() || "//" in path || !validCustomPath(path) ||
                label == null || !backupLabel(label) || saved != null && (value == null || !validBackupValue(value)) ||
                path in items) {
                failed("Custom tunable #${index + 1}", "Invalid or duplicate path, name or saved value")
                continue
            }
            items[path] = CustomTunable(path, label, value, imported = true)
        }
        val replace = entries.isEmpty()
        val paths = items.keys.chunked(128).flatMap { graph.io.canonicalPaths(it).entries }.associate { it.key to it.value }
        val writable = if (target.rooted) graph.io.writable(paths.values.filter(::validCustomPath)) else emptySet()
        if (replace || items.isNotEmpty()) graph.custom.restore { old ->
            val existing = old.items.associateBy { it.path }
            val incoming = items.values.map { item ->
                existing[item.path]?.takeIf { it.label == item.label && it.savedValue == item.savedValue } ?: item
            }
            CustomTunables(if (replace) incoming else old.items.filter { it.path !in items } + incoming)
        }
        for ((path, _) in items) when {
            !target.rooted -> add(RestoreStatus.PERMISSION, path, "Definition saved for review; root is needed to validate writes")
            paths[path] !in writable -> add(RestoreStatus.UNAVAILABLE, path, "Definition saved; node missing or read-only")
            else -> restored(path, "Definition saved for manual review")
        }
        if (replace && items.isEmpty()) restored("Custom tunables")
    }

    private suspend fun RestoreReport.restoreProfiles(group: JsonObject, target: Target, version: Int) {
        val profiles = linkedMapOf<String, AppProfile>()
        val assignments = linkedMapOf<String, String>()
        for ((index, element) in group.array("profiles").withIndex()) {
            val obj = element as? JsonObject
            val name = (obj?.get("name") as? JsonPrimitive).backupString()
            if (name == null || !backupLabel(name, 40) || name in profiles) {
                failed("Profile #${index + 1}", "Invalid or duplicate profile name")
                continue
            }
            val profile = obj ?: continue
            val kernel = if ("kernel" !in profile) emptyMap() else
                (profile["kernel"] as? JsonObject)?.let { tunableValues(it, name) }
                    ?: emptyMap<String, String>().also { failed(name, "Invalid kernel component group") }
            val special = specialParams(profile["special"], name)
            profiles[name] = AppProfile(name, kernel, special, imported = true, reviewRequired = true)
        }
        for ((pkg, element) in group.obj("assignments")) {
            val name = (element as? JsonPrimitive).backupString()
            if (pkg.length > 255 || !packageId.matches(pkg) || pkg == graph.app.packageName || name !in profiles) {
                failed(pkg, "Invalid application or unknown profile")
                continue
            }
            assignments[pkg] = checkNotNull(name)
        }
        val replace = entries.none { it.status == RestoreStatus.FAILED }
        val live = target.controls(profiles.values.flatMap { it.kernel.keys }.toSet(), perApp = true)
        val previous = graph.profiles.value
        val existing = previous.profiles.associateBy { it.name }
        val newlyAssigned = assignments.filter { (pkg, name) -> previous.assignments[pkg] != name }.values.toSet()
        val normalized = profiles.values.map { profile ->
            val kernel = profile.kernel.mapValues { (id, raw) ->
                val item = live[id]
                if (version == 1) item?.spec?.migrateSaved(raw) ?: raw else raw
            }
            val conflicts = incompatibleLimits(kernel, live)
            for ((id, value) in kernel) {
                val issue = if (id in conflicts) RestoreStatus.UNAVAILABLE to "Minimum frequency exceeds maximum"
                    else target.check(live[id], value)
                if (issue == null) restored("${profile.name} / $id", "Saved for profile review")
                else add(issue.first, "${profile.name} / $id", "${issue.second}; override kept inactive")
            }
            val same = existing[profile.name]?.takeIf { it.kernel == kernel && it.special == profile.special }
            val incoming = if (same != null) {
                val newAssignment = profile.name in newlyAssigned
                same.copy(imported = same.imported || newAssignment, reviewRequired = same.reviewRequired || newAssignment)
            } else profile.copy(kernel = kernel)
            restored(profile.name, if (incoming.reviewRequired) "Review and save the profile before activation" else null)
            incoming
        }
        for ((pkg, _) in assignments) {
            val installed = try {
                @Suppress("DEPRECATION")
                graph.app.packageManager.getApplicationInfo(pkg, 0).enabled
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
            if (installed) restored(pkg, "Profile assignment")
            else add(RestoreStatus.UNAVAILABLE, pkg, "Assignment saved; application is missing or disabled")
        }
        if (replace || normalized.isNotEmpty() || assignments.isNotEmpty()) graph.profiles.restore { old ->
            val retained = if (replace) emptyList() else old.profiles.filter { it.name !in profiles }
            ProfilesConfig(retained + normalized, if (replace) assignments else old.assignments + assignments)
        }
        if (replace && profiles.isEmpty()) restored("Per-app profiles")
    }

    private fun RestoreReport.specialParams(element: JsonElement?, profile: String): SpecialParams {
        if (element == null) return SpecialParams()
        val obj = element as? JsonObject ?: return SpecialParams().also { failed(profile, "Invalid device settings") }
        fun <T> read(name: String, decode: (JsonPrimitive) -> T?): T? {
            val value = obj[name]?.takeUnless { it == JsonNull } ?: return null
            return (value as? JsonPrimitive)?.let(decode)
                ?: null.also { failed("$profile / $name", "Invalid Android setting") }
        }
        fun bool(name: String) = read(name) { if (it.isString) null else it.content.toBooleanStrictOrNull() }
        fun int(name: String, range: IntRange) = read(name) {
            if (it.isString) null else it.intOrNull?.takeIf { number -> number in range }
        }
        return SpecialParams(
            wifi = bool("wifi"), batterySaver = bool("batterySaver"), locationMode = int("locationMode", 0..3),
            resolution = read("resolution") {
                it.backupString()?.takeIf { value -> value == "reset" || resolution.matches(value) }
            },
            density = read("density") { it.takeUnless(JsonPrimitive::isString)?.intOrNull?.takeIf { dpi -> dpi == 0 || dpi in 72..1000 } },
            orientation = int("orientation", 0..3),
            brightnessPercent = int("brightnessPercent", 0..100),
            refreshRateHz = read("refreshRateHz") {
                it.takeUnless(JsonPrimitive::isString)?.floatOrNull?.takeIf { hz -> hz.isFinite() && hz > 0f }
            },
            forceRefreshRate = bool("forceRefreshRate") ?: true,
        )
    }

    private suspend fun RestoreReport.restoreProperties(group: JsonObject, target: Target) {
        val saved = linkedMapOf<String, SavedProp>()
        for ((name, element) in group.obj("props")) {
            val obj = element as? JsonObject
            val value = (obj?.get("value") as? JsonPrimitive).backupString()
            val persist = (obj?.get("onBoot") as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()
            if (!Props.validName(name) || value == null || value.length > 4096 || !Props.validValue(value) || persist == null) {
                failed(name, "Invalid property name, value or persistence flag")
            } else saved[name] = SavedProp(value, persist)
        }
        val replace = entries.isEmpty()
        if (replace || saved.isNotEmpty()) graph.propertyEditor.importConfiguration(saved, replace)
        for (name in saved.keys) {
            if (target.rooted) restored(name, "Property draft saved; review and apply it in System properties")
            else add(RestoreStatus.PERMISSION, name, "Property draft saved; applying it requires root")
        }
        if (replace && saved.isEmpty()) restored("System properties")
    }

    private suspend fun RestoreReport.restoreGovernors(group: JsonObject, target: Target) {
        val presets = linkedMapOf<String, Map<String, String>>()
        for ((name, element) in group.obj("profiles")) {
            if (!backupLabel(name, 40) || element !is JsonObject) failed(name, "Invalid governor preset")
            else presets[name] = tunableValues(element, name).filterKeys { id ->
                val valid = id.startsWith("cpu.") && (id.endsWith(".gov") || ".gov." in id)
                if (!valid) failed("$name / $id", "Expected a CPU governor setting")
                valid
            }
        }
        val replace = entries.isEmpty()
        val live = target.controls(presets.values.flatMap { it.keys }.toSet(), perApp = false)
        for ((name, values) in presets) for ((id, value) in values) {
            val issue = target.check(live[id], value)
            if (issue != null) add(issue.first, "$name / $id", "${issue.second}; preset kept for review")
        }
        if (replace || presets.isNotEmpty()) graph.governorProfiles.restore {
            val imported = if (replace) presets.keys else it.imported + presets.keys
            GovernorProfiles(if (replace) presets else it.profiles + presets, imported)
        }
        if (presets.isEmpty() && replace) restored("CPU governor presets")
        else presets.keys.forEach { restored(it, "Governor preset") }
    }

    private suspend fun RestoreReport.restoreTiles(group: JsonObject, version: Int) {
        val library = linkedMapOf<String, String>()
        val configured = linkedMapOf<Int, ScriptTileConfig>()
        val legacyDigests = if (version < 3) mutableMapOf<Int, String>() else null
        if (legacyDigests != null) {
            val slots = group.array("scripts")
            if (slots.size > QuickTiles.CAPACITY) invalid("Too many Quick Settings tiles")
            val digests = group["digests"] as? JsonObject
            for ((slot, entry) in slots.withIndex()) {
                if (entry == JsonNull) continue
                val script = (entry as? JsonPrimitive).backupString()
                if (script == null || !graph.scripts.validFilename(script)) {
                    failed("Quick Settings tile ${slot + 1}", "Invalid script name")
                    continue
                }
                configured[slot] = ScriptTileConfig(script, script.removeSuffix(".sh"))
                (digests?.get(slot.toString()) as? JsonPrimitive).backupString()?.let { legacyDigests[slot] = it }
            }
        } else {
            for ((name, value) in group.obj("library")) {
                val content = (value as? JsonPrimitive).backupString()
                if (!graph.scripts.validFilename(name) || content == null ||
                    content.length > SCRIPT_SIZE_LIMIT || '\u0000' in content
                ) failed(name, "Invalid script name or contents")
                else library[name] = content
            }
            for ((key, value) in group.obj("configured")) {
                val slot = key.toIntOrNull()?.takeIf { it in QuickTiles.slots && it.toString() == key }
                val tile = runCatching { AppJson.decodeFromJsonElement(ScriptTileConfig.serializer(), value) }.getOrNull()
                if (slot == null || tile == null || !tile.filenames.all(graph.scripts::validFilename) ||
                    !ScriptTileConfig.validName(tile.name)
                ) failed("Quick Settings tile ($key)", "Invalid tile configuration")
                else configured[slot] = tile
            }
        }

        graph.scripts.restoreBackup(library, configured, legacyDigests,
            scriptRestored = { original, saved ->
                restored(original, if (original == saved) "Script saved" else "Script saved as $saved")
            },
            tileRestored = { requested, saved, tile ->
                val label = "Quick Settings tile ${requested + 1} / ${tile.name}"
                when {
                    saved == null -> add(RestoreStatus.UNAVAILABLE, label, "All tile components are configured")
                    !tile.filenames.all(graph.scripts::available) ->
                        add(RestoreStatus.UNAVAILABLE, label, "Assignment saved; script is missing")
                    tile.reviewRequired ->
                        add(RestoreStatus.UNAVAILABLE, label, "Assignment saved; review it in Scripts Manager")
                    else -> restored(label, if (requested == saved) null else "Saved to tile ${saved + 1}")
                }
            },
        )
    }

    private suspend fun RestoreReport.restoreKernelSource(group: JsonObject, version: Int) {
        val kernel = group["kernel"] ?: invalid("Missing kernel source")
        val source = if (kernel == JsonNull) null else AppJson.decodeFromJsonElement(KernelSource.serializer(), kernel)
        val url = group["configUrl"]?.takeUnless { it == JsonNull }?.let {
            (it as? JsonPrimitive).backupString()?.takeIf(::httpsUrl) ?: invalid("Invalid kernel update URL")
        }
        if (source != null) {
            val cfg = KernelUpdates.validate(KernelConfigFile(configUrl = url, kernel = source))
            require(httpsUrl(cfg.kernel.url) && (source.changelogUrl == null || httpsUrl(source.changelogUrl)) &&
                backupLabel(source.name) && backupLabel(source.version)) { "Invalid kernel source fields" }
        }
        // Version 1 had no URL in the archive. Keep a local URL only for the same source.
        val (previous, previousUrl) = KernelUpdates.exportConfiguration(graph)
        KernelUpdates.restoreConfiguration(source, if (version == 1 && source == previous) previousUrl else url, graph)
        restored("Kernel update source")
    }

    private fun RestoreReport.tunableValues(values: JsonObject, group: String): Map<String, String> = buildMap {
        for ((id, element) in values) {
            val value = (element as? JsonPrimitive).backupString()
            if (!tunableId.matches(id) || value == null || !validBackupValue(value))
                failed("$group / $id", "Invalid tunable identifier or value")
            else put(id, value)
        }
    }

    private inner class Target {
        val rooted get() = graph.priv.isRoot
        private var known: List<io.github.kernelpilot.kernel.TunableSpec>? = null

        suspend fun controls(ids: Set<String>, perApp: Boolean): Map<String, Tunable> {
            if (!rooted || ids.isEmpty()) return emptyMap()
            return onLane(Lane.DISCOVERY) {
                graph.io.fresh {
                    val groups = if (perApp) ids.map { ProfileControls.forId(it) ?: ProfileControls.BUS }.distinct()
                        .flatMap { it.specs(graph) } else emptyList()
                    val missing = ids - groups.mapTo(HashSet()) { it.id }
                    val fallback = if (missing.isEmpty()) emptyList() else known
                        ?: graph.discoverAll().also { known = it }
                    val specs = (groups + fallback).distinctBy { it.id }.filter {
                        it.id in ids && (it.allowBoot || perApp && it.perAppOnly) && !it.deferred &&
                            !it.readOnly && !it.writeOnly
                    }
                    graph.tunables.load(specs).associateBy { it.spec.id }
                }
            }
        }

        fun check(item: Tunable?, value: String, boot: Boolean = false): Pair<RestoreStatus, String>? {
            if (!rooted || item?.availability == Availability.NEEDS_ROOT) return RestoreStatus.PERMISSION to "Root access required"
            if (item == null) return RestoreStatus.UNAVAILABLE to "No matching target interface"
            val validation = graph.tunables.validatePortable(item, value, boot)
            return if (validation is Validation.Invalid) RestoreStatus.UNAVAILABLE to validation.reason else null
        }
    }

    private companion object {
        val resolution = Regex("""[1-9][0-9]{2,4}x[1-9][0-9]{2,4}""")
        val batteryNotificationPreferences = setOf(Settings.chargingWatts, Settings.idleDrainAlert)

        fun httpsUrl(value: String): Boolean = value.length <= 2048 && runCatching {
            val uri = URI(value)
            uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null
        }.getOrDefault(false)
    }
}

internal fun incompatibleLimits(values: Map<String, String>, live: Map<String, Tunable>): Set<String> = buildSet {
    for ((id, value) in values) {
        val maximum = live[id]?.spec?.takeIf { it.isMax } ?: continue
        val minimumId = maximum.pairId ?: continue
        val minimum = live[minimumId]?.spec ?: continue
        val minValue = values[minimumId]?.toLongOrNull()?.let(minimum::khz) ?: continue
        val maxValue = value.toLongOrNull()?.let(maximum::khz) ?: continue
        if (minValue > maxValue) {
            add(id)
            add(minimumId)
        }
    }
}

private fun invalid(reason: String): Nothing = throw InvalidBackup(reason)
private fun JsonObject.obj(key: String) = this[key] as? JsonObject ?: invalid("Expected a $key object")
private fun JsonObject.array(key: String) = this[key] as? JsonArray ?: invalid("Expected a $key list")

private class RestoreReport {
    val entries = mutableListOf<RestoreEntry>()

    fun add(status: RestoreStatus, name: String, reason: String?) {
        entries += RestoreEntry(status, name.filterNot(Char::isISOControl).take(260), reason)
    }

    fun restored(name: String, reason: String? = null) = add(RestoreStatus.RESTORED, name, reason)
    fun failed(name: String, reason: String) = add(RestoreStatus.FAILED, name, reason)

    suspend fun group(name: String, read: suspend RestoreReport.() -> Unit) {
        val group = RestoreReport()
        try {
            group.read()
            entries += group.entries
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            entries += group.entries.filter { it.status == RestoreStatus.FAILED }
            failed(name, when (e) {
                is SerializationException -> "Invalid entry type or missing required field"
                is java.io.IOException -> "Could not read or save this configuration"
                else -> e.message?.take(160) ?: "Could not restore this configuration"
            })
        }
    }
}
