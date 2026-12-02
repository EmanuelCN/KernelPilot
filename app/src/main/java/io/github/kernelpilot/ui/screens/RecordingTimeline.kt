package io.github.kernelpilot.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import kotlin.math.abs
import kotlin.math.roundToLong

@Stable
internal class RecordingTimeline(val duration: Long, initialStart: Long = 0, initialSpan: Long = duration) {
    var range by mutableStateOf(clamped(initialStart, initialSpan))
        private set
    var preview by mutableStateOf<LongRange?>(null)
        private set
    val cursor = mutableStateOf<Long?>(null)

    private fun clamped(start: Long, span: Long): LongRange {
        val width = span.coerceIn(minOf(1_000L, duration), duration)
        val from = start.coerceIn(0L, duration - width)
        return from..(from + width)
    }

    fun preset(span: Long) = select(if (span >= duration) 0 else range.first, span)

    fun select(start: Long, span: Long) {
        preview = null
        range = clamped(start, span)
        cursor.value = null
    }

    fun preview(start: Long, span: Long) {
        preview = clamped(start, span)
        cursor.value = null
    }

    fun finishGesture(commit: Boolean) {
        val draft = preview
        if (commit && draft != null) select(draft.first, draft.last - draft.first)
        else preview = null
    }
}

@Composable
internal fun rememberRecordingTimeline(id: Long, duration: Long): RecordingTimeline =
    rememberSaveable(id, duration, saver = listSaver(
        save = { listOf(it.range.first, it.range.last - it.range.first) },
        restore = { RecordingTimeline(duration, it[0], it[1]) },
    )) { RecordingTimeline(duration) }

@Composable
internal fun TimelineCard(timeline: RecordingTimeline, overview: Series?, compact: Boolean) {
    val duration = timeline.duration
    val range = timeline.range
    val span = range.last - range.first
    val choices = remember(duration) { listOf(duration) + listOf(60_000L, 30_000L, 10_000L).filter { it < duration } }
    RecordingSurface {
        val shown = timeline.preview ?: range
        val window = "${recordingElapsed(shown.first)}–${recordingElapsed(shown.last)}"
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("Timeline", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Text(if (compact || span == duration) "${recordingElapsed(duration)} total" else window,
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (choices.size > 1) RecordingChoices(choices, span, { if (it == duration) "Full session" else "${it / 1000} s" },
            modifier = Modifier.fillMaxWidth(), compact = true, onPick = timeline::preset)
        if (!compact || span < duration) {
            TimelineOverview(timeline, overview)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("0:00", style = MaterialTheme.typography.labelSmall)
                Text(recordingElapsed(duration), style = MaterialTheme.typography.labelSmall)
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Selected window", style = MaterialTheme.typography.labelMedium)
                Text(window, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (compact && span < duration) {
            Text("Selected window · $window", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun TimelineOverview(timeline: RecordingTimeline, data: Series?) {
    val duration = timeline.duration
    val span = timeline.range.last - timeline.range.first
    val shown = timeline.preview ?: timeline.range
    val left = shown.first.toFloat() / duration
    val right = shown.last.toFloat() / duration
    val color = MaterialTheme.colorScheme.primary
    val background = MaterialTheme.colorScheme.surfaceContainerHighest
    val motion = MaterialTheme.motionScheme
    val reduced = LocalReducedMotion.current
    val dragging = timeline.preview != null
    // Keep the spring at the dragged position so release does not replay the movement.
    val animation = if (dragging) snap<Float>() else motion.fastSpatialSpec<Float>()
    val animatedLeft = animateFloatAsState(left, animation, label = "Timeline start")
    val animatedRight = animateFloatAsState(right, animation, label = "Timeline end")
    Box(
        Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(6.dp))
            .then(if (span >= duration) Modifier else Modifier
                .semantics {
                    contentDescription = "Timeline window position"
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        (shown.first.toDouble() / (duration - span)).toFloat(), 0f..1f,
                    )
                    setProgress { fraction ->
                        timeline.select((fraction * (duration - span)).roundToLong(), span)
                        true
                    }
                }
                .pointerInput(timeline, span) {
                    detectTapGestures { point ->
                        timeline.select((point.x / size.width * duration).roundToLong() - span / 2, span)
                    }
                }
                .pointerInput(timeline, span) {
                    var start = 0.0
                    detectHorizontalDragGestures(
                        onDragStart = { point ->
                            val time = point.x / size.width * duration
                            val current = timeline.range
                            start = if (time >= current.first && time <= current.last) current.first.toDouble()
                                else time.toDouble() - span / 2.0
                        },
                        onDragEnd = { timeline.finishGesture(true) },
                        onDragCancel = { timeline.finishGesture(false) },
                    ) { change, dx ->
                        change.consume()
                        start = (start + dx / size.width * duration).coerceIn(0.0, (duration - span).toDouble())
                        timeline.preview(start.roundToLong(), span)
                    }
                })
            .drawWithCache {
                val path = sparklinePath(data, 0L..duration, size.width, size.height - 8.dp.toPx(), 4.dp.toPx())
                val stroke = Stroke(1.25.dp.toPx())
                val handle = 3.dp.toPx()
                onDrawBehind {
                    drawRect(background)
                    drawPath(path, color.copy(alpha = .8f), style = stroke)
                    val x = (if (reduced || dragging) left else animatedLeft.value.coerceIn(0f, 1f)) * size.width
                    val end = (if (reduced || dragging) right else animatedRight.value.coerceIn(0f, 1f)) * size.width
                    val width = (end - x).coerceAtLeast(1f)
                    drawRect(color.copy(alpha = .13f), Offset(x, 0f), Size(width, size.height))
                    drawRoundRect(color, Offset(x + 1f, 1f), Size((width - 2f).coerceAtLeast(1f), size.height - 2f),
                        CornerRadius(5.dp.toPx()), style = stroke)
                    if (span < duration) {
                        drawRect(color, Offset(x, 5.dp.toPx()), Size(handle, size.height - 10.dp.toPx()))
                        drawRect(color, Offset((end - handle).coerceAtLeast(x), 5.dp.toPx()), Size(handle, size.height - 10.dp.toPx()))
                    }
                }
            },
    )
}

@Composable
internal fun RecordingSparkline(series: Series?, range: LongRange, modifier: Modifier = Modifier) {
    val color = androidx.compose.material3.LocalContentColor.current
    Box(modifier.drawWithCache {
        val path = sparklinePath(series, range, size.width, size.height - 4.dp.toPx(), 2.dp.toPx())
        val stroke = Stroke(1.5.dp.toPx())
        onDrawBehind { drawPath(path, color.copy(alpha = .8f), style = stroke) }
    })
}

private fun sparklinePath(series: Series?, range: LongRange, width: Float, height: Float, top: Float): Path {
    val path = Path()
    if (series == null || range.last == range.first) return path
    var low = Float.POSITIVE_INFINITY
    var high = Float.NEGATIVE_INFINITY
    series.values.forEach { if (it.isFinite()) { low = minOf(low, it); high = maxOf(high, it) } }
    if (!high.isFinite()) return path
    var connected = false
    for (index in series.times.indices) {
        val value = series.values[index]
        if (!value.isFinite()) {
            connected = false
            continue
        }
        val x = (series.times[index] - range.first).toFloat() / (range.last - range.first) * width
        val y = top + if (high == low) height / 2 else (1f - (value - low) / (high - low)) * height
        if (connected && !series.breaks[index]) path.lineTo(x, y) else path.moveTo(x, y)
        connected = true
    }
    return path
}

/** Horizontal gestures pan an already zoomed plot. Vertical gestures belong to the page. */
internal fun Modifier.recordingPlotGestures(timeline: RecordingTimeline) =
    pointerInput(timeline) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            val initial = timeline.range
            val minimumSpan = minOf(timeline.duration, 1_000L)
            var start = initial.first.toDouble()
            var span = (initial.last - initial.first).toDouble()
            var distance = Offset.Zero
            var moved = false
            var canceled = true
            try {
                do {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.isConsumed }) break
                    val active = event.changes.count { it.pressed && it.previousPressed }
                    val pan = event.calculatePan()
                    distance += pan
                    if (!moved && active < 2 && abs(distance.y) > viewConfiguration.touchSlop &&
                        abs(distance.y) > abs(distance.x)) break
                    if (active >= 2 || moved ||
                        (span < timeline.duration && abs(distance.x) > viewConfiguration.touchSlop &&
                            abs(distance.x) > abs(distance.y))) {
                        moved = true
                        val zoom = event.calculateZoom().takeIf { it.isFinite() && it > 0f } ?: 1f
                        val anchor = (event.calculateCentroid(useCurrent = false).x / size.width)
                            .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: .5f
                        val nextSpan = (span / zoom).coerceIn(minimumSpan.toDouble(), timeline.duration.toDouble())
                        start = (start + (span - nextSpan) * anchor - pan.x / size.width * span)
                            .coerceIn(0.0, timeline.duration - nextSpan)
                        span = nextSpan
                        timeline.preview(start.roundToLong(), span.roundToLong())
                        event.changes.filter { it.pressed && it.position != it.previousPosition }.forEach { it.consume() }
                    }
                    if (event.changes.none { it.pressed }) {
                        canceled = false
                        break
                    }
                } while (true)
            } finally {
                if (moved) timeline.finishGesture(!canceled)
            }
        }
    }
