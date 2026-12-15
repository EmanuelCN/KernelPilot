package io.github.kernelpilot.core.shell

import android.util.Log
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Result of one privileged shell invocation. [code] is negative when the command did not run to completion. */
data class ShellResult(val code: Int, val out: List<String>, val err: List<String>, val outputIdleMs: Long? = null) {
    val ok get() = code == 0
    val text get() = out.joinToString("\n")
    val error get() = err.joinToString("\n").ifBlank {
        when (code) {
            TIMEOUT -> "Timed out"
            NO_ROOT -> "Root access unavailable"
            BUSY -> "Root shell busy"
            SHELL_EXIT -> "Root shell stopped before reporting a result"
            else -> "Exit code $code"
        }
    }

    companion object {
        const val TIMEOUT = -1
        const val NO_ROOT = -2
        /** Waited too long behind other commands; nothing ran and the shell was left alone. */
        const val BUSY = -3
        const val SHELL_EXIT = -4
        val noRoot = ShellResult(NO_ROOT, emptyList(), listOf("Root access unavailable"))
    }
}

enum class RootState {
    /** Not asked yet in this process. */
    UNKNOWN,
    /** A request is in flight; the root manager may be showing its prompt. */
    CHECKING,
    GRANTED,
    /** An `su` binary exists but refused this app (Magisk deny, prompt timeout, revoked). */
    DENIED,
    /** No `su` is visible to this app: not rooted, or KernelSU/APatch has not allowed this app (they hide su until allowed). */
    UNAVAILABLE,
    /** Root was granted but the shell could not be restarted; retried on next use. */
    LOST,
}

/**
 * Root shell lanes. Each lane has its own persistent shell, so expensive settings discovery can
 * never queue monitoring behind it, and a user's write never waits behind either.
 */
enum class Lane { MONITOR, BATTERY, DISCOVERY, INTERACTIVE, FPS, CUSTOM }

/** Selects the [Lane] for root commands issued in this coroutine; [Lane.MONITOR] when absent. */
class ShellLane(val lane: Lane) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ShellLane>
}

suspend fun <T> onLane(lane: Lane, block: suspend () -> T): T =
    if (coroutineContext[ShellLane]?.lane == lane) block() else withContext(ShellLane(lane)) { block() }

/** The single seam for privileged execution. Production uses libsu; tests run scripts with the host shell. */
interface Privileged {
    val state: StateFlow<RootState>
    val isRoot: Boolean get() = state.value == RootState.GRANTED

    /** True when root is usable. Asks only if never asked or the shell was lost; never re-prompts after a denial. */
    suspend fun ensure(): Boolean

    /** An explicit authorization attempt on a fresh shell (Grant button, return to the app). */
    suspend fun request(): Boolean = ensure()

    /** Short command (reads, single writes) on the shared root shell. Scripts must be built from [q]-quoted arguments. */
    suspend fun run(script: String, timeoutMs: Long = 8_000): ShellResult

    /** Enters a read journal after the shell is available and keeps it through the result. */
    suspend fun runGuarded(
        script: String, timeoutMs: Long, dedicated: Boolean,
        journal: suspend (suspend () -> ShellResult) -> ShellResult,
    ): ShellResult = journal { if (dedicated) runLong(script, timeoutMs) else run(script, timeoutMs) }

    /**
     * Long or heavy command (installers, user scripts, swapoff, dumpsys) in its own root shell, so
     * a short monitoring read can never time out and kill it, and it never blocks monitoring.
     * [onLine] receives stdout lines as they arrive.
     */
    suspend fun runLong(script: String, timeoutMs: Long, onLine: ((String) -> Unit)? = null): ShellResult =
        run(script, timeoutMs).also { r -> onLine?.let { r.out.forEach(it) } }

    /** Consume large dumps line by line. Only status and stderr are returned. */
    suspend fun stream(script: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult =
        runLong(script, timeoutMs, onLine).copy(out = emptyList())
}

/** POSIX single-quote escaping for one shell argument. */
fun q(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"

// Android's mksh has a builtin print; printf otherwise starts a program for each record.
// The POSIX fallback also allows host-shell tests and other root shell implementations.
internal const val SHELL_PRINT_LINE =
    "case \"\${KSH_VERSION-}\" in *MIRBSD*) kp_line() { print -r -- \"\$1\"; };; " +
        "*) kp_line() { printf '%s\\n' \"\$1\"; };; esac; "

/** One root (or fallback) shell process. */
interface RootSession {
    val isRoot: Boolean
    val isAlive: Boolean
    /** Queues [script]; [done] gets the exit code. [out]/[err] receive lines from other threads. */
    fun submit(script: String, out: MutableList<String>, err: MutableList<String>, done: (Int) -> Unit)
    fun close()
}

/** Where shells come from; libsu in production, fakes in tests. Calls may block (root prompts). */
interface RootSessions {
    /** The cached shared shell, created (asking the root manager) when absent or dead. */
    fun main(): RootSession?
    /** Closes the cached shared shell so the next [main] asks the root manager again. */
    fun resetMain()
    /** A new private shell for one long command. */
    fun dedicated(): RootSession?
    /** Whether any `su` is visible to this app. */
    fun suVisible(): Boolean
}

/**
 * libsu caches its main shell for the whole process, and when `su` fails it caches a plain `sh`
 * instead. Getting the main shell again then returns that non-root shell forever, so a grant made
 * later (in the root manager, or via a prompt) was never seen. Non-root shells are therefore
 * closed right away, which makes the next request start a real `su` again.
 */
class LibsuSessions : RootSessions {
    init {
        Shell.enableVerboseLogging = false
        Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(15))
    }

    private class S(val shell: Shell) : RootSession {
        override val isRoot get() = shell.isRoot
        override val isAlive get() = shell.isAlive
        override fun submit(script: String, out: MutableList<String>, err: MutableList<String>, done: (Int) -> Unit) {
            // Completing a shell job must not wait behind UI rendering on the main thread.
            shell.newJob().add(script).to(out, err).submit(null) { r -> done(r.code) }
        }
        override fun close() { runCatching { shell.close() } }
    }

    override fun main(): RootSession? = runCatching { S(Shell.getShell()) }.getOrNull()
    override fun resetMain() { runCatching { Shell.getCachedShell()?.close() } }
    override fun dedicated(): RootSession? = runCatching { Shell.Builder.create().setTimeout(15).build() }.getOrNull()?.let { sh ->
        if (sh.isRoot) S(sh) else { runCatching { sh.close() }; null }
    }
    override fun suVisible() = System.getenv("PATH").orEmpty().split(':').any { it.isNotEmpty() && File(it, "su").canExecute() }
}

/**
 * Root execution in lanes:
 * - Short commands run one at a time on their [Lane]'s persistent shell. Waiting in a lane's queue
 *   has its own bound and never touches the shell; only a command that itself exceeds its timeout
 *   closes it.
 * - Long commands each get a private shell (at most [MAX_LONG] at once).
 *
 * A timed-out kernel read may be stuck in uninterruptible sleep: closing its shell does not end
 * it, and the app cannot see root processes to check. Each lane therefore replaces a timed-out
 * shell at most [MAX_RESTARTS] times per [RESTART_WINDOW_MS]; after that it answers BUSY instead
 * of stacking more stuck processes (and the kernel locks they may hold).
 */
class LibsuPrivileged(
    private val sessions: RootSessions = LibsuSessions(),
    private val background: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val queueMs: Long = QUEUE_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : Privileged {
    private val _state = MutableStateFlow(RootState.UNKNOWN)
    override val state: StateFlow<RootState> = _state.asStateFlow()
    private val auth = Any()
    private var authorization: Deferred<Boolean>? = null
    private val long = Semaphore(MAX_LONG)

    private inner class LaneState(val lane: Lane?) {
        val mutex = Mutex()
        /** Shells this lane owns; the monitor lane uses libsu's cached main shell instead. */
        var session: RootSession? = null
        private val timeouts = ArrayDeque<Long>()

        @Synchronized fun timedOut() { timeouts.addLast(clock()) }
        /** True when this lane has replaced too many possibly stuck shells recently. */
        @Synchronized fun exhausted(): Boolean {
            val now = clock()
            while (timeouts.isNotEmpty() && now - timeouts.first() > RESTART_WINDOW_MS) timeouts.removeFirst()
            return timeouts.size > MAX_RESTARTS
        }
        fun acquire(): RootSession? = when (lane) {
            Lane.MONITOR -> sessions.main()
            else -> session?.takeIf { it.isAlive } ?: sessions.dedicated().also { session = it }
        }
    }
    private val lanes = Lane.entries.associateWith { LaneState(it) }
    private val longLane = LaneState(null)

    /** Wait for any cancelled command's cleanup before releasing its private shell. */
    internal suspend fun closeLane(lane: Lane) = withContext(Dispatchers.IO + NonCancellable) {
        val worker = lanes.getValue(lane)
        worker.mutex.withLock {
            worker.session?.close()
            worker.session = null
        }
    }

    override suspend fun ensure(): Boolean = authorize(explicit = false)
    override suspend fun request(): Boolean = authorize(explicit = true)

    /** Retry a hidden su when the manager has revealed it since our last attempt. */
    suspend fun onForeground() {
        if (_state.value == RootState.UNAVAILABLE && withContext(Dispatchers.IO) { sessions.suVisible() }) request()
        else ensure()
    }

    private suspend fun authorize(explicit: Boolean): Boolean {
        val attempt = synchronized(auth) {
            authorization?.takeUnless { it.isCompleted } ?: run {
                when (_state.value) {
                    RootState.GRANTED -> return true
                    RootState.DENIED, RootState.UNAVAILABLE -> if (!explicit) return false
                    else -> Unit
                }
                _state.value = RootState.CHECKING
                background.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    classify(sessions.main())
                }.also { authorization = it }
            }
        }
        return attempt.await()
    }

    /** Close fallback sh before publishing denial so an explicit retry starts a new su. */
    private fun classify(session: RootSession?): Boolean {
        val next = when {
            session?.isRoot == true && session.isAlive -> RootState.GRANTED
            sessions.suVisible() -> RootState.DENIED
            else -> RootState.UNAVAILABLE
        }
        if (session != null && next != RootState.GRANTED) sessions.resetMain()
        // Lane shells belong to the previous grant; a revoked or re-granted root starts them again.
        if (next != RootState.GRANTED) lanes.values.forEach { l -> l.session?.close(); l.session = null }
        _state.value = next
        return next == RootState.GRANTED
    }

    override suspend fun run(script: String, timeoutMs: Long): ShellResult = runShort(script, timeoutMs)

    override suspend fun runGuarded(
        script: String, timeoutMs: Long, dedicated: Boolean,
        journal: suspend (suspend () -> ShellResult) -> ShellResult,
    ): ShellResult = if (dedicated) runDedicated(script, timeoutMs, null, journal)
        else runShort(script, timeoutMs, journal)

    private suspend fun runShort(script: String, timeoutMs: Long,
        journal: (suspend (suspend () -> ShellResult) -> ShellResult)? = null,
    ): ShellResult {
        if (!ensure()) return ShellResult.noRoot
        val lane = lanes.getValue(coroutineContext[ShellLane]?.lane ?: Lane.MONITOR)
        if (lane.exhausted()) return stuck
        if (!acquireQueued({ lane.mutex.lock() }, { lane.mutex.unlock() })) return busy
        var handedOff = false
        try {
            if (lane.exhausted()) return stuck
            val s = withContext(Dispatchers.IO) { lane.acquire() }
            if (s == null || !s.isRoot || !s.isAlive) {
                Log.w(TAG, "Could not reopen the ${lane.lane} shell")
                // A private worker's startup cannot establish that the app lost root authorization.
                if (lane.lane != Lane.MONITOR) return shellStartFailed
                if (s == null || s.isRoot) _state.value = RootState.LOST
                else withContext(Dispatchers.IO) { classify(s) }
                return ShellResult.noRoot
            }
            val execute: suspend () -> ShellResult = {
                val out = Lines(null, clock); val err = Lines(null, clock)
                val done = CompletableDeferred<Int>()
                val started = clock()
                s.submit(script, out, err) { done.complete(it) }
                val code = try {
                    withTimeoutOrNull(timeoutMs) { done.await() }
                } catch (e: CancellationException) {
                    // The command still runs in the shell. Keep the queue until it ends so the next
                    // caller's timeout does not include it.
                    handedOff = true
                    background.launch {
                        try {
                            val code = withTimeoutOrNull(timeoutMs) { done.await() }
                            if (code == null) {
                                timedOut(lane, timeoutMs, out)
                                s.close()
                            } else if (code < 0) {
                                logShellExit(lane, started)
                            }
                        } finally {
                            lane.mutex.unlock()
                        }
                    }
                    throw e
                }
                if (code == null) {
                    val failure = timedOut(lane, timeoutMs, out)
                    withContext(Dispatchers.IO + NonCancellable) { s.close() }
                    failure
                } else {
                    commandResult(lane, code, started, out, err)
                }
            }
            return journal?.invoke(execute) ?: execute()
        } finally {
            if (!handedOff) lane.mutex.unlock()
        }
    }

    override suspend fun runLong(script: String, timeoutMs: Long, onLine: ((String) -> Unit)?): ShellResult =
        runDedicated(script, timeoutMs, onLine)

    override suspend fun stream(script: String, timeoutMs: Long, onLine: (String) -> Unit): ShellResult =
        runDedicated(script, timeoutMs, onLine, retainOutput = false)

    private suspend fun runDedicated(script: String, timeoutMs: Long, onLine: ((String) -> Unit)?,
        journal: (suspend (suspend () -> ShellResult) -> ShellResult)? = null,
        retainOutput: Boolean = true,
    ): ShellResult {
        if (!ensure()) return ShellResult.noRoot
        if (longLane.exhausted()) return stuck
        if (!acquireQueued(long::acquire, long::release)) return busy
        var handedOff = false
        try {
            if (longLane.exhausted()) return stuck
            val s = withContext(Dispatchers.IO) { sessions.dedicated() } ?: return ShellResult.noRoot
            var submitted = false
            val execute: suspend () -> ShellResult = {
                val out = Lines(onLine, clock, retainOutput); val err = Lines(null, clock)
                val done = CompletableDeferred<Int>()
                val started = clock()
                s.submit(script, out, err) { done.complete(it) }
                submitted = true
                val code = try {
                    withTimeoutOrNull(timeoutMs) { done.await() }
                } catch (e: CancellationException) {
                    // The caller left; the command is not interrupted. Its shell closes when it ends.
                    handedOff = true
                    background.launch {
                        try {
                            val code = withTimeoutOrNull(timeoutMs) { done.await() }
                            if (code == null) timedOut(longLane, timeoutMs, out)
                            else if (code < 0) logShellExit(longLane, started)
                            s.close()
                        } finally {
                            long.release()
                        }
                    }
                    throw e
                }
                val result = if (code == null) timedOut(longLane, timeoutMs, out)
                else commandResult(longLane, code, started, out, err)
                withContext(Dispatchers.IO + NonCancellable) { s.close() }
                result
            }
            try {
                return journal?.invoke(execute) ?: execute()
            } finally {
                if (!submitted) withContext(Dispatchers.IO + NonCancellable) { s.close() }
            }
        } finally {
            if (!handedOff) long.release()
        }
    }

    private fun timedOut(lane: LaneState, timeoutMs: Long, out: Lines): ShellResult {
        lane.timedOut()
        val idle = out.idleMs()
        Log.w(TAG, "${lane.lane ?: "DEDICATED"} shell timed out after ${timeoutMs}ms (stdout idle: ${idle ?: "no output"})")
        return ShellResult(ShellResult.TIMEOUT, out.snapshot(), listOf("Timed out after ${timeoutMs}ms"), idle)
    }

    private fun logShellExit(lane: LaneState, started: Long) {
        Log.w(TAG, "${lane.lane ?: "DEDICATED"} shell job ended without a result after ${clock() - started}ms")
    }

    private fun commandResult(lane: LaneState, code: Int, started: Long, out: Lines, err: Lines): ShellResult {
        // libsu uses -1 when a job did not complete. Only our deadline can signal TIMEOUT.
        if (code < 0) logShellExit(lane, started)
        return ShellResult(if (code < 0) ShellResult.SHELL_EXIT else code, out.snapshot(), err.snapshot())
    }

    private suspend fun acquireQueued(acquire: suspend () -> Unit, release: () -> Unit): Boolean {
        var acquired = false
        var accepted = false
        try {
            accepted = withTimeoutOrNull(queueMs) {
                acquire()
                acquired = true
            } != null
            return accepted
        } finally {
            // A timeout can arrive after the permit is acquired but before the timeout returns.
            if (acquired && !accepted) release()
        }
    }

    /** Thread-safe line sink: libsu appends from its reader threads. */
    private class Lines(
        private val onLine: ((String) -> Unit)?,
        private val clock: () -> Long,
        private val retain: Boolean = true,
    ) : java.util.AbstractList<String>() {
        private val items = ArrayList<String>()
        private var lastOutput: Long? = null
        private var sealed = false
        @Synchronized override fun add(element: String): Boolean {
            if (sealed) return false
            if (retain) items.add(element)
            lastOutput = clock()
            onLine?.invoke(element)
            return true
        }
        @Synchronized fun idleMs(): Long? = lastOutput?.let { clock() - it }
        @Synchronized override fun get(index: Int): String = items[index]
        override val size: Int @Synchronized get() = items.size
        @Synchronized fun snapshot(): List<String> {
            // The sink belongs to one command. Seal it even on timeout so a late line
            // cannot modify a result that a parser has already started consuming.
            sealed = true
            return if (items.isEmpty()) emptyList() else items
        }
    }

    companion object {
        private const val TAG = "KernelPilotRoot"
        const val QUEUE_MS = 15_000L
        const val MAX_LONG = 2
        const val MAX_RESTARTS = 2
        const val RESTART_WINDOW_MS = 10 * 60_000L
        private val shellStartFailed = ShellResult(ShellResult.SHELL_EXIT, emptyList(), listOf("Could not open the root worker shell"))
        private val busy = ShellResult(ShellResult.BUSY, emptyList(), listOf("Root shell busy"))
        private val stuck = ShellResult(ShellResult.BUSY, emptyList(), listOf("A kernel interface is not responding"))
    }
}
