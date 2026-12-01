package io.github.kernelpilot.monitor

import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Kernel log via /dev/kmsg in a dedicated `su` process (dmesg_restrict blocks apps). Each open
 * of /dev/kmsg replays the ring buffer from its oldest record, then follows new records; the
 * record sequence numbers are the kernel's own, so they match `dmesg -r` style indexes.
 */
object KernelLogStream {
    internal sealed interface Event {
        data class History(val throughUs: Long?) : Event
        data class Records(val values: List<Parse.KmsgRecord>) : Event
    }

    internal data class Batch(val records: List<Parse.KmsgRecord>, val bytes: Int, val initial: Boolean)

    internal const val HISTORY_BYTES = 32 * 1024 * 1024
    internal fun recordSize(row: Parse.KmsgRecord): Int = 64 + row.message.length * 2

    private const val READ_BATCH_SIZE = 256
    private const val LIVE_BATCH_MS = 100L
    private const val HISTORY_PREFIX = "kernelpilot-history:"

    // On Android, -S uses a bounded syslog read instead of walking /dev/kmsg to find the tail.
    // Older variants can get the same timestamp through their regular dmesg implementation.
    private val logCommand = """
        tail_time() {
            sed -n 's/^<[0-9][0-9]*>[[:space:]]*\[[[:space:]]*\([0-9][0-9]*\.[0-9][0-9]*\)\].*/\1/p' |
                tail -n 1
        }
        stamp=$(dmesg -S -r -s 8192 2>/dev/null | tail_time)
        [ -n "${'$'}stamp" ] || stamp=$(dmesg -r -s 8192 2>/dev/null | tail_time)
        printf '$HISTORY_PREFIX%s\n' "${'$'}stamp"
        exec cat /dev/kmsg
    """.trimIndent()

    internal fun historyTimeUs(timestamp: String): Long? {
        val seconds = timestamp.substringBefore('.').toLongOrNull() ?: return null
        val fraction = timestamp.substringAfter('.', "").takeIf { it.length in 1..6 } ?: return null
        return seconds * 1_000_000L + (fraction.padEnd(6, '0').toIntOrNull() ?: return null)
    }

    internal fun batches(afterSequence: Long?): Flow<Batch> = batchRecords(records(), afterSequence).flowOn(Dispatchers.IO)

    internal fun batchRecords(events: Flow<Event>, afterSequence: Long?): Flow<Batch> = flow {
        coroutineScope {
            val incoming = events.produceIn(this)
            val pending = ArrayDeque<Parse.KmsgRecord>()
            var pendingBytes = 0
            var lastSequence = afterSequence
            var initial = true
            var throughUs: Long? = null
            var idleLimitMs = 0L
            var deadline: TimeSource.Monotonic.ValueTimeMark? = null

            suspend fun publish() {
                if (initial || pending.isNotEmpty()) emit(Batch(pending.toList(), pendingBytes, initial))
                initial = false
                pending.clear()
                pendingBytes = 0
                deadline = null
            }

            while (true) {
                val expires = deadline
                val next = if (expires == null) incoming.receiveCatching() else {
                    val remainingMs = -expires.elapsedNow().inWholeMilliseconds
                    withTimeoutOrNull(remainingMs.coerceAtLeast(1)) { incoming.receiveCatching() }
                }
                if (next == null) {
                    publish()
                    continue
                }
                val event = next.getOrNull()
                if (event == null) {
                    next.exceptionOrNull()?.let { throw it }
                    publish()
                    break
                }
                when (event) {
                    is Event.History -> {
                        throughUs = event.throughUs
                        // Legacy dmesg variants may omit a usable marker. Retain the drained-stream
                        // fallback for those devices and for a ring cleared during the snapshot.
                        idleLimitMs = if (throughUs == null) 150L else 500L
                        deadline = TimeSource.Monotonic.markNow() + idleLimitMs.milliseconds
                    }
                    is Event.Records -> {
                        event.values.forEach { row ->
                            if (lastSequence?.let { row.seq <= it } != true) {
                                pending.addLast(row)
                                pendingBytes += recordSize(row)
                                lastSequence = row.seq
                            }
                        }
                        while (pendingBytes > HISTORY_BYTES) pendingBytes -= recordSize(pending.removeFirst())
                        val watermark = throughUs
                        if (initial && watermark != null && event.values.any { it.timeUs >= watermark }) {
                            publish()
                        } else if (initial) {
                            deadline = TimeSource.Monotonic.markNow() + idleLimitMs.milliseconds
                        } else if (pending.isNotEmpty()) {
                            if (deadline == null) deadline = TimeSource.Monotonic.markNow() + LIVE_BATCH_MS.milliseconds
                            if (deadline?.hasPassedNow() == true) publish()
                        }
                    }
                }
            }
        }
    }

    private fun records(): Flow<Event> = callbackFlow {
        val p = try {
            ProcessBuilder("su", "-c", logCommand).redirectErrorStream(true).start()
        } catch (e: java.io.IOException) {
            close(e)
            return@callbackFlow
        }
        val reader = thread(name = "kmsg", isDaemon = true) {
            try {
                p.inputStream.bufferedReader().use { input ->
                    var lastError: String? = null
                    var throughUs: Long? = null
                    var pending = ArrayList<Parse.KmsgRecord>(READ_BATCH_SIZE)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.startsWith(HISTORY_PREFIX)) {
                            throughUs = historyTimeUs(line.removePrefix(HISTORY_PREFIX))
                            if (trySendBlocking(Event.History(throughUs)).isFailure) break
                        } else if (!line.startsWith(" ")) {
                            val row = Parse.kmsg(line)
                            if (row != null) {
                                pending.add(row)
                                val reached = throughUs?.let { row.timeUs >= it } == true
                                if (reached) throughUs = null
                                if (reached || pending.size >= READ_BATCH_SIZE || !input.ready()) {
                                    if (trySendBlocking(Event.Records(pending)).isFailure) break
                                    pending = ArrayList(READ_BATCH_SIZE)
                                }
                            } else if (line.isNotBlank()) {
                                lastError = line
                            }
                        }
                    }
                    if (pending.isNotEmpty()) trySendBlocking(Event.Records(pending))
                    val code = p.waitFor()
                    if (code == 0) close()
                    else close(java.io.IOException(lastError ?: "Kernel log process exited with $code"))
                }
            } catch (e: java.io.IOException) {
                close(e)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        awaitClose { p.destroy(); reader.interrupt() }
    }.buffer(8)
}
