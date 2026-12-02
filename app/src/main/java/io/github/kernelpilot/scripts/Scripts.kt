package io.github.kernelpilot.scripts

import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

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
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()

    fun list(): List<File> = dir.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() }.orEmpty()

    /** Scripts in the old shared folder; untrusted until the user reviews and imports them. */
    fun legacy(): List<File> = legacyDir?.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() }.orEmpty()

    fun validName(name: String) = name.length in 1..64 && !name.startsWith(".") && validChars.matches(name)

    private fun filename(name: String) = if (name.endsWith(".sh")) name else "$name.sh"

    private fun existing(filename: String): File {
        require(File(filename).name == filename && filename.isNotEmpty())
        return File(dir, filename).also {
            require(it.isFile && it.canonicalFile.parentFile == dir.canonicalFile) { context.getString(R.string.script_missing) }
        }
    }

    internal fun fingerprint(filename: String): String? = runCatching {
        val file = existing(filename)
        if (file.length() > 4L * SCRIPT_SIZE_LIMIT) return null
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    suspend fun read(filename: String): String = withContext(Dispatchers.IO) { existing(filename).readText() }

    suspend fun save(name: String, content: String, original: String? = null): File = mutate {
        require(content.length <= SCRIPT_SIZE_LIMIT) { context.getString(R.string.script_too_large) }
        val source = original?.let(::existing)
        val dest = destination(name, source)
        write(dest) { it.writeText(content) }
        if (source != null && source != dest) {
            if (!source.delete()) {
                dest.delete()
                error(context.getString(R.string.save_failed))
            }
            reassign(source.name, dest.name)
        }
        dest
    }

    suspend fun rename(file: File, name: String) = mutate {
        val source = existing(file.name)
        val dest = destination(name, source)
        if (source != dest) {
            check(source.renameTo(dest)) { context.getString(R.string.save_failed) }
            reassign(source.name, dest.name)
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
        check(existing(file.name).delete()) { context.getString(R.string.save_failed) }
        reassign(file.name, null)
    }

    suspend fun assign(slot: Int, filename: String?) = mutations.withLock {
        val valid = withContext(Dispatchers.IO) { filename?.let { File(dir, it).isFile } != false }
        if (valid) tiles.update { config ->
            config.copy(scripts = List(3) { if (it == slot) filename else config.scripts.getOrNull(it) },
                pending = config.pending - slot)
        }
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
        tiles.update { config -> config.copy(scripts = config.scripts.map { if (it == old) new else it }) }
    }

    private suspend fun <T> mutate(block: suspend () -> T): T = mutations.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            try { block() } finally { _revision.value++ }
        }
    }

    companion object {
        private val validChars = Regex("[A-Za-z0-9 _.-]+")
        private val unsafeChars = Regex("[^A-Za-z0-9 _.-]")
    }

    suspend fun run(filename: String): ShellResult {
        val content = withContext(Dispatchers.IO) { runCatching { existing(filename).readText() }.getOrNull() }
            ?: return ShellResult(1, emptyList(), listOf(context.getString(R.string.script_missing)))
        if (!graph.priv.ensure()) return ShellResult.noRoot
        // Feed the content to a child sh through a quoted heredoc: the script needs no exec
        // permission or path visibility in root's mount namespace, and its `exit` only ends the child.
        var tag = "KP_SCRIPT_END"
        while (content.contains(tag)) tag += "_"
        // Own shell: a script may run for minutes and must not be killed by a monitoring read timeout.
        return graph.priv.runLong("sh 2>&1 <<'$tag'\n$content\n$tag", timeoutMs = 5 * 60_000L)
    }
}

internal val scriptTileLabels = listOf(R.string.script_tile_1, R.string.script_tile_2, R.string.script_tile_3)

/** Three quick settings tiles, each bound to a script chosen in Scripts manager. */
abstract class ScriptTile(private val slot: Int) : TileService() {
    override fun onStartListening() {
        initGraph(this)
        val config = graph.tiles.value
        val name = config.scripts.getOrNull(slot)
        val available = config.activeScript(slot) != null && graph.scripts.list().any { it.name == name }
        qsTile?.apply {
            label = name?.removeSuffix(".sh") ?: getString(scriptTileLabels[slot])
            state = if (available) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
            updateTile()
        }
    }

    override fun onClick() {
        initGraph(this)
        val name = graph.tiles.value.activeScript(slot) ?: return
        qsTile?.apply { state = Tile.STATE_ACTIVE; updateTile() }
        graph.scope.launch {
            val r = graph.scripts.run(name)
            withContext(Dispatchers.Main) {
                Toast.makeText(this@ScriptTile, if (r.ok) getString(R.string.script_ok, name) else getString(R.string.script_failed, name, r.error), Toast.LENGTH_SHORT).show()
                qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() }
            }
        }
    }
}

class ScriptTile1 : ScriptTile(0)
class ScriptTile2 : ScriptTile(1)
class ScriptTile3 : ScriptTile(2)
