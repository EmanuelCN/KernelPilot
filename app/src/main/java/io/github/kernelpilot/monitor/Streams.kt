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

/**
 * Visible composition rate from SurfaceFlinger. Older builds use layer presentation history,
 * HWUI frame stats, or a supported Qualcomm CRTC counter.
 */
class FpsSource(private val priv: Privileged) {
    private var layers: List<String> = emptyList()
    private var layerAt = Long.MIN_VALUE / 2
    private var packageName: String? = null
    private var activeLayer: String? = null
    private var hasDrmCounter = true
    private val displayHistory = DisplayFrameHistory()
    private val surfaceHistory = PresentationHistory()
    private val gfxHistory = PresentationHistory()
    internal var hasDisplayTimeline = true
        private set
    private var timelineMisses = 0

    suspend fun sample(): Float? {
        if (!priv.isRoot) return null
        if (hasDisplayTimeline) {
            // Reuse a root shell without making other monitoring wait on SurfaceFlinger.
            val timeline = onLane(Lane.FPS) {
                priv.run(
                    "dumpsys SurfaceFlinger --frametimeline -all | " +
                        "grep -E '^(Number of display frames|Display Frame |Actual[[:space:]]*\\|)|^[[:space:]]+(Layer - |Token:|Present State)'",
                    timeoutMs = 1200,
                )
            }
            if (timeline.ok && timeline.out.any { it.startsWith("Number of display frames") }) {
                timelineMisses = 0
                return displayHistory.fps(timeline.out, System.nanoTime())
            }
            if (++timelineMisses >= 3) hasDisplayTimeline = false
        }

        val now = System.nanoTime() / 1_000_000
        val refreshLayers = now - layerAt > 3000
        if (refreshLayers) {
            val focus = priv.runLong(
                "dumpsys window displays 2>/dev/null | grep -E 'mCurrentFocus=|mFocusedApp='",
                timeoutMs = 2000,
            ).out.firstNotNullOfOrNull(::focusedComponent)
                ?: priv.runLong("dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity=",
                    timeoutMs = 2000).out.firstNotNullOfOrNull(::focusedComponent)
            packageName = focus?.substringBefore('/')
            layers = if (focus == null) emptyList() else
                focusedLayers(focus, priv.runLong("dumpsys SurfaceFlinger --list", timeoutMs = 2000).out)
            activeLayer = activeLayer?.takeIf { it in layers }
            layerAt = now
        }
        var idle = false
        for (layer in listOfNotNull(activeLayer) + layers.filterNot { it == activeLayer }) {
            val out = priv.runLong("dumpsys SurfaceFlinger --latency ${q(layer)}", timeoutMs = 1500).out
            val nowNs = System.nanoTime()
            val presents = latencyPresents(out, nowNs)
            if (presents.isEmpty()) continue
            // Empty or idle history on a candidate can be a hidden layer. Keep a previously
            // active surface until another focused layer actually presents.
            val fresh = nowNs - presents.last() < 750_000_000L
            if (fresh || (!refreshLayers && layer == activeLayer)) {
                activeLayer = layer
                return surfaceHistory.fps(layer, presents, nowNs)
            }
            idle = true
        }
        if (idle) return 0f
        packageName?.let { pkg ->
            val data = priv.runLong("dumpsys gfxinfo ${q(pkg)} framestats", timeoutMs = 1500).out
            val nowNs = System.nanoTime()
            val presents = gfxPresents(data, nowNs)
            if (presents.isNotEmpty()) return gfxHistory.fps(pkg, presents, nowNs)
        }
        if (!hasDrmCounter) return null
        val drm = priv.run("""for f in /sys/class/drm/sde-crtc-*/measured_fps; do
            [ -r "${'$'}f" ] && cat "${'$'}f"
        done; true""")
        if (drm.ok && drm.out.isEmpty()) hasDrmCounter = false
        return drm.out.mapNotNull(::drmFps).maxOrNull()
    }

    companion object {
        private val measuredFps = Regex("fps:\\s*([0-9.]+)")

        private fun drmFps(line: String): Float? =
            measuredFps.find(line)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf(Float::isFinite)

        /** WindowManager prints the component inside Window{...}; transient windows may have none. */
        private val component = Regex("""([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)""")

        fun focusedComponent(line: String): String? {
            val record = line.substringAfter('{', "").substringBeforeLast('}')
            return record.split(' ').firstOrNull(component::matches)
        }

        internal fun focusedLayers(comp: String, lines: List<String>, limit: Int = 4): List<String> {
            val pkg = comp.substringBefore('/')
            val packageToken = Regex("""(?<![\w.])${Regex.escape(pkg)}(?![\w.])""")
            return lines.asSequence().map { line ->
                line.trim().removePrefix("RequestedLayerState{").substringBefore(" parentId=")
                    .substringBefore(" z=").removeSuffix("}")
            }.filter {
                packageToken.containsMatchIn(it) && PerfMonService.WINDOW_TITLE !in it &&
                    !it.startsWith("ActivityRecord") && "InputSink" !in it && "Snapshot" !in it
            }
                .distinct().sortedBy {
                    when {
                        "SurfaceView" in it && "BLAST" in it -> 0
                        "SurfaceView" in it -> 1
                        it.startsWith("VRI-") -> 2
                        comp in it -> 3
                        else -> 4
                    }
                }.take(limit).toList()
        }

        /**
         * Lines after the first are "desired actual ready" in CLOCK_MONOTONIC ns (same clock as
         * System.nanoTime); INT64_MAX marks pending frames. The header is a display period.
         * The presentation timestamps carry the app's actual frame rate.
         */
        fun fpsFromLatency(lines: List<String>, nowNs: Long): Float? {
            val present = latencyPresents(lines, nowNs)
            return present.takeIf { it.isNotEmpty() }?.let { PresentationHistory().fps("layer", it, nowNs) }
        }

        internal fun latencyPresents(lines: List<String>, nowNs: Long): List<Long> {
            if (lines.firstOrNull()?.trim()?.toLongOrNull()?.let { it > 0 } != true) return emptyList()
            return presents(lines.asSequence().drop(1).map { row ->
                val first = row.indexOfFirst { !it.isWhitespace() }
                val firstEnd = if (first < 0) -1 else row.indexOfWhitespace(first)
                var start = firstEnd
                while (start in row.indices && row[start].isWhitespace()) start++
                if (start in row.indices) row.substring(start, row.indexOfWhitespace(start)) else null
            }, nowNs)
        }

        private fun String.indexOfWhitespace(from: Int): Int {
            var end = from
            while (end < length && !this[end].isWhitespace()) end++
            return end
        }

        internal fun fpsFromGfxInfo(lines: List<String>, nowNs: Long): Float? =
            gfxPresents(lines, nowNs).takeIf { it.isNotEmpty() }?.let {
                PresentationHistory().fps("app", it, nowNs)
            }

        internal fun gfxPresents(lines: List<String>, nowNs: Long, includeDrawFlags: Boolean = false): List<Long> {
            var column = -1
            val rawPresents = lines.asSequence().mapNotNull { raw ->
                val line = raw.trim()
                if (line.startsWith("Flags,")) column = line.split(',').indexOf("DisplayPresentTime")
                // Layout, RenderThread animation and Canvas flags can still have a real
                // display present. The skipped-frame flag (8) and unknown flags are excluded.
                val flags = line.substringBefore(',').toIntOrNull()
                if (column < 0 || flags == null || (flags != 0 && (!includeDrawFlags || flags !in 1..7))) null
                else line.split(',').getOrNull(column)
            }
            return presents(rawPresents, nowNs)
        }

        private fun presents(raw: Sequence<String?>, nowNs: Long): List<Long> = raw
            .mapNotNull { it?.toLongOrNull() }
            .filter { it > 0 && it != Long.MAX_VALUE && it <= nowNs }
            .distinct().sorted().toList()
    }
}
