package io.github.kernelpilot.monitor

import java.util.TreeSet

/** Bounded actual-present history, in either the source clock or an aligned relative clock. */
internal class PresentationHistory {
    private val frames = TreeSet<Long>()
    private var source: String? = null

    fun fps(source: String, presents: List<Long>, nowNs: Long): Float? {
        if (source != this.source) {
            frames.clear()
            this.source = source
        }
        frames.addAll(presents)
        frames.headSet(nowNs - 2 * IDLE_NS).clear()
        while (frames.size > 512) frames.pollFirst()
        val last = frames.lastOrNull() ?: return 0f
        if (nowNs - last >= IDLE_NS) return 0f
        var first = last
        var count = 0
        for (present in frames.descendingSet()) {
            if (last - present > WINDOW_NS || first - present >= IDLE_NS) break
            first = present
            count++
        }
        // A single present doesn't establish cadence. Two actual presents establish one interval.
        if (count < 2 || last == first) return null
        return ((count - 1) * 1_000_000_000.0 / (last - first)).toFloat()
    }

    private companion object {
        const val WINDOW_NS = 500_000_000L
        const val IDLE_NS = 750_000_000L
    }
}

/** FrameTimeline dump timestamps are relative to the first display frame in that dump. */
internal class DisplayFrameHistory {
    private var previous = emptyList<Present>()
    private var previousOffset = 0L
    private var lastAdvance = 0L
    private var timeline = 0L
    private val history = PresentationHistory()

    fun fps(lines: List<String>, nowNs: Long): Float? {
        val count = lines.firstOrNull { it.startsWith("Number of display frames") }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: return null
        val frames = parse(lines)
        if (frames.isEmpty()) {
            if (count != 0) return null
            previous = emptyList()
            timeline++
            return 0f
        }
        if (frames != previous) {
            val oldAnchors = anchors(previous)
            val matches = anchors(frames).mapNotNull { (key, time) ->
                oldAnchors[key]?.let { it - time }
            }.sorted()
            // One unique matching surface token can align dumps. Millisecond text is rounded
            // to 10 microseconds, so use the median when several anchors overlap.
            val shift = matches.getOrNull(matches.size / 2)
            val aligned = shift != null && matches.last() - matches.first() <= 30_000L
            if (!aligned) {
                timeline++
                previousOffset = 0L
            } else {
                previousOffset += checkNotNull(shift)
            }
            if (!aligned || frames.last().timeNs + checkNotNull(shift) >
                previous.last().timeNs + 30_000L) lastAdvance = nowNs
            previous = frames
        }

        // Replayed timestamps can differ by a rounding tick after the dump's origin moves.
        // Only append the suffix beyond the last aligned display present.
        val newest = frames.last().timeNs + previousOffset
        val elapsed = (nowNs - lastAdvance).coerceAtLeast(0)
        val alreadySeen = if (lastTimeline == timeline) lastDisplay else Long.MIN_VALUE
        val content = frames.filter { it.content && it.timeNs + previousOffset > alreadySeen }
            .map { it.timeNs + previousOffset }
        lastTimeline = timeline
        lastDisplay = newest + 30_000L
        return history.fps("display:$timeline", content, newest + elapsed)
    }

    private var lastTimeline = -1L
    private var lastDisplay = Long.MIN_VALUE
    private data class Surface(val layer: String, val token: Long)
    private data class Present(val timeNs: Long, val content: Boolean, val surfaces: Set<Surface>)

    private fun anchors(frames: List<Present>): Map<Surface, Long> {
        val times = mutableMapOf<Surface, Long>()
        for (frame in frames) for (surface in frame.surfaces) {
            val previous = times.putIfAbsent(surface, frame.timeNs)
            if (previous != null && previous != frame.timeNs) times[surface] = Long.MIN_VALUE
        }
        return times.filterValues { it != Long.MIN_VALUE }
    }

    private fun parse(lines: List<String>): List<Present> {
        val frames = sortedMapOf<Long, Present>()
        var timeNs: Long? = null
        var layer: String? = null
        var content = false
        var token: Long? = null
        val surfaces = mutableSetOf<Surface>()

        fun addFrame() {
            val time = timeNs ?: return
            val existing = frames[time]
            frames[time] = Present(time, content || existing?.content == true, surfaces + existing?.surfaces.orEmpty())
        }

        for (line in lines) {
            val field = line.trimStart()
            when {
                field.startsWith("Display Frame ") -> {
                    addFrame()
                    timeNs = null
                    layer = null
                    content = false
                    token = null
                    surfaces.clear()
                }
                field.startsWith("Layer - ") -> {
                    layer = field.removePrefix("Layer - ").removePrefix("TX - ").trimEnd().removeSuffix(" [*]")
                    token = null
                }
                field.startsWith("Token:") -> token = field.substringAfter(':').trim().toLongOrNull()?.takeIf { it >= 0 }
                field.startsWith("Present State") && field.substringAfter(':').trim() == "Presented" -> {
                    val currentLayer = layer ?: continue
                    token?.let { surfaces.add(Surface(currentLayer, it)) }
                    if (isContent(currentLayer)) content = true
                }
                line == field && field.startsWith("Actual") && '|' in field -> {
                    val value = field.substringAfterLast('|').trim().toDoubleOrNull()
                    timeNs = value?.takeIf { it.isFinite() && it in 0.0..86_400_000.0 }
                        ?.let { (it * 1_000_000.0).toLong() }
                }
            }
        }
        addFrame()
        return frames.values.toList()
    }

    private companion object {
        // Modern Android can report a blank VRI name for the PerfMon overlay. Only app
        // component layers and task animation transactions count as visible content.
        val componentLayer = Regex("""[\w.]+/[\w.$]+""")
        val taskLayer = Regex("""(?:Surface\(name=)?Task=\d+(?:#\d+)?(?:\)/.+_transition-leash(?:#\d+)?)?""")

        fun isContent(layer: String): Boolean =
            PerfMonService.WINDOW_TITLE !in layer &&
                (componentLayer.containsMatchIn(layer) || taskLayer.matches(layer))
    }
}
