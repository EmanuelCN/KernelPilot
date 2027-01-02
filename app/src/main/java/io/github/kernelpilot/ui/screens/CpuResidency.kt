package io.github.kernelpilot.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.CpuCluster
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.theme.Space

private data class ResidencyState(val khz: Long?, val elapsedMs: Long) {
    @Composable
    fun label(): String = if (khz == null) stringResource(R.string.deep_sleep)
        else stringResource(R.string.cpu_residency_frequency, khz / 1000)
}

@Composable
internal fun CpuResidency(
    cluster: CpuCluster?,
    stats: List<Pair<Long, Long>>,
    showDeepSleep: Boolean,
    showRareStates: Boolean,
    bottomPadding: Dp = Space.s,
) {
    val deepSleepMs = if (showDeepSleep) SystemClock.elapsedRealtime() - SystemClock.uptimeMillis() else null
    val rows = remember(stats, deepSleepMs) {
        buildList {
            deepSleepMs?.let { add(ResidencyState(khz = null, elapsedMs = it)) }
            stats.forEach { (khz, ticks) -> add(ResidencyState(khz, ticks * 10L)) }
        }
    }
    if (rows.isEmpty()) {
        EmptyState(Icons.Rounded.SearchOff, stringResource(R.string.no_time_in_state), Modifier.fillMaxSize())
        return
    }
    val total = rows.sumOf { it.elapsedMs }
    val denominator = total.coerceAtLeast(1)
    val visible = if (showRareStates) rows else rows.filter { it.elapsedMs * 1000 / denominator >= 5 }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.s, bottom = bottomPadding),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        item(key = "residency-overview") {
            ResidencyOverview(cluster, total)
        }
        items(visible, key = { it.khz ?: "deep-sleep" }) { state ->
            ResidencyRow(state.label(), state.elapsedMs, (state.elapsedMs.toFloat() / denominator).coerceIn(0f, 1f))
        }
    }
}

@Composable
private fun ResidencyOverview(cluster: CpuCluster?, total: Long) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(
        Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainer,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.s),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(cluster?.name ?: stringResource(R.string.tab_cpu), Modifier.semantics { heading() },
                    style = type.titleMediumEmphasized)
                if (cluster != null && cluster.cpus.isNotEmpty()) {
                    Text(stringResource(R.string.cpu_residency_cores, Parse.toCpuList(cluster.cpus)),
                        style = type.labelMedium, color = colors.onSurfaceVariant)
                }
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                Text(stringResource(R.string.cpu_residency_total), style = type.labelMedium,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.End)
                Text(Format.duration(total), style = type.titleSmallEmphasized, textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
private fun ResidencyRow(label: String, ms: Long, share: Float) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = colors.surfaceContainer) {
        Column(Modifier.padding(horizontal = Space.m, vertical = Space.s), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(label, Modifier.weight(1.4f), style = type.titleSmallEmphasized)
                Text(Format.duration(ms), Modifier.weight(1f), color = colors.onSurfaceVariant,
                    style = type.bodyMedium.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End)
                Text(Format.percent(share * 100, if (share < 0.1f) 1 else 0), Modifier.weight(0.55f),
                    color = colors.primary, style = type.labelLarge.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End)
            }
            Box(Modifier.fillMaxWidth().height(5.dp).background(colors.surfaceContainerHighest, CircleShape)) {
                if (share > 0f) Box(Modifier.fillMaxWidth(share).height(5.dp).background(colors.primary, CircleShape))
            }
        }
    }
}
