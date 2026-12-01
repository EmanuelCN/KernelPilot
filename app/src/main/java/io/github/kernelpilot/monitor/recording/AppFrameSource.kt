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
    private var previousRead = 0L
    private var chosen: String? = null
    private var previousLayers = emptySet<String>()
    private val probed = mutableSetOf<String>()
    private val validated = mutableSetOf<String>()
    var intervalMs = 230L
        private set

    data class Read(val fromNs: Long, val presents: List<Long>, val source: String)

    suspend fun read(focus: String, startNs: Long, limitNs: Long): Read? = onLane(Lane.FPS) {
        val started = System.nanoTime()
        val prev = previousRead.takeIf { it > 0 } ?: startNs
        if (focus != component || started - listedAt >= DISCOVERY_NS) {
            val result = priv.run("dumpsys SurfaceFlinger --list", timeoutMs = 750)
            if (!result.ok || result.out.isEmpty()) return@onLane null
            layers = FpsSource.focusedLayers(focus, result.out, limit = 12).filter { appBufferLayer(target, it) }
            probed.clear()
            validated.retainAll(layers.toSet())
            listedAt = started
            component = focus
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
        if (native.isNotEmpty()) return@onLane null
        // Allow HWUI after a confirmed surface replacement, while an existing surface can
        // recover its preferred provider after a transient dump failure.
        if (chosen == LATENCY && layers.any { it in previousLayers }) return@onLane null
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

    private companion object {
        const val LATENCY = "SurfaceFlinger presents"
        const val HWUI = "HWUI display presents"
        const val DISCOVERY_NS = 450_000_000L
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
