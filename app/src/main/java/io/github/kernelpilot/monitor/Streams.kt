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
                            if (throughUs == null && deadline?.hasPassedNow() == true) publish()
                            else if (throughUs != null || deadline == null)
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

    internal fun logcatBatches(history: List<Parse.KmsgRecord>): Flow<Batch> = flow<Event> {
        val cursor = LogcatCursor(history)
        emit(Event.History(null))
        records(cursor).collect { emit(it) }
    }.let { batchRecords(it, history.lastOrNull()?.seq) }.flowOn(Dispatchers.IO)

    // -T resumes inclusively. Several lines (including identical stack frames) can share a millisecond.
    internal class LogcatCursor(history: List<Parse.KmsgRecord>) {
        private var sequence = history.lastOrNull()?.seq ?: 0L
        private val stamp = history.lastOrNull()?.message?.take(18)
        private val replay = history.asReversed().asSequence().takeWhile { it.message.startsWith(stamp.orEmpty()) }
            .groupingBy { it.message }.eachCount().toMutableMap()
        val command = "exec logcat -v threadtime" + if (stamp == null) "" else " -T " + q(stamp)

        fun parse(line: String): Parse.KmsgRecord? {
            val match = prefix.find(line) ?: return null
            if (stamp != null && line.startsWith(stamp)) {
                val count = replay[line] ?: 0
                if (count > 0) {
                    replay[line] = count - 1
                    return null
                }
            } else if (replay.isNotEmpty()) replay.clear()
            val priority = when (match.groupValues[1]) {
                "F", "A" -> 2
                "E" -> 3
                "W" -> 4
                "I" -> 6
                else -> 7
            }
            return Parse.KmsgRecord(++sequence, -1, priority, line)
        }

        companion object {
            private val prefix = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}\s+\d+\s+\d+\s+([VDIWEFA])\s""")
        }
    }

    private fun records(logcat: LogcatCursor? = null): Flow<Event> = callbackFlow {
        val p = try {
            ProcessBuilder("su", "-c", logcat?.command ?: logCommand).redirectErrorStream(true).start()
        } catch (e: java.io.IOException) {
            close(e)
            return@callbackFlow
        }
        val reader = thread(name = if (logcat != null) "logcat" else "kmsg", isDaemon = true) {
            try {
                p.inputStream.bufferedReader().use { input ->
                    var lastError: String? = null
                    var throughUs: Long? = null
                    var pending = ArrayList<Parse.KmsgRecord>(READ_BATCH_SIZE)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (logcat == null && line.startsWith(HISTORY_PREFIX)) {
                            throughUs = historyTimeUs(line.removePrefix(HISTORY_PREFIX))
                            if (trySendBlocking(Event.History(throughUs)).isFailure) break
                        } else if (!line.startsWith(" ")) {
                            val row = if (logcat != null) logcat.parse(line) else Parse.kmsg(line)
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
                    else close(java.io.IOException(lastError ?: "Log process exited with $code"))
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
class FpsSource(
    private val priv: Privileged,
    private val clockNs: () -> Long = System::nanoTime,
) {
    private var layers: List<String> = emptyList()
    private var layerAt = Long.MIN_VALUE / 2
    private var component: String? = null
    private var activeLayers: List<String> = emptyList()
    private var lastLayerPresent = 0L
    private var drmProbeAt = Long.MIN_VALUE
    private var timelineProbeAt = Long.MIN_VALUE
    private var timelineMisses = 0
    private val displayHistory = DisplayFrameHistory()
    private var surfaceHistory = PresentationHistory()
    private val gfxHistory = PresentationHistory()
    private var coveragePeriodNs: Long? = null
    private var coverageSpanNs = 0L
    private var coverageFrames = 0
    private var preferredTimeline = false
    private var queryLatencyMs = 0L

    suspend fun sample(): Float? {
        if (!priv.isRoot) return null
        val started = clockNs()
        return try {
            onLane(Lane.FPS) { sampleOnFpsLane(started) }
        } finally {
            queryLatencyMs = (clockNs() - started).coerceAtLeast(0) / MILLI_NS
        }
    }

    /** Refresh rates bound how fast a ring can overwrite itself. They never enter FPS math. */
    internal fun nextDelayMs(settingMs: Long, displayHz: Float): Long {
        val requested = if (preferredTimeline && settingMs <= 1000) 400L else settingMs.coerceAtLeast(1000)
        val modePeriod = if (displayHz.isFinite() && displayHz > 0) (1_000_000_000.0 / displayHz).toLong() else null
        return presentationDelay(requested, coverageFrames, coveragePeriodNs, coverageSpanNs, modePeriod, queryLatencyMs)
    }

    private suspend fun sampleOnFpsLane(started: Long): Float? {
        coveragePeriodNs = null
        coverageSpanNs = 0L
        coverageFrames = 0
        preferredTimeline = false
        if (started >= timelineProbeAt) {
            val timeline = priv.run(
                "dumpsys SurfaceFlinger --frametimeline -all | " +
                    "grep -E '^(Number of display frames|Display Frame |Vsync Period:|Actual[[:space:]]*\\|)|^[[:space:]]+(Layer - |Token:|Present State)'",
                timeoutMs = 1200,
            )
            if (timeline.ok && timeline.out.any { it.startsWith("Number of display frames") }) {
                timelineMisses = 0
                preferredTimeline = true
                val rate = displayHistory.fps(timeline.out, clockNs())
                coveragePeriodNs = displayHistory.periodNs
                coverageSpanNs = displayHistory.retainedSpanNs
                coverageFrames = 48
                return rate
            }
            timelineMisses++
            if (timelineMisses >= 3) {
                val retryMs = (5_000L shl (timelineMisses - 3).coerceAtMost(4)).coerceAtMost(60_000L)
                timelineProbeAt = clockNs() + retryMs * MILLI_NS
            }
        }

        // Task-change callbacks are privileged and do not cover recreated surfaces or panels.
        // Query focus on the legacy path, then list layers only when their identity can change.
        val focusResult = priv.run(
            "dumpsys window displays 2>/dev/null | grep -E 'mCurrentFocus=|mFocusedApp='", timeoutMs = 1000,
        )
        val focus = focusResult.out.firstNotNullOfOrNull(::focusedComponent)
            ?: priv.run("dumpsys activity activities 2>/dev/null | grep -m1 topResumedActivity=", timeoutMs = 1000)
                .out.firstNotNullOfOrNull(::focusedComponent)
        if (focus != component) {
            component = focus
            layers = emptyList()
            activeLayers = emptyList()
            lastLayerPresent = 0
            layerAt = Long.MIN_VALUE / 2
            surfaceHistory = PresentationHistory()
        }

        if (focus != null) {
            val refresh = started - layerAt >= LAYER_LIST_NS
            if (refresh) discoverLayers(focus)
            val candidates = if (refresh || activeLayers.isEmpty()) layers else activeLayers
            var presents = readLayers(candidates)
            if (!refresh && started - layerAt >= STALE_LAYER_PROBE_NS &&
                (presents == null || presents.last() <= lastLayerPresent)
            ) {
                discoverLayers(focus)
                if (layers != candidates) presents = readLayers(layers)
            }
            val now = clockNs()
            if (presents != null && presents.isNotEmpty()) {
                if (lastLayerPresent in 1 until presents.first() && now - lastLayerPresent < IDLE_NS) {
                    // A disjoint ring cannot establish coverage of the missing interval.
                    surfaceHistory = PresentationHistory()
                }
                lastLayerPresent = maxOf(lastLayerPresent, presents.last())
                return surfaceHistory.fps(focus, presents, now)
            }
            val gfx = priv.run("dumpsys gfxinfo " + q(focus.substringBefore('/')) + " framestats", timeoutMs = 1500)
            val presentedAt = clockNs()
            val gfxTimes = gfxTimestamps(gfx.out, presentedAt)
            if (gfx.ok && gfxTimes.isNotEmpty()) {
                coverageFrames = 72
                coverageSpanNs = retainedSpan(gfxTimes)
                return gfxHistory.fps(focus, gfxTimes, presentedAt)
            }
        }
        if (started < drmProbeAt) return null
        val drm = priv.run("""for f in /sys/class/drm/sde-crtc-*/measured_fps; do
            [ -r "${'$'}f" ] && cat "${'$'}f"
        done; true""", timeoutMs = 1200)
        if (!drm.ok || drm.out.isEmpty()) drmProbeAt = clockNs() + 30_000L * MILLI_NS
        return drm.out.mapNotNull(::drmFps).maxOrNull()
    }

    private suspend fun discoverLayers(focus: String) {
        val result = priv.run("dumpsys SurfaceFlinger --list", timeoutMs = 1200)
        if (result.ok && result.out.isNotEmpty()) {
            layers = focusedLayers(focus, result.out)
            val stillPresent = activeLayers.filter { it in layers }
            if (activeLayers.isNotEmpty() && stillPresent.isEmpty()) {
                lastLayerPresent = 0L
                surfaceHistory = PresentationHistory()
            }
            activeLayers = stillPresent
            layerAt = clockNs()
        }
    }

    private suspend fun readLayers(candidates: List<String>): LongArray? {
        if (candidates.isEmpty()) return null
        val read = priv.run(latencyCommand(candidates), timeoutMs = 1500)
        if (!read.ok) return null
        val now = clockNs()
        val histories = readLatencyBatches(read.out, candidates.size, now)
        val valid = histories.keys.filter { histories.getValue(it).times.isNotEmpty() }
        val fresh = valid.filter { now - histories.getValue(it).times.last() < IDLE_NS }
        val chosen = fresh.ifEmpty { valid }
        if (chosen.isEmpty()) return null
        activeLayers = chosen.map(candidates::get)
        coverageFrames = 95
        coveragePeriodNs = chosen.minOf { histories.getValue(it).periodNs }
        coverageSpanNs = chosen.map { retainedSpan(histories.getValue(it).times) }.filter { it > 0 }.minOrNull() ?: 0L
        return if (chosen.size == 1) histories.getValue(chosen[0]).times
            else Timestamps().apply { chosen.forEach { index -> histories.getValue(index).times.forEach(::add) } }.sorted()
    }

    companion object {
        private const val MILLI_NS = 1_000_000L
        private const val STALE_LAYER_PROBE_NS = 500_000_000L
        private const val LAYER_LIST_NS = 3_000_000_000L
        private const val IDLE_NS = 750_000_000L
        private val measuredFps = Regex("fps:\\s*([0-9.]+)")

        private fun drmFps(line: String): Float? =
            measuredFps.find(line)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf(Float::isFinite)

        /** WindowManager prints the component inside Window{...}; transient windows may have none. */
        private val component = Regex("""([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)""")

        fun focusedComponent(line: String): String? {
            val start = line.indexOf('{')
            val end = line.lastIndexOf('}').takeIf { it > start } ?: line.length
            if (start < 0) return null
            return component.findAll(line, start + 1).firstOrNull {
                val first = it.range.first
                val last = it.range.last + 1
                last <= end && (first == start + 1 || line[first - 1] == ' ') &&
                    (last == end || line[last] == ' ')
            }?.value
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
            val present = latencyTimestamps(lines, nowNs)
            return if (present.isEmpty()) null else PresentationHistory().fps("layer", present, nowNs)
        }

        internal fun latencyPresents(lines: List<String>, nowNs: Long): List<Long> = latencyTimestamps(lines, nowNs).asList()

        internal fun fpsFromGfxInfo(lines: List<String>, nowNs: Long): Float? {
            val present = gfxTimestamps(lines, nowNs)
            return if (present.isEmpty()) null else PresentationHistory().fps("app", present, nowNs)
        }

        internal fun gfxPresents(lines: List<String>, nowNs: Long, includeDrawFlags: Boolean = false): List<Long> =
            gfxTimestamps(lines, nowNs, includeDrawFlags).asList()
    }
}

internal fun latencyCommand(layers: List<String>): String =
    layers.mapIndexed { index, layer -> "echo KP_LAYER_$index; dumpsys SurfaceFlinger --latency " + q(layer) }.joinToString("\n")

internal data class LayerTimestamps(val periodNs: Long, val times: LongArray)

internal fun readLatencyBatches(lines: List<String>, layers: Int, nowNs: Long): Map<Int, LayerTimestamps> = buildMap {
    var index = -1
    var start = 0
    for (end in 0..lines.size) {
        if (end < lines.size && !lines[end].startsWith("KP_LAYER_")) continue
        if (index in 0 until layers && start < end) {
            val records = lines.subList(start, end)
            val period = period(records)?.takeIf { it in 1_000_000..100_000_000 }
            if (period != null) put(index, LayerTimestamps(period, latencyTimestamps(records, nowNs)))
        }
        index = if (end == lines.size) -1 else lines[end].removePrefix("KP_LAYER_").toIntOrNull() ?: -1
        start = end + 1
    }
}

private fun period(lines: List<String>): Long? = lines.firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it > 0 }

private fun latencyTimestamps(lines: List<String>, nowNs: Long): LongArray {
    if (period(lines) == null) return LongArray(0)
    val times = Timestamps()
    for (index in 1 until lines.size) {
        val row = lines[index]
        var start = 0
        while (start < row.length && row[start].isWhitespace()) start++
        while (start < row.length && !row[start].isWhitespace()) start++
        while (start < row.length && row[start].isWhitespace()) start++
        var end = start
        while (end < row.length && !row[end].isWhitespace()) end++
        val present = Parse.decimal(row, start, end) ?: continue
        if (present in 1..nowNs && present != Long.MAX_VALUE) times.add(present)
    }
    return times.sorted()
}

internal fun gfxTimestamps(lines: List<String>, nowNs: Long, includeDrawFlags: Boolean = false): LongArray {
    var column = -1
    val times = Timestamps()
    for (raw in lines) {
        val line = raw.trim()
        if (line.startsWith("Flags,")) {
            column = line.split(',').indexOf("DisplayPresentTime")
            continue
        }
        if (column < 0) continue
        var end = line.indexOf(',')
        if (end < 0) continue
        val flags = Parse.decimal(line, 0, end) ?: continue
        // Layout, RenderThread and canvas draws can have actual display presents.
        if (flags != 0L && (!includeDrawFlags || flags !in 1L..7L)) continue
        var start = 0
        for (field in 0 until column) {
            if (end < 0) {
                start = -1
                break
            }
            start = end + 1
            end = line.indexOf(',', start)
        }
        if (start < 0) continue
        val present = Parse.decimal(line, start, if (end < 0) line.length else end) ?: continue
        if (present in 1..nowNs && present != Long.MAX_VALUE) times.add(present)
    }
    return times.sorted()
}

private class Timestamps {
    private var values = LongArray(128)
    private var size = 0

    fun add(value: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    fun sorted(): LongArray {
        java.util.Arrays.sort(values, 0, size)
        var unique = 0
        for (i in 0 until size) if (unique == 0 || values[unique - 1] != values[i]) values[unique++] = values[i]
        return values.copyOf(unique)
    }
}

/** Ignore sparse transition windows when estimating the capacity of a provider ring. */
internal fun retainedSpan(times: LongArray): Long =
    if (times.size >= 24) times.last() - times.first() else 0L

internal fun presentationDelay(
    requestedMs: Long,
    frames: Int,
    providerPeriodNs: Long?,
    retainedSpanNs: Long,
    displayPeriodNs: Long?,
    queryLatencyMs: Long,
): Long {
    val fastest = minOf(providerPeriodNs ?: Long.MAX_VALUE, displayPeriodNs ?: Long.MAX_VALUE)
    var budget = requestedMs
    if (frames > 0 && fastest != Long.MAX_VALUE) budget = minOf(budget, fastest * frames / 1_000_000L)
    if (retainedSpanNs > 0) budget = minOf(budget, retainedSpanNs * 3 / 4 / 1_000_000L)
    return (budget - queryLatencyMs).coerceAtLeast(25L)
}
