package io.github.kernelpilot.scripts

import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * User shell scripts. They run as root, so they live in app-private storage where no other app
 * can change them; editing happens in the app, and import/export go through the system picker.
 * Scripts saved by older versions in shared storage are only listed for review and import.
 */
class Scripts(private val context: Context) {
    val dir: File get() = File(context.filesDir, "scripts").apply { mkdirs() }
    private val legacyDir: File? get() = context.getExternalFilesDir(null)?.let { File(it, "scripts") }

    fun list(): List<File> = dir.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() } ?: emptyList()

    /** Scripts in the old shared folder; untrusted until the user reviews and imports them. */
    fun legacy(): List<File> = legacyDir?.listFiles { f -> f.isFile }?.sortedBy { it.name.lowercase() } ?: emptyList()

    /** Imports a reviewed legacy script (the reviewed text, not the file again) and removes the shared copy. */
    fun importReviewed(f: File, reviewed: String): File = save(f.name, reviewed).also { f.delete() }

    fun validName(n: String) = n.matches(Regex("^[A-Za-z0-9 _.-]{1,64}$")) && !n.startsWith(".")

    fun save(name: String, content: String): File {
        require(validName(name)) { "Use letters, digits, spaces, dots, dashes or underscores" }
        require(content.length <= 1_000_000) { "Script too large" }
        val f = File(dir, if (name.endsWith(".sh")) name else "$name.sh")
        f.writeText(content.replace("\r\n", "\n"))
        return f
    }

    /** Imported files must be text; binaries are rejected. */
    fun import(name: String, bytes: ByteArray): File {
        require(bytes.size <= 1_000_000) { "Script too large" }
        require(bytes.none { it == 0.toByte() }) { "Not a text file" }
        return save(name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(64).ifBlank { "script" }, bytes.decodeToString())
    }

    suspend fun run(f: File): ShellResult {
        if (f.canonicalFile.parentFile != dir.canonicalFile) return ShellResult(1, emptyList(), listOf("Only scripts in protected storage can run"))
        if (!graph.priv.ensure()) return ShellResult.noRoot
        // Feed the content to a child sh through a quoted heredoc: the script needs no exec
        // permission or path visibility in root's mount namespace, and its `exit` only ends the child.
        val content = withContext(Dispatchers.IO) { f.readText() }
        var tag = "KP_SCRIPT_END"
        while (content.contains(tag)) tag += "_"
        // Own shell: a script may run for minutes and must not be killed by a monitoring read timeout.
        return graph.priv.runLong("sh 2>&1 <<'$tag'\n$content\n$tag", timeoutMs = 5 * 60_000L)
    }
}

/** Three quick settings tiles, each bound to a script chosen in Scripts manager. */
abstract class ScriptTile(private val slot: Int) : TileService() {
    override fun onStartListening() {
        initGraph(this)
        val name = graph.tiles.value.scripts.getOrNull(slot)
        qsTile?.apply {
            label = name?.removeSuffix(".sh") ?: getString(R.string.tile_not_set, slot + 1)
            state = if (name == null) Tile.STATE_UNAVAILABLE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        initGraph(this)
        val name = graph.tiles.value.scripts.getOrNull(slot) ?: return
        val f = File(Scripts(this).dir, name)
        qsTile?.apply { state = Tile.STATE_ACTIVE; updateTile() }
        graph.scope.launch {
            val r = if (f.exists()) Scripts(this@ScriptTile).run(f) else ShellResult(1, emptyList(), listOf("Script not found"))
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
