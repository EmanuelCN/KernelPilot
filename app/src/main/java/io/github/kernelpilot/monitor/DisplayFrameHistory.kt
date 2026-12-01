package io.github.kernelpilot.monitor

/** Bounded actual-present history, in either the source clock or an aligned relative clock. */
internal class PresentationHistory {
    private var frames = LongArray(512)
    private var scratch = LongArray(frames.size)
    private var size = 0
    private var source: Any? = null

    fun fps(source: Any, presents: List<Long>, nowNs: Long): Float? =
        fps(source, presents.toLongArray().also { it.sort() }, nowNs)

    fun fps(source: Any, presents: LongArray, nowNs: Long, count: Int = presents.size): Float? {
        if (source != this.source) {
            size = 0
            this.source = source
        }
        // Merge newest first, retaining overlap once and bounding memory on vendor histories.
        if (count != 0) {
            var a = size - 1
            var b = count - 1
            var output = scratch.size
            val cutoff = nowNs - 2 * IDLE_NS
            while (output > 0 && (a >= 0 || b >= 0)) {
                val value = if (a >= 0 && (b < 0 || frames[a] >= presents[b])) frames[a--] else presents[b--]
                if (value < cutoff) break
                if (output == scratch.size || value != scratch[output]) scratch[--output] = value
            }
            size = scratch.size - output
            scratch.copyInto(scratch, startIndex = output)
            val previous = frames
            frames = scratch
            scratch = previous
        }
        if (size == 0) return 0f
        val last = frames[size - 1]
        if (nowNs - last >= IDLE_NS) return 0f
        var first = last
        var i = size - 1
        while (i > 0) {
            val present = frames[i - 1]
            if (last - present > WINDOW_NS || first - present >= IDLE_NS) break
            first = present
            i--
        }
        val intervals = size - 1 - i
        return if (intervals == 0) null else (intervals * 1_000_000_000.0 / (last - first)).toFloat()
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
    private var lastLines: List<String>? = null
    private var content = LongArray(64)
    var periodNs: Long? = null
        private set
    var retainedSpanNs = 0L
        private set

    fun fps(lines: List<String>, nowNs: Long): Float? {
        val count = lines.firstOrNull { it.startsWith("Number of display frames") }
            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: return null
        val frames = if (lines == lastLines) previous else parse(lines)
        if (frames.isEmpty()) {
            if (count != 0) return null
            previous = emptyList()
            lastLines = lines
            retainedSpanNs = 0L
            periodNs = null
            timeline++
            return 0f
        }
        lastLines = lines
        retainedSpanNs = if (frames.size >= 24) frames.last().timeNs - frames.first().timeNs else 0L
        if (frames !== previous && frames != previous) {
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
        var appended = 0
        if (newest > alreadySeen) {
            if (content.size < frames.size) content = LongArray(frames.size)
            for (frame in frames) {
                val timestamp = frame.timeNs + previousOffset
                if (frame.content && timestamp > alreadySeen) content[appended++] = timestamp
            }
        }
        lastTimeline = timeline
        lastDisplay = newest + 30_000L
        return history.fps(timeline, content, newest + elapsed, appended)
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
        val visible = HashMap<String, Boolean>()
        var fastest = Long.MAX_VALUE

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
                    if (visible.getOrPut(currentLayer) { isContent(currentLayer) }) content = true
                }
                field.startsWith("Vsync Period:") -> {
                    val period = field.substringAfter(':').trim().toDoubleOrNull()
                    if (period != null && period in 1.0..100.0) fastest = minOf(fastest, (period * 1_000_000).toLong())
                }
                line == field && field.startsWith("Actual") && '|' in field -> {
                    val value = field.substringAfterLast('|').trim().toDoubleOrNull()
                    timeNs = value?.takeIf { it.isFinite() && it in 0.0..86_400_000.0 }
                        ?.let { (it * 1_000_000.0).toLong() }
                }
            }
        }
        addFrame()
        periodNs = fastest.takeUnless { it == Long.MAX_VALUE }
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
