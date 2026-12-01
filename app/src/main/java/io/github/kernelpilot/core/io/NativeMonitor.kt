package io.github.kernelpilot.core.io

import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** A pipe protocol over a private su process. Only recurring, unguarded reads use this lane. */
internal class NativeMonitor(
    executable: File,
    private val isRoot: () -> Boolean,
    private val start: () -> Process = {
        val command = "exec " + q(executable.absolutePath) + " 2>/dev/null"
        ProcessBuilder("su", "-c", command).start()
    },
) {
    private val lane = Mutex()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val generation = AtomicLong()
    private var worker: Worker? = null
    private var retryAt = 0L
    private val retiring = ArrayList<Request>(MAX_RETIRING)
    private val timeouts = ArrayDeque<Long>()

    fun invalidate() {
        val epoch = generation.incrementAndGet()
        io.launch {
            lane.withLock {
                if (generation.get() == epoch) {
                    worker?.takeIf { it.epoch != epoch }?.let {
                        worker = null
                        it.closeInput()
                    }
                    retryAt = 0L
                }
            }
        }
    }

    data class Result(val values: Map<String, String?>, val fallback: Set<String>)

    suspend fun read(
        paths: List<String>,
        timeoutMs: Long,
        permitted: (String) -> Boolean,
        interrupted: (String, Long) -> Unit,
    ): Result? = lane.withLock {
        val epoch = generation.get()
        val now = System.nanoTime()
        retiring.removeAll { it.finished }
        while (timeouts.firstOrNull()?.let { now - it >= RESTART_WINDOW_NS } == true) timeouts.removeFirst()
        if (!isRoot() || retiring.size >= MAX_RETIRING || timeouts.size > MAX_RETIRING || now < retryAt) return null
        val current = worker?.takeIf { it.epoch == epoch && it.alive() } ?: run {
            worker?.let { old -> io.launch { old.close() } }
            Worker(epoch).also { worker = it }
        }
        val allowed = paths.filter(permitted)
        if (allowed.isEmpty()) return Result(emptyMap(), emptySet())
        val request = Request(allowed, now + timeoutMs * NS_PER_MS)

        // Preserve the interruption record when the last subscriber leaves during a read.
        withContext(NonCancellable) {
            val result = io.async {
                try {
                    current.exchange(request) { generation.get() == epoch && isRoot() && permitted(it) }
                    true
                } catch (_: IOException) {
                    current.close()
                    false
                } finally {
                    request.finished = true
                }
            }
            val complete = withTimeoutOrNull(timeoutMs) { result.await() }
            val response = request.finish(complete == null, interrupted)
            if (complete != true) {
                worker = null
                if (complete == null) {
                    timeouts.addLast(now)
                    retiring += request
                    io.launch { current.closeInput() }
                }
                if (complete == false || !current.connected) {
                    retryAt = System.nanoTime() + if (current.connected) CRASH_RETRY_NS else START_RETRY_NS
                }
            }
            if (!isRoot() || generation.get() != epoch) Result(emptyMap(), emptySet()) else response
        }
    }

    private class Request(val paths: List<String>, val deadlineNs: Long) {
        @Volatile var finished = false
        private val values = LinkedHashMap<String, String?>()
        private val overflow = LinkedHashSet<String>()
        private var current = -1
        private var completed = 0
        private var startedAt = 0L
        private var expired = false

        @Synchronized fun begin(index: Int, permitted: (String) -> Boolean): Int {
            if (index != completed || index !in paths.indices) throw IOException("Invalid monitoring record")
            if (expired || System.nanoTime() >= deadlineNs) return STOP
            if (!permitted(paths[index])) return SKIP
            current = index
            startedAt = System.nanoTime()
            return READ
        }

        @Synchronized fun end(index: Int, value: String?, truncated: Boolean) {
            if (truncated) overflow += paths[index] else values[paths[index]] = value
            completed++
            current = -1
        }

        @Synchronized fun finish(timeout: Boolean, interrupted: (String, Long) -> Unit): Result {
            expired = true
            val index = current
            if (index >= 0) interrupted(paths[index], if (timeout) (System.nanoTime() - startedAt) / NS_PER_MS else 0L)
            val fallback = LinkedHashSet(overflow)
            for (i in completed until paths.size) if (i != index) fallback += paths[i]
            return Result(LinkedHashMap(values), fallback)
        }
    }

    private inner class Worker(val epoch: Long) {
        @Volatile private var process: Process? = null
        @Volatile var connected = false
            private set
        private lateinit var input: DataInputStream
        private lateinit var output: DataOutputStream
        private val plans = LinkedHashMap<List<String>, Int>(PLAN_LIMIT, 0.75f, true)
        private val bytes = ByteArray(16384)
        private val value = ByteArrayOutputStream(bytes.size)

        // exitValue also works on API 24.
        fun alive(): Boolean = try {
            process?.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }

        fun closeInput() { runCatching { process?.outputStream?.close() } }

        fun close() {
            closeInput()
            runCatching { process?.inputStream?.close() }
            runCatching { process?.errorStream?.close() }
        }

        fun exchange(request: Request, permitted: (String) -> Boolean) {
            if (process == null) {
                val child = start()
                process = child
                input = DataInputStream(BufferedInputStream(child.inputStream))
                output = DataOutputStream(BufferedOutputStream(child.outputStream))
                if (input.readInt() != HELLO) throw IOException("Invalid monitoring worker handshake")
                connected = true
            }
            val paths = request.paths
            val plan = plans[paths] ?: register(paths)
            output.writeInt(2)
            output.writeInt(plan)
            output.writeLong(request.deadlineNs)
            output.flush()
            while (true) {
                val index = input.readInt()
                if (index == -1) return
                val decision = request.begin(index, permitted)
                output.writeByte(decision)
                output.flush()
                if (decision == STOP) {
                    if (input.readInt() != -1) throw IOException("Invalid monitoring terminator")
                    return
                }
                if (decision == SKIP) {
                    request.end(index, null, false)
                    continue
                }
                value.reset()
                while (true) {
                    val size = input.readInt()
                    if (size <= 0) {
                        if (size < -3 || size == -1) throw IOException("Invalid monitoring status")
                        request.end(index, if (size == 0) value.toString("UTF-8").trim() else null, size == -3)
                        break
                    }
                    if (size > bytes.size || value.size() + size > MAX_VALUE_BYTES) throw IOException("Invalid monitoring payload")
                    input.readFully(bytes, 0, size)
                    value.write(bytes, 0, size)
                }
            }
        }

        private fun register(paths: List<String>): Int {
            val id = if (plans.size < PLAN_LIMIT) plans.size else {
                val oldest = plans.entries.iterator()
                val evicted = oldest.next().value
                oldest.remove()
                output.writeInt(3)
                output.writeInt(evicted)
                evicted
            }
            output.writeInt(1)
            output.writeInt(id)
            output.writeInt(paths.size)
            for (path in paths) {
                val encoded = path.toByteArray(Charsets.UTF_8)
                if (encoded.size > MAX_PATH_BYTES) throw IOException("Monitoring path too long")
                output.writeInt(encoded.size)
                output.write(encoded)
            }
            plans[paths] = id
            return id
        }
    }

    companion object {
        const val MAX_PATHS = 128
        private const val PLAN_LIMIT = 32
        private const val MAX_RETIRING = 2
        private const val MAX_PATH_BYTES = 512
        private const val MAX_VALUE_BYTES = 1024 * 1024
        private const val NS_PER_MS = 1_000_000L
        private const val RESTART_WINDOW_NS = 10 * 60_000L * NS_PER_MS
        private const val CRASH_RETRY_NS = 5_000L * NS_PER_MS
        private const val START_RETRY_NS = 60_000L * NS_PER_MS
        private const val HELLO = 0x4b504d01
        private const val STOP = 0
        private const val READ = 1
        private const val SKIP = 2
    }
}
