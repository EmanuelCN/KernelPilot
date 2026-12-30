package io.github.kernelpilot.monitor.recording

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.monitor.FpsSource
import io.github.kernelpilot.monitor.gfxTimestamps
import io.github.kernelpilot.monitor.latencyCommand
import io.github.kernelpilot.monitor.readLatencyBatches
import io.github.kernelpilot.monitor.retainedSpan

/** Only package-attributed buffer presents are accepted, even during a window transition. */
internal class AppFrameSource(private val priv: Privileged, private val target: String) {
    private var component = ""
    private var layers = emptyList<String>()
    private var listedAt = Long.MIN_VALUE / 2
    private var listEmpty = false
    private var previousRead = 0L
    private var chosen: String? = null
    private var previousLayers = emptySet<String>()
    private val probed = mutableSetOf<String>()
    private val validated = mutableSetOf<String>()
    private val timelineHistory = AppFrameTimelineHistory(target)
    private var timelineUnsupportedAt = Long.MIN_VALUE / 2
    var intervalMs = 230L
        private set

    data class Read(val fromNs: Long, val presents: List<Long>, val source: String)

    suspend fun read(focus: String, startNs: Long, limitNs: Long): Read? = onLane(Lane.FPS) {
        val started = System.nanoTime()
        val prev = previousRead.takeIf { it > 0 } ?: startNs
        val discoveryInterval = if (listEmpty) EMPTY_LIST_RETRY_NS else DISCOVERY_NS
        if (focus != component || started - listedAt >= discoveryInterval) {
            val result = priv.run("dumpsys SurfaceFlinger --list", timeoutMs = 750)
            if (result.ok) {
                listEmpty = result.out.isEmpty()
                layers = if (listEmpty) emptyList()
                else FpsSource.focusedLayers(focus, result.out, limit = 12).filter { appBufferLayer(target, it) }
                probed.clear()
                validated.retainAll(layers.toSet())
                listedAt = started
                component = focus
            } else if (focus != component) {
                layers = emptyList()
                probed.clear()
                validated.clear()
                component = focus
            }
        }
        val native = layers.filter { "SurfaceView" in it }
        val eligible = native.ifEmpty { layers }
        // Discover buffer producers once per surface lifetime. Parent/metadata layers often
        // have no history, and repeatedly dumping those only increases the risk of ring loss.
        val candidates = if (eligible.any { it in validated }) {
            eligible.filter { it in validated || it !in probed }
        } else eligible
        if (candidates.isNotEmpty()) {
            val result = priv.run(latencyCommand(candidates), timeoutMs = 950)
            if (result.ok) {
                val histories = latencyHistories(result.out, candidates, System.nanoTime())
                probed.addAll(histories.keys)
                histories.forEach { (layer, history) -> if (history.presents.isNotEmpty()) validated.add(layer) }
                val supported = histories.filterKeys { it in validated }
                // Native content has priority over its Android controls and window chrome.
                if (supported.isNotEmpty()) {
                    val shortestPeriod = supported.values.minOf { it.periodNs }
                    // Recent AOSP retains 64 display frames, and earlier layer rings retain 127.
                    // Leave headroom for other displays, a slow command and the present fence.
                    val nominal = (shortestPeriod * 28 / MILLI_NS).coerceIn(75L, 475L)
                    val span = supported.values.map { it.spanNs }.filter { it > 0 }.minOrNull()
                    intervalMs = if (span == null) nominal else minOf(nominal, (span * 3 / 4 / MILLI_NS).coerceAtLeast(25L))
                    val sameProvider = chosen == LATENCY
                    val from = coverageStart(prev, startNs, supported.mapValues { it.value.presents },
                        if (sameProvider) previousLayers else emptySet())
                    if (from < limitNs) {
                        previousLayers = supported.keys
                        previousRead = limitNs
                        chosen = LATENCY
                    }
                    val presents = if (supported.size == 1) supported.values.first().presents
                        else supported.values.flatMap { it.presents }.distinct().sorted()
                    return@onLane Read(from, presents, LATENCY)
                }
            }
        }
        // Keep an existing validated latency surface through a transient dump failure.
        if (chosen == LATENCY && layers.any { it in previousLayers }) return@onLane null
        // Android 14+ new SurfaceFlinger frontend can leave --list and --latency empty while
        // --frametimeline still carries per-layer actual presents (including SurfaceView).
        if (started >= timelineUnsupportedAt) {
            val timeline = priv.run(FRAMETIMELINE_COMMAND, timeoutMs = 1200)
            if (timeline.ok && timeline.out.any { it.startsWith("Number of display frames") }) {
                val read = timelineHistory.read(timeline.out, System.nanoTime(), startNs, prev, limitNs)
                if (read != null) {
                    val shortestPeriod = timelineHistory.periodNs ?: 8_333_333L
                    val nominal = (shortestPeriod * 28 / MILLI_NS).coerceIn(75L, 475L)
                    val span = timelineHistory.retainedSpanNs
                    intervalMs = if (span > 0) minOf(nominal, (span * 3 / 4 / MILLI_NS).coerceAtLeast(25L)) else nominal
                    if (read.fromNs < limitNs) {
                        previousRead = limitNs
                        previousLayers = emptySet()
                        chosen = FRAMETIMELINE
                    }
                    return@onLane read
                }
            } else if (timeline.ok) {
                timelineUnsupportedAt = started + EMPTY_LIST_RETRY_NS
            }
        }
        if (native.isNotEmpty()) return@onLane null
        val gfx = priv.run("dumpsys gfxinfo " + q(target) + " framestats", timeoutMs = 750)
        if (!gfx.ok) return@onLane null
        val now = System.nanoTime()
        val times = gfxTimestamps(gfx.out, now, includeDrawFlags = true)
        if (times.isEmpty()) return@onLane null
        val span = retainedSpan(times)
        intervalMs = if (span > 0) (span * 3 / 4 / MILLI_NS).coerceIn(25L, 230L) else 230L
        val presents = times.asList()
        val from = if (previousLayers.isEmpty() && previousRead > 0 && presents.first() <= prev) prev
            else maxOf(prev, presents.first())
        if (from < limitNs) {
            previousRead = limitNs
            previousLayers = emptySet()
            chosen = HWUI
        }
        Read(from, presents, HWUI)
    }

    internal companion object {
        const val LATENCY = "SurfaceFlinger presents"
        const val FRAMETIMELINE = "SurfaceFlinger FrameTimeline"
        const val HWUI = "HWUI display presents"
        private const val DISCOVERY_NS = 450_000_000L
        private const val EMPTY_LIST_RETRY_NS = 5_000_000_000L
        private const val FRAMETIMELINE_COMMAND =
            "dumpsys SurfaceFlinger --frametimeline -all | " +
                "grep -E '^(Number of display frames|Display Frame |Vsync Period:|Actual[[:space:]]*\\|)|" +
                "^[[:space:]]+(Layer - |Token:|Is Buffer\\?:|Present State)'"
    }
}

/**
 * Per-app presentation reader backed by `dumpsys SurfaceFlinger --frametimeline -all`.
 * FrameTimeline timestamps are relative to the first display frame in each dump and rounded
 * to 10 us, so overlapping `(layer, token)` anchors keep dumps on one monotonic clock.
 */
internal class AppFrameTimelineHistory(private val target: String) {
    private var previous = emptyList<TimelineFrame>()
    private var offsetNs = 0L
    private var lastEmittedPresentNs = Long.MIN_VALUE
    var periodNs: Long? = null
        private set
    var retainedSpanNs = 0L
        private set

    fun read(
        lines: List<String>,
        nowNs: Long,
        startNs: Long,
        previousRead: Long,
        limitNs: Long,
    ): AppFrameSource.Read? {
        val count = lines.firstOrNull { it.startsWith("Number of display frames") }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: return null
        val frames = parse(lines)
        if (frames.isEmpty()) {
            if (count != 0) return null
            previous = emptyList()
            lastEmittedPresentNs = Long.MIN_VALUE
            periodNs = null
            retainedSpanNs = 0L
            return AppFrameSource.Read(maxOf(startNs, previousRead), emptyList(), AppFrameSource.FRAMETIMELINE)
        }
        retainedSpanNs = if (frames.size >= 24) frames.last().timeNs - frames.first().timeNs else 0L
        val identical = frames == previous
        val aligned: Boolean
        if (identical) {
            aligned = true
        } else if (previous.isEmpty()) {
            aligned = false
            offsetNs = nowNs - frames.last().timeNs
            lastEmittedPresentNs = Long.MIN_VALUE
        } else {
            val oldAnchors = anchors(previous)
            val matches = anchors(frames).mapNotNull { (key, time) ->
                oldAnchors[key]?.let { it - time }
            }.sorted()
            val shift = matches.getOrNull(matches.size / 2)
            aligned = shift != null && matches.last() - matches.first() <= ROUNDING_TOLERANCE_NS
            if (aligned) {
                offsetNs += checkNotNull(shift)
            } else {
                offsetNs = nowNs - frames.last().timeNs
                lastEmittedPresentNs = Long.MIN_VALUE
            }
        }
        previous = frames

        val firstAbs = frames.first().timeNs + offsetNs
        val fromNs = maxOf(startNs, previousRead, firstAbs)

        val useNative = frames.any { it.hasNative }
        val presents = frames.asSequence()
            .filter { if (useNative) it.hasNative else it.hasApp }
            .map { it.timeNs + offsetNs }
            .filter { it > lastEmittedPresentNs + ROUNDING_TOLERANCE_NS }
            .toList()
        if (fromNs < limitNs) {
            presents.asSequence().filter { it in fromNs until limitNs }.maxOrNull()
                ?.let { lastEmittedPresentNs = it }
        }
        return AppFrameSource.Read(fromNs, presents, AppFrameSource.FRAMETIMELINE)
    }

    private data class Surface(val layer: String, val token: Long)
    private data class TimelineFrame(
        val timeNs: Long,
        val hasApp: Boolean,
        val hasNative: Boolean,
        val surfaces: Set<Surface>,
    )

    private fun anchors(frames: List<TimelineFrame>): Map<Surface, Long> {
        val times = mutableMapOf<Surface, Long>()
        for (frame in frames) for (surface in frame.surfaces) {
            val existing = times.putIfAbsent(surface, frame.timeNs)
            if (existing != null && existing != frame.timeNs) times[surface] = Long.MIN_VALUE
        }
        return times.filterValues { it != Long.MIN_VALUE }
    }

    private fun parse(lines: List<String>): List<TimelineFrame> {
        val frames = sortedMapOf<Long, TimelineFrame>()
        var timeNs: Long? = null
        var layer: String? = null
        var token: Long? = null
        var isBuffer: Boolean? = null
        var presented = false
        var hasApp = false
        var hasNative = false
        val surfaces = mutableSetOf<Surface>()
        val attributed = HashMap<String, Boolean>()
        var fastest = Long.MAX_VALUE

        fun flushLayer() {
            val currentLayer = layer ?: return
            if (presented) {
                token?.let { surfaces.add(Surface(currentLayer, it)) }
                if (isBuffer != false && attributed.getOrPut(currentLayer) { appBufferLayer(target, currentLayer) }) {
                    hasApp = true
                    if ("SurfaceView" in currentLayer) hasNative = true
                }
            }
            layer = null
            token = null
            isBuffer = null
            presented = false
        }

        fun flushFrame() {
            flushLayer()
            val time = timeNs ?: return
            val existing = frames[time]
            frames[time] = TimelineFrame(
                time,
                hasApp || existing?.hasApp == true,
                hasNative || existing?.hasNative == true,
                surfaces + existing?.surfaces.orEmpty(),
            )
            timeNs = null
            hasApp = false
            hasNative = false
            surfaces.clear()
        }

        for (line in lines) {
            val field = line.trimStart()
            when {
                field.startsWith("Display Frame ") -> flushFrame()
                field.startsWith("Layer - ") -> {
                    flushLayer()
                    layer = field.removePrefix("Layer - ").removePrefix("TX - ").trimEnd().removeSuffix(" [*]")
                }
                field.startsWith("Token:") -> token = field.substringAfter(':').trim().toLongOrNull()?.takeIf { it >= 0 }
                field.startsWith("Is Buffer?:") -> isBuffer = field.substringAfter(':').trim().let {
                    when (it) {
                        "1" -> true
                        "0" -> false
                        else -> null
                    }
                }
                field.startsWith("Present State") && field.substringAfter(':').trim() == "Presented" -> presented = true
                field.startsWith("Vsync Period:") -> {
                    val period = field.substringAfter(':').trim().toDoubleOrNull()
                    if (period != null && period in 1.0..100.0) fastest = minOf(fastest, (period * MILLI_NS).toLong())
                }
                line == field && field.startsWith("Actual") && '|' in field -> {
                    val value = field.substringAfterLast('|').trim().toDoubleOrNull()
                    timeNs = value?.takeIf { it.isFinite() && it in 0.0..86_400_000.0 }
                        ?.let { (it * MILLI_NS).toLong() }
                }
            }
        }
        flushFrame()
        periodNs = fastest.takeUnless { it == Long.MAX_VALUE }
        return frames.values.toList()
    }

    private companion object {
        const val ROUNDING_TOLERANCE_NS = 30_000L
    }
}

internal data class ForegroundApp(val component: String?, val systemPanel: Boolean = false) {
    val packageName get() = component?.substringBefore('/')
}

internal class ForegroundAppSource(private val priv: Privileged) {
    private var command = "dumpsys window displays"

    suspend fun read(): ForegroundApp = onLane(Lane.FPS) {
        val query = " | grep -E 'Display: mDisplayId=|mCurrentFocus=|mFocusedApp='"
        val result = priv.run(command + query, timeoutMs = 750)
        if (result.out.isNotEmpty() || command == "dumpsys window windows") return@onLane foregroundApp(result.out)
        val fallback = priv.run("dumpsys window windows" + query, timeoutMs = 750)
        if (fallback.out.isNotEmpty()) command = "dumpsys window windows"
        foregroundApp(fallback.out)
    }
}

internal fun foregroundApp(lines: List<String>): ForegroundApp {
    val primary = lines.indexOfFirst { it.trimStart().startsWith("Display: mDisplayId=0 ") }
    val display = if (primary < 0) lines else lines.asSequence().drop(primary + 1)
        .takeWhile { !it.trimStart().startsWith("Display: mDisplayId=") }.toList()
    val window = display.firstOrNull { it.trimStart().startsWith("mCurrentFocus=") }
    val windowComponent = window?.let(FpsSource::focusedComponent)
    val focusedApp = display.firstOrNull { it.trimStart().startsWith("mFocusedApp=") }?.let(FpsSource::focusedComponent)
    val hasPanel = window != null && (
        "NotificationShade" in window || "ControlCenter" in window || "NotificationPanel" in window ||
            windowComponent?.substringBefore('/') == "com.android.systemui" ||
            window.substringAfterLast(' ').trimEnd('}') in setOf("StatusBar", "QuickSettings")
        )
    return if (hasPanel) ForegroundApp(focusedApp, systemPanel = true)
        else ForegroundApp(focusedApp ?: windowComponent)
}

internal fun appBufferLayer(target: String, name: String): Boolean {
    if (name.contains("Splash Screen") || name.contains("Starting ") || name.contains("InputSink") ||
        name.contains("Snapshot") || name.contains("animation-leash")) return false
    val rendered = name.startsWith("VRI-") || name.startsWith("SurfaceView") ||
        name.substringBefore(' ').matches(Regex("[0-9a-fA-F]+")) || name.startsWith("$target/")
    return rendered && Regex("""(?<![\w.])${Regex.escape(target)}(?![\w.])""").containsMatchIn(name)
}

internal data class LatencyHistory(val periodNs: Long, val presents: List<Long>, val spanNs: Long = 0)

internal fun latencyHistories(lines: List<String>, layers: List<String>, nowNs: Long): Map<String, LatencyHistory> =
    readLatencyBatches(lines, layers.size, nowNs).map { (index, history) ->
        layers[index] to LatencyHistory(history.periodNs, history.times.asList(), retainedSpan(history.times))
    }.toMap()

internal fun coverageStart(
    previous: Long, start: Long, histories: Map<String, List<Long>>, oldLayers: Set<String>,
): Long {
    val retained = histories.filterKeys { it in oldLayers }
    // A ring that no longer overlaps a previous read could have dropped records. A newly
    // discovered surface can establish coverage from its first observed present.
    val required = (retained.ifEmpty { histories }).values.maxOf { frames ->
        maxOf(previous, frames.firstOrNull() ?: previous)
    }
    return maxOf(start, previous, required)
}
