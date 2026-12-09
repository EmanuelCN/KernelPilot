package io.github.kernelpilot.scripts

import android.content.Context
import android.os.SystemClock
import android.provider.Settings.Global
import android.util.Log
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.data.ScriptTileConfig
import io.github.kernelpilot.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

internal const val SCRIPT_SIZE_LIMIT = 1_000_000

/**
 * User shell scripts. They run as root, so they live in app-private storage where no other app
 * can change them; editing happens in the app, and import/export go through the system picker.
 * Scripts saved by older versions in shared storage are only listed for review and import.
 */
class Scripts(private val context: Context, private val tiles: JsonStore<QuickTiles>) {
    private val dir = File(context.filesDir, "scripts")
    private val legacyDir: File? get() = context.getExternalFilesDir(null)?.let { File(it, "scripts") }
    private val mutations = Mutex()
    private val runningWidgets = mutableSetOf<Int>()
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()
    private val _runningTiles = MutableStateFlow(emptySet<Int>())
    internal val runningTiles = _runningTiles.asStateFlow()
    private val lastTileRun = LongArray(QuickTiles.CAPACITY) { -TILE_COOLDOWN_MS }
    private var enabledTiles: Set<Int>? = null
    internal val bootSession: String by lazy {
        val count = runCatching { Global.getInt(context.contentResolver, Global.BOOT_COUNT, -1) }.getOrDefault(-1)
        if (count >= 0) count.toString() else UUID.randomUUID().toString()
    }

    fun list(): List<File> = dir.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() }.orEmpty()

    /** Scripts in the old shared folder; untrusted until the user reviews and imports them. */
    fun legacy(): List<File> = legacyDir?.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() }.orEmpty()

    fun validName(name: String) = name.length in 1..64 && !name.startsWith(".") && validChars.matches(name)

    internal fun validFilename(name: String) = name.endsWith(".sh") && validName(name.removeSuffix(".sh"))

    private fun filename(name: String) = if (name.endsWith(".sh")) name else "$name.sh"

    private fun existing(filename: String): File {
        require(File(filename).name == filename && filename.isNotEmpty())
        return File(dir, filename).also {
            require(it.isFile && it.canonicalFile.parentFile == dir.canonicalFile) { context.getString(R.string.script_missing) }
        }
    }

    private fun scriptBytes(filename: String): ByteArray? = runCatching {
        val file = existing(filename)
        if (file.length() > 4L * SCRIPT_SIZE_LIMIT) null else file.readBytes()
    }.getOrNull()

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fingerprint(filename: String): String? = scriptBytes(filename)?.let(::digest)

    internal fun available(filename: String) = runCatching { existing(filename) }.isSuccess

    suspend fun read(filename: String): String = withContext(Dispatchers.IO) { existing(filename).readText() }

    suspend fun save(name: String, content: String, original: String? = null): File = mutate {
        require(content.length <= SCRIPT_SIZE_LIMIT) { context.getString(R.string.script_too_large) }
        val source = original?.let(::existing)
        val dest = destination(name, source)
        write(dest) { it.writeText(content) }
        if (source != null && source != dest) {
            try {
                reassign(source.name, dest.name)
            } catch (e: Exception) {
                dest.delete()
                throw e
            }
            if (!source.delete()) {
                reassign(dest.name, source.name)
                dest.delete()
                error(context.getString(R.string.save_failed))
            }
            ScriptWidget.reassign(context, source.name, dest.name)
        }
        dest
    }

    suspend fun rename(file: File, name: String) = mutate {
        val source = existing(file.name)
        val dest = destination(name, source)
        if (source != dest) {
            check(source.renameTo(dest)) { context.getString(R.string.save_failed) }
            try {
                reassign(source.name, dest.name)
            } catch (e: Exception) {
                source.takeUnless(File::exists)?.let { dest.renameTo(it) }
                throw e
            }
            ScriptWidget.reassign(context, source.name, dest.name)
        }
    }

    suspend fun duplicate(file: File) = mutate {
        val source = existing(file.name)
        val stem = source.nameWithoutExtension
        var index = 1
        val copy = generateSequence {
            val suffix = if (index == 1) " - copy" else " - copy $index"
            index++
            File(dir, filename(stem.take(64 - suffix.length) + suffix))
        }.first { !it.exists() }
        write(copy) { source.copyTo(it, overwrite = true) }
        copy
    }

    suspend fun delete(file: File) = mutate {
        val source = existing(file.name)
        val previous = tiles.value.migrated()
        reassign(file.name, null)
        if (!source.delete()) {
            updateTiles(previous)
            error(context.getString(R.string.save_failed))
        }
        ScriptWidget.reassign(context, file.name, null)
    }

    internal suspend fun initializeTiles() = editTiles {
        if (enabledTiles == null) updateTiles(tiles.value.migrated())
    }

    internal suspend fun saveTile(slot: Int?, config: ScriptTileConfig): Int = editTiles {
        config.filenames.forEach(::existing)
        require(ScriptTileConfig.validName(config.name))
        val current = tiles.value.migrated()
        val id = if (slot == null) {
            QuickTiles.slots.firstOrNull { it !in current.configured } ?: error(context.getString(R.string.script_tiles_full))
        } else {
            check(slot in current.configured) { context.getString(R.string.script_tile_removed) }
            slot
        }
        val saved = config.copy(reviewRequired = false)
        val active = if (current.configured[id]?.filenames == saved.filenames) current.activeToggles
            else current.activeToggles - id
        updateTiles(current.copy(configured = current.configured + (id to saved), activeToggles = active))
        id
    }

    internal suspend fun deleteTile(slot: Int) = editTiles {
        val current = tiles.value.migrated()
        updateTiles(current.copy(configured = current.configured - slot, activeToggles = current.activeToggles - slot))
    }

    private suspend fun updateTiles(next: QuickTiles) {
        tiles.restore { next }
        val enabled = next.configured.filter { (slot, tile) -> slot in QuickTiles.slots && tile.isReady() }.keys
        try {
            syncScriptTileComponents(context, enabled, enabledTiles)
            enabledTiles = enabled
        } catch (e: RuntimeException) {
            // The assignment is already durable. Reconcile package state on the next edit or launch.
            enabledTiles = null
            Log.w("ScriptTile", "Could not synchronize script tile components", e)
        }
    }

    internal fun ScriptTileConfig.isReady() = !reviewRequired && filenames.all(::available)

    internal suspend fun setApplyOnBoot(filename: String, enabled: Boolean) = editTiles {
        if (enabled) existing(filename)
        tiles.restore {
            it.copy(bootScripts = if (enabled) it.bootScripts + filename else it.bootScripts - filename)
        }
    }

    internal suspend fun clearBootScripts() = editTiles {
        tiles.restore { it.copy(bootScripts = emptySet()) }
    }

    internal suspend fun bootSnapshot(): Map<String, String> = mutations.withLock {
        withContext(Dispatchers.IO) {
            tiles.value.bootScripts.sorted().mapNotNull { name -> fingerprint(name)?.let { name to it } }.toMap()
        }
    }

    internal suspend fun runBootScript(filename: String, expectedDigest: String): ShellResult? {
        val bytes = mutations.withLock {
            withContext(Dispatchers.IO) {
                if (filename !in tiles.value.bootScripts) null
                else scriptBytes(filename)?.takeIf { digest(it) == expectedDigest }
            }
        } ?: return null
        return execute(bytes.decodeToString())
    }

    private suspend fun <T> editTiles(block: suspend () -> T): T = mutations.withLock {
        withContext(Dispatchers.IO + NonCancellable) { block() }
    }

    internal suspend fun backupSnapshot(): Pair<Map<String, String>, Map<Int, ScriptTileConfig>> =
        mutations.withLock {
            withContext(Dispatchers.IO) {
                list().associate { it.name to existing(it.name).readText() } to tiles.value.migrated().configured
            }
        }

    internal suspend fun restoreBackup(
        library: Map<String, String>,
        assignments: Map<Int, ScriptTileConfig>,
        legacyDigests: Map<Int, String>?,
        scriptRestored: (String, String) -> Unit,
        tileRestored: (Int, Int?, ScriptTileConfig) -> Unit,
    ) = mutate {
        val imported = mutableSetOf<String>()
        val filenames = library.mapValues { (name, content) ->
            val original = File(dir, name)
            val restored = generateSequence(1) { it + 1 }.map { index ->
                if (index == 1) original else {
                    val suffix = " - restored ${index - 1}"
                    File(dir, filename(name.removeSuffix(".sh").take(64 - suffix.length) + suffix))
                }
            }.first { !it.exists() || runCatching { existing(it.name).readText() == content }.getOrDefault(false) }
            if (!restored.exists()) {
                write(restored) { it.writeText(content) }
                imported += restored.name
            }
            scriptRestored(name, restored.name)
            restored.name
        }
        val incoming = assignments.mapValues { (slot, tile) ->
            val remapped = tile.copy(
                script = filenames[tile.script] ?: tile.script,
                offScript = tile.offScript?.let { filenames[it] ?: it },
            )
            val unverified = if (legacyDigests != null) {
                val expected = legacyDigests[slot]
                expected == null || fingerprint(remapped.script) != expected
            } else {
                // A missing archive body cannot authorize an assignment to an unrelated local script.
                tile.filenames.any { it !in filenames } || remapped.filenames.any { it in imported }
            }
            remapped.copy(reviewRequired = tile.reviewRequired || unverified || !remapped.filenames.all(::available))
        }
        val currentTiles = tiles.value.migrated()
        val merged = currentTiles.configured.toMutableMap()
        val reserved = mutableSetOf<Int>()
        val conflicts = mutableMapOf<Int, ScriptTileConfig>()
        fun matches(current: ScriptTileConfig?, incoming: ScriptTileConfig) =
            current?.copy(reviewRequired = incoming.reviewRequired) == incoming
        for ((slot, tile) in incoming) {
            val current = merged[slot]
            if (current == null || matches(current, tile)) {
                val saved = current ?: tile
                merged[slot] = saved
                reserved += slot
                tileRestored(slot, slot, saved)
            } else {
                conflicts[slot] = tile
            }
        }
        for ((slot, tile) in conflicts) {
            val target = QuickTiles.slots.firstOrNull { it !in reserved && matches(merged[it], tile) }
                ?: QuickTiles.slots.firstOrNull { it !in merged }
            val saved = target?.let { merged[it] } ?: tile
            if (target != null) {
                merged[target] = saved
                reserved += target
            }
            tileRestored(slot, target, saved)
        }
        updateTiles(currentTiles.copy(configured = merged))
    }

    /** Imports exactly the reviewed contents and then removes the shared copy. */
    suspend fun importReviewed(file: File, reviewed: String): File = mutate {
        val dest = destination(file.name)
        write(dest) { it.writeText(reviewed) }
        file.delete()
        dest
    }

    suspend fun reviewLegacy(file: File): String = withContext(Dispatchers.IO) {
        file.inputStream().use(::readImportedText)
    }

    /** Imported files must be UTF-8 text and fit the size limit. */
    suspend fun import(name: String, input: InputStream): File {
        val content = withContext(Dispatchers.IO) { readImportedText(input) }
        val safeName = name.substringAfterLast('/').replace(unsafeChars, "_").take(64).ifBlank { "script" }
        return save(safeName, content)
    }

    private fun readImportedText(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= SCRIPT_SIZE_LIMIT) { context.getString(R.string.script_too_large) }
            require((0 until count).none { buffer[it] == 0.toByte() }) { context.getString(R.string.script_not_text) }
            output.write(buffer, 0, count)
        }
        return try { output.toByteArray().decodeToString(throwOnInvalidSequence = true) }
        catch (_: java.nio.charset.CharacterCodingException) { error(context.getString(R.string.script_not_text)) }
    }

    suspend fun export(file: File, output: OutputStream) = withContext(Dispatchers.IO) {
        existing(file.name).inputStream().use { it.copyTo(output) }
    }

    private fun destination(name: String, source: File? = null): File {
        require(validName(name)) { context.getString(R.string.script_invalid_name) }
        if (source != null && source.name.removeSuffix(".sh") == name) return source
        return File(dir, filename(name)).also {
            require(!it.exists() || it == source) { context.getString(R.string.script_name_exists) }
        }
    }

    private fun write(dest: File, contents: (File) -> Unit) {
        dir.mkdirs()
        val tmp = File.createTempFile("script-", ".tmp", context.filesDir)
        try {
            contents(tmp)
            check(tmp.renameTo(dest)) { context.getString(R.string.save_failed) }
        } finally {
            tmp.delete()
        }
    }

    private suspend fun reassign(old: String, new: String?) {
        val current = tiles.value.migrated()
        if (old !in current.bootScripts && current.configured.values.none { old in it.filenames }) return
        val reassigned = current.configured.mapNotNull { (slot, tile) ->
            when {
                old !in tile.filenames -> slot to tile
                new == null -> null
                else -> slot to tile.copy(
                    script = if (tile.script == old) new else tile.script,
                    offScript = if (tile.offScript == old) new else tile.offScript,
                    name = if (tile.script == old && tile.name == old.removeSuffix(".sh")) new.removeSuffix(".sh") else tile.name,
                )
            }
        }.toMap()
        val bootScripts = when {
            old !in current.bootScripts -> current.bootScripts
            new == null -> current.bootScripts - old
            else -> current.bootScripts - old + new
        }
        updateTiles(current.copy(configured = reassigned, bootScripts = bootScripts,
            activeToggles = current.activeToggles.intersect(reassigned.keys)))
    }

    private suspend fun <T> mutate(block: suspend () -> T): T = mutations.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            try { block() } finally { _revision.value++ }
        }
    }

    companion object {
        private val validChars = Regex("[A-Za-z0-9 _.-]+")
        private val unsafeChars = Regex("[^A-Za-z0-9 _.-]")
        private const val TILE_COOLDOWN_MS = 650L
    }

    @Synchronized
    internal fun beginTileRun(slot: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (slot in _runningTiles.value || now - lastTileRun[slot] < TILE_COOLDOWN_MS) return false
        lastTileRun[slot] = now
        _runningTiles.value += slot
        return true
    }

    @Synchronized
    internal fun endTileRun(slot: Int) {
        _runningTiles.value -= slot
    }

    internal suspend fun runTile(slot: Int, expected: ScriptTileConfig): ShellResult {
        val (content, active) = mutations.withLock {
            withContext(Dispatchers.IO) {
                val state = tiles.value.migrated()
                val current = state.configured[slot]
                if (current == null || current != expected || !current.isReady()) return@withContext null
                val active = current.offScript != null && slot in state.activeIn(bootSession)
                runCatching { existing(current.scriptFor(active)).readText() to active }.getOrNull()
            }
        } ?: return missing()
        val result = execute(content)
        if (result.ok && expected.offScript != null) editTiles {
            tiles.restore { state ->
                // A tile edited or replaced during execution must not inherit the completed run.
                if (state.configured[slot] !== expected) state else {
                    val activeToggles = state.activeIn(bootSession)
                    state.copy(toggleBootSession = bootSession,
                        activeToggles = if (active) activeToggles - slot else activeToggles + slot)
                }
            }
        }
        return result
    }

    suspend fun run(filename: String): ShellResult {
        val content = withContext(Dispatchers.IO) { runCatching { existing(filename).readText() }.getOrNull() }
            ?: return missing()
        return execute(content)
    }

    internal suspend fun assignWidget(id: Int, filename: String): Boolean = editTiles {
        if (!available(filename) || !ScriptWidget.owns(context, id)) return@editTiles false
        ScriptWidget.assign(context, id, filename)
        true
    }

    internal suspend fun runWidget(id: Int, filename: String): ShellResult {
        val content = mutations.withLock {
            if (id in runningWidgets) return ShellResult(ShellResult.BUSY, emptyList(),
                listOf(context.getString(R.string.script_widget_running)))
            if (ScriptWidget.filename(context, id) != filename) return missing()
            val body = withContext(Dispatchers.IO) { runCatching { existing(filename).readText() }.getOrNull() }
                ?: return missing()
            runningWidgets += id
            body
        }
        return try {
            execute(content)
        } finally {
            withContext(NonCancellable) {
                mutations.withLock { runningWidgets -= id }
            }
        }
    }

    private fun missing() = ShellResult(1, emptyList(), listOf(context.getString(R.string.script_missing)))

    private suspend fun execute(content: String): ShellResult {
        if (!graph.priv.ensure()) return ShellResult.noRoot
        // Feed the content to a child sh through a quoted heredoc: the script needs no exec
        // permission or path visibility in root's mount namespace, and its `exit` only ends the child.
        var tag = "KP_SCRIPT_END"
        while (content.contains(tag)) tag += "_"
        // Own shell: a script may run for minutes and must not be killed by a monitoring read timeout.
        return graph.priv.runLong("sh 2>&1 <<'$tag'\n$content\n$tag", timeoutMs = 5 * 60_000L)
    }
}
