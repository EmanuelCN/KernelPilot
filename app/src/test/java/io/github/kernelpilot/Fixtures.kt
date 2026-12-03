package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.file.Files

/**
 * Runs privileged scripts with the host's /bin/sh, so the real batch-read and write scripts are
 * exercised against fixture trees. [intercept] can rewrite a script (to simulate a kernel that
 * clamps a value) and [log] records every script for ordering assertions.
 */
class HostShell(
    root: Boolean = true,
    private val prelude: () -> String = { "" },
    private val intercept: (String) -> String = { it },
) : Privileged {
    private val _state = MutableStateFlow(if (root) RootState.GRANTED else RootState.DENIED)
    override val state: StateFlow<RootState> = _state
    val log = ArrayList<String>()
    fun revoke() { _state.value = RootState.DENIED }

    override suspend fun ensure() = _state.value == RootState.GRANTED
    fun grant() { _state.value = RootState.GRANTED }

    override suspend fun run(script: String, timeoutMs: Long): ShellResult {
        if (_state.value != RootState.GRANTED) return ShellResult.noRoot
        log += script
        val p = ProcessBuilder("sh", "-c", prelude() + intercept(script)).start()
        val out = StringBuilder(); val err = StringBuilder()
        val outputAt = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val readers = listOf(p.inputStream to out, p.errorStream to err).map { (stream, sink) ->
            Thread { stream.bufferedReader().use { r -> val buf = CharArray(4096); while (true) { val n = r.read(buf); if (n < 0) break; synchronized(sink) { sink.append(buf, 0, n) }; if (sink === out) outputAt.set(System.nanoTime()) } } }.apply { start() }
        }
        // A blocked kernel read (simulated with a FIFO) keeps its child alive: kill the whole tree on timeout.
        if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            val idle = (System.nanoTime() - outputAt.get()) / 1_000_000
            killTree(p); readers.forEach { it.join(2_000) }
            return ShellResult(ShellResult.TIMEOUT, synchronized(out) { out.toString() }.lines().dropLastWhile { it.isEmpty() }, listOf("Timed out after ${timeoutMs}ms"), idle)
        }
        readers.forEach { it.join() }
        return ShellResult(p.exitValue(), out.lines().dropLastWhile { it.isEmpty() }, err.lines().filter { it.isNotBlank() })
    }
}

/** Kills [p] and its children (the host JVM has ProcessHandle; android.jar does not declare it). */
fun killTree(p: Process) {
    runCatching {
        val handle = Class.forName("java.lang.ProcessHandle")
        (Process::class.java.getMethod("descendants").invoke(p) as java.util.stream.Stream<*>)
            .forEach { handle.getMethod("destroyForcibly").invoke(it) }
    }
    p.destroyForcibly()
}

/** A temporary directory that mimics the kernel's /sys, /proc and /dev layout. */
class FakeKernel {
    val root: File = Files.createTempDirectory("kfx").toFile()

    fun file(path: String, content: String, writable: Boolean = true): FakeKernel {
        val f = File(root, path.removePrefix("/"))
        f.parentFile.mkdirs()
        f.writeText(content)
        f.setWritable(writable, false)
        return this
    }

    /** Read-handler behaviour of a node, applied to the `head`/`cat` the batch scripts use to read it. */
    sealed interface Handler {
        /** Never returns, like a vendor handler waiting on a lock. */
        data object Blocks : Handler
        data class Slow(val ms: Long) : Handler
        data class Fails(val error: String) : Handler
    }
    private val handlers = java.util.concurrent.ConcurrentHashMap<String, Handler>()

    fun handler(path: String, h: Handler, content: String = "0"): FakeKernel {
        file(path, content); handlers[File(root, path.removePrefix("/")).absolutePath] = h; return this
    }

    /** Shell functions that give simulated nodes their read behaviour; see [Handler]. */
    fun prelude(): String {
        if (handlers.isEmpty()) return ""
        val log = File(root, ".handled").absolutePath
        val cases = handlers.entries.joinToString("\n") { (p, h) ->
            val action = when (h) {
                Handler.Blocks -> "sleep 3600"
                is Handler.Slow -> "sleep ${h.ms / 1000.0}"
                is Handler.Fails -> "echo ${io.github.kernelpilot.core.shell.q(h.error)} >&2; return 1"
            }
            "${io.github.kernelpilot.core.shell.q(p)}) echo \"${'$'}1\" >> ${io.github.kernelpilot.core.shell.q(log)}; $action;;"
        }
        return "__kp() { case \"${'$'}1\" in\n$cases\nesac; return 0; }\n" +
            "head() { for __a; do :; done; __kp \"${'$'}__a\" || return 1; command head \"${'$'}@\"; }\n" +
            "cat() { for __a; do :; done; __kp \"${'$'}__a\" || return 1; command cat \"${'$'}@\"; }\n"
    }

    fun readsOf(path: String): Int = File(root, ".handled").takeIf { it.exists() }?.readLines()
        ?.count { it == File(root, path.removePrefix("/")).absolutePath } ?: 0

    fun shell(root: Boolean = true) = HostShell(root, prelude = ::prelude)

    fun dir(path: String): FakeKernel { File(root, path.removePrefix("/")).mkdirs(); return this }

    fun read(path: String) = File(root, path.removePrefix("/")).readText().trim()

    /** [direct] false simulates SELinux denying plain reads, so everything goes through root. */
    fun io(shell: Privileged = HostShell(), direct: Boolean = true, gedExecutable: File? = null) =
        KernelIo(shell, root.absolutePath, direct, gedExecutable = gedExecutable)

    fun cleanup() = root.deleteRecursively()
}
