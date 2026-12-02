package io.github.kernelpilot.kernel

import android.os.Build
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import java.io.IOException
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Discovers the scenes shipped with the ROM. The kernel exports the numeric selector only. */
internal object XiaomiThermalProfiles {
    const val tunableId = "misc.xiaomi_thermal_profile"
    const val selector = KernelIo.XIAOMI_THERMAL_SELECTOR
    private const val mapLimit = 32 * 1024
    private const val overrideDirectory = "/data/vendor/thermal/config"
    private val directories = listOf("/odm/etc", "/vendor/etc", "/system/etc")
    private val entry = Regex("""\[\s*(\d{1,4})\s*:\s*(thermal-[\w.-]+\.conf)\s*]""")
    private val deviceName = Regex("[A-Za-z0-9_-]+")
    private val regionalMapName = Regex("thermal-[A-Za-z0-9_-]+\\.conf")
    private val standardKey = "thermalopenssl.h".toByteArray()
    // Xiaomi Pad 8 Pro's documented second mi_thermald map format.
    private val alternateKey = "6bc1bee22e409f96e93d7e117393172a".hexToByteArray()

    /** Automatic switches require a writable selector. The manual menu also supports mode quirks. */
    suspend fun profileSpec(io: KernelIo): TunableSpec? =
        if (!io.isXiaomiThermalProfileWritable()) null else spec(io)?.copy(
            perAppOnly = true, requiresWritablePath = true,
            writer = Writer { access, _, value -> writeProfile(access, value, allowModeWorkaround = false) },
        )

    /** The ROM may be running a valid scene that its user-facing map does not advertise. */
    fun restoreSpec(spec: TunableSpec): TunableSpec =
        if (spec.id == tunableId) spec.copy(
            kind = ValueKind.INT, staticChoices = emptyList(), range = -1L..Int.MAX_VALUE.toLong(),
        ) else spec

    suspend fun spec(io: KernelIo, device: String? = Build.DEVICE, hardwareVersion: String? = null): TunableSpec? =
        withContext(Dispatchers.IO) {
            val current = io.readMany(listOf(selector), bounded = true)[selector]?.toIntOrNull()
                ?.takeIf { it >= -1 } ?: return@withContext null
            val sources = listOf(overrideDirectory) + directories
            val inventory = sources.associateWith { io.list(it).toSet() }
            val shipped = inventory.values.flatten().toSet()
            val region = regionalMap(io, inventory, hardwareVersion)
            val deviceMaps = device?.takeIf(deviceName::matches)?.let {
                listOf("thermal-map-$it.conf", "thermal-engine-map-$it.conf")
            }.orEmpty()
            val commonMaps = listOf("thermal-odm-map.conf", "thermal-map.conf", "thermal-engine-map.conf")
            val legacyMap = shipped.filter { it.matches(Regex("thermal-engine-[0-9]+-map\\.conf")) }.singleOrNull()
            val mapName = (listOfNotNull(region) + deviceMaps + commonMaps + listOfNotNull(legacyMap)).firstOrNull { it in shipped }
            val mapDirectory = sources.firstOrNull { mapName in inventory.getValue(it) }
            val map = if (mapDirectory == null) emptyMap() else readMap(io, "$mapDirectory/$mapName")?.let(::decodeMap).orEmpty()
            val available = map.filterValues { it in shipped }
            val hasNamedProfiles = available.isNotEmpty()
            val names = available.mapValues { (_, file) -> name(file, device) }
            val duplicates = names.values.groupingBy { it }.eachCount()
            val labels = names.map { (id, name) ->
                id.toString() to if ((duplicates[name] ?: 0) > 1) "$name ($id)" else name
            }.toMap().toMutableMap()
            labels["-1"] = "Default"
            labels.putIfAbsent(current.toString(), map[current]?.let { name(it, device) } ?: "Profile $current")
            TunableSpec(
                tunableId, selector,
                if (hasNamedProfiles) "Thermal profile" else "Thermal profile ID",
                if (hasNamedProfiles) ValueKind.CHOICE else ValueKind.INT,
                "Thermal profiles",
                staticChoices = available.keys.sorted().map(Int::toString),
                valueLabels = if (hasNamedProfiles) labels else emptyMap(),
                range = if (hasNamedProfiles) null else -1L..Int.MAX_VALUE.toLong(),
                order = 580,
                note = if (hasNamedProfiles) "The device may change profiles automatically when apps or system modes change."
                    else "The kernel reports the active ID. Enter a profile ID supported by your device.",
                writer = Writer { access, _, value -> writeProfile(access, value) },
                allowBoot = false,
            )
        }

    private suspend fun writeProfile(io: KernelIo, value: String, allowModeWorkaround: Boolean = true): WriteOutcome {
        when (val outcome = io.writeXiaomiThermalProfile(value, allowModeWorkaround)) {
            is WriteOutcome.Applied -> return if (outcome.effective == null)
                WriteOutcome.Failed("The thermal selector accepted the write but its active profile could not be read back")
                else outcome
            is WriteOutcome.Failed -> {
                val denied = listOf("permission denied", "operation not permitted", "read-only file system")
                    .any { outcome.reason.contains(it, ignoreCase = true) }
                if (!denied) return outcome

                val path = q(io.file(selector).path)
                val access = io.priv.run(
                    "stat -L -c 'mode %a, owner %u:%g' $path 2>/dev/null; id -Z 2>/dev/null",
                    timeoutMs = 2000,
                ).out.filter(String::isNotBlank).joinToString(", ")
                val details = if (access.isBlank()) "" else " ($access)"
                return outcome.copy(reason = "Thermal selector write denied$details. ${outcome.reason.lineSequence().first()}")
            }
            else -> return outcome
        }
    }

    // Newer mi_thermald selects a regional scene table by the board hardware version.
    private suspend fun regionalMap(io: KernelIo, inventory: Map<String, Set<String>>, hardwareVersion: String?): String? {
        val filename = "thermal-region-map.conf"
        val directory = directories.firstOrNull { filename in inventory.getValue(it) } ?: return null
        val version = hardwareVersion ?: io.priv.run("getprop ro.boot.hwversion", timeoutMs = 2000)
            .takeIf { it.ok }?.text?.trim()
        if (version.isNullOrBlank()) return null
        val raw = readMap(io, "$directory/$filename") ?: return null
        return decode(raw) { contents ->
            contents.lineSequence().firstNotNullOfOrNull { line ->
                val prefix = line.substringBefore(':').trim()
                val map = line.substringAfter(':', "").substringBefore('#').trim()
                map.takeIf { prefix.isNotEmpty() && version.startsWith(prefix) && regionalMapName.matches(it) }
            }
        }
    }

    private suspend fun readMap(io: KernelIo, path: String): ByteArray? {
        val file = io.file(path)
        try {
            if (file.isFile) return file.inputStream().use { input ->
                val data = ByteArray(mapLimit + 1)
                var size = 0
                while (size < data.size) {
                    val count = input.read(data, size, data.size - size)
                    if (count < 0) break
                    size += count
                }
                data.copyOf(size).takeIf { it.size <= mapLimit }
            }
        } catch (_: IOException) {
            // SELinux may require the existing root shell to read the ROM's config.
        } catch (_: SecurityException) {
            // Fall back to root.
        }
        if (!io.priv.isRoot) return null
        val operand = q(file.path)
        val hex = io.priv.run("[ -f $operand ] && od -An -v -N${mapLimit + 1} -tx1 $operand", timeoutMs = 2000)
            .takeIf { it.ok }?.text?.filterNot(Char::isWhitespace) ?: return null
        return hex.takeIf { it.length in 2..(mapLimit * 2) }?.let { runCatching { it.hexToByteArray() }.getOrNull() }
    }

    internal fun decodeMap(data: ByteArray): Map<Int, String> = decode(data) { text ->
        text.lineSequence().flatMap { line ->
            entry.findAll(line.substringBefore('#').substringBefore("//"))
        }.associate { match -> match.groupValues[1].toInt() to match.groupValues[2] }.takeIf { it.isNotEmpty() }
    }.orEmpty()

    private fun <T : Any> decode(data: ByteArray, parse: (String) -> T?): T? {
        parse(data.decodeToString())?.let { return it }
        if (data.isEmpty() || data.size % 16 != 0) return null
        return listOf(standardKey, alternateKey).firstNotNullOfOrNull { key ->
            runCatching {
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key))
                parse(cipher.doFinal(data).decodeToString())
            }.getOrNull()
        }
    }

    private fun name(file: String, device: String?): String {
        val stem = file.removeSuffix(".conf").removePrefix("thermal-").removePrefix("engine-")
            .removePrefix("gl-").removePrefix("india-").lowercase(Locale.ROOT)
        val variant = if (device != null) stem.removeSuffix("-$device") else stem
        val prefix = when {
            variant.startsWith("per-") -> "Performance · "
            variant.startsWith("hp-") -> "High performance · "
            else -> ""
        }
        val profile = variant.removePrefix("per-").removePrefix("hp-")
        return prefix + when (profile) {
            "normal" -> "Balanced"
            "high" -> "High"
            "nolimits" -> "No Limits (Dynamic)"
            "phone" -> "Phone call"
            "arvr" -> "AR / VR"
            "sgame" -> "Gaming (SGame)"
            "tgame" -> "Gaming (TGame)"
            "mgame" -> "Gaming (MGame)"
            "cgame" -> "Gaming (CGame)"
            "class0" -> "Gaming (Class 0)"
            "pubgmhd" -> "PUBG Mobile HD"
            "yuanshen" -> "Genshin Impact"
            "xingtie" -> "Honkai: Star Rail"
            "highfps" -> "High frame rate"
            "youtube", "youtobe" -> "YouTube"
            "videochat" -> "Video call"
            "dolbyvision" -> "Dolby Vision"
            "nightvideo" -> "Night video"
            "4k" -> "4K video"
            "8k" -> "8K video"
            "huanji" -> "Device migration"
            "chg-only" -> "Charging only"
            else -> profile.replace('-', ' ').replaceFirstChar { it.titlecase(Locale.ROOT) }
        }
    }
}
