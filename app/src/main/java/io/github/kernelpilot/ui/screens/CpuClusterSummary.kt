package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format

@Composable
internal fun CpuClusterSummary(limits: List<Pair<String, Long?>>, style: TextStyle) {
    if (limits.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val textStyle = style.copy(fontFamily = FontFamily.Default, fontFeatureSettings = "tnum")
    val nameStyle = SpanStyle(color = colors.onSurfaceVariant)
    val numberStyle = SpanStyle(color = colors.onSurface, fontWeight = FontWeight.Medium)
    val unitStyle = nameStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize)
    val separator = "\u00A0·\u00A0"
    val numbers = remember(limits) {
        limits.map { (_, khz) ->
            when {
                khz == null || khz <= 0 -> "—"
                khz < 1_000 -> khz.toBigDecimal().movePointLeft(3).stripTrailingZeros().toPlainString()
                else -> (khz / 1_000).toString()
            }
        }
    }
    val digits = remember(numbers) { numbers.map { it.length.coerceAtLeast(4) } }
    val names = remember(limits) { limits.map { it.first } }
    val descriptions = limits.map { (name, khz) ->
        stringResource(R.string.dashboard_cluster_description, name, Format.mhzFromKhz(khz))
    }.joinToString(", ")
    val measurer = rememberTextMeasurer()

    fun entry(index: Int, number: String) = buildAnnotatedString {
        withStyle(nameStyle) { append(names[index].replace(' ', '\u00A0')); append('\u00A0') }
        withStyle(numberStyle) { append(number) }
        if (index == names.lastIndex) withStyle(unitStyle) { append("\u00A0MHz") }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = with(LocalDensity.current) { maxWidth.roundToPx() }
        val rows = remember(names, digits, width, textStyle, nameStyle, numberStyle, unitStyle, measurer) {
            val entries = names.indices.map { index ->
                measurer.measure(entry(index, "0".repeat(digits[index])), style = textStyle, softWrap = false).size.width
            }
            val gap = measurer.measure(separator, style = textStyle, softWrap = false).size.width
            balancedClusterRows(entries, gap, width)
        }
        val summary = remember(names, numbers, rows, nameStyle, numberStyle, unitStyle) {
            buildAnnotatedString {
                rows.forEachIndexed { rowIndex, row ->
                    if (rowIndex > 0) append('\n')
                    row.forEach { index ->
                        if (index != row.first) withStyle(nameStyle) { append(separator) }
                        append(entry(index, numbers[index].padStart(digits[index], '\u2007')))
                    }
                }
            }
        }
        Text(summary, Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = descriptions },
            style = textStyle, textAlign = TextAlign.Center)
    }
}

/** Use the fewest rows that fit, then minimize the variation in how full they are. */
private fun balancedClusterRows(widths: List<Int>, gap: Int, available: Int): List<IntRange> {
    val counts = IntArray(widths.size + 1)
    val costs = LongArray(widths.size + 1)
    val next = IntArray(widths.size)
    for (first in widths.indices.reversed()) {
        counts[first] = Int.MAX_VALUE
        var used = 0
        for (last in first..widths.lastIndex) {
            used += widths[last] + if (last == first) 0 else gap
            if (used > available && last != first) break
            val count = counts[last + 1] + 1
            val unused = (available - used).coerceAtLeast(0).toLong()
            val cost = costs[last + 1] + unused * unused
            if (count < counts[first] || count == counts[first] && cost < costs[first]) {
                counts[first] = count
                costs[first] = cost
                next[first] = last + 1
            }
        }
    }
    return buildList {
        var first = 0
        while (first < widths.size) {
            add(first until next[first])
            first = next[first]
        }
    }
}
