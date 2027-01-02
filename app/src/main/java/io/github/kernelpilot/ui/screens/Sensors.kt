package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.monitor.TemperatureOrder
import io.github.kernelpilot.monitor.ThermalReading
import io.github.kernelpilot.ui.components.CompactCards
import io.github.kernelpilot.ui.components.CompactModeButton
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.FilterMenu
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.ResultTransition
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.RevealSearchPosition
import io.github.kernelpilot.ui.search.SearchAnchoredCard
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.flow.first

private sealed interface SensorFilter {
    data object All : SensorFilter
    data class Category(val category: Thermal.Category) : SensorFilter
    data object Unavailable : SensorFilter

    companion object {
        val Saver = Saver<SensorFilter, String>(
            save = {
                when (it) {
                    All -> "all"
                    Unavailable -> "unavailable"
                    is Category -> "cat:${it.category.name}"
                }
            },
            restore = {
                when {
                    it == "unavailable" -> Unavailable
                    it.startsWith("cat:") -> Thermal.Category.entries
                        .firstOrNull { category -> category.name == it.removePrefix("cat:") }
                        ?.let(::Category) ?: All
                    else -> All
                }
            },
        )
    }
}

private fun ThermalReading.isUnavailable(): Boolean = celsius == null && raw == null

private data class SensorView(val compact: Boolean, val filter: SensorFilter, val order: TemperatureOrder)

@Composable
internal fun ThermalTab(fahrenheit: Boolean, compact: Boolean, onToggleCompact: () -> Unit) {
    val source = graph.monitor.thermal
    val data by source.collectMonitorSample()
    val readings = data?.zones
    if (readings == null) {
        Loading(Modifier.fillMaxSize())
        return
    }
    if (readings.isEmpty()) {
        EmptyState(Icons.Rounded.Thermostat, stringResource(R.string.no_thermal), Modifier.fillMaxSize())
        return
    }
    val target = LocalSearchLanding.current?.anchor?.toIntOrNull()
    val byId = remember(readings) { readings.associateBy { it.zone.index } }
    val initialFilter = remember(target) {
        if (target != null && byId[target]?.isUnavailable() == true) SensorFilter.Unavailable else SensorFilter.All
    }
    var filter by rememberSaveable(stateSaver = SensorFilter.Saver) { mutableStateOf(initialFilter) }
    var order by rememberSaveable { mutableStateOf(TemperatureOrder.DEFAULT) }
    val list = rememberLazyGridState()
    val availableCategories = remember(readings) {
        readings.filterNot(ThermalReading::isUnavailable).mapTo(HashSet()) { it.zone.category }
    }
    val hasUnavailable = remember(readings) { readings.any(ThermalReading::isUnavailable) }
    val filters = remember(availableCategories, hasUnavailable, filter) {
        buildList<SensorFilter> {
            add(SensorFilter.All)
            Thermal.Category.entries
                .filter { it in availableCategories || (filter as? SensorFilter.Category)?.category == it }
                .forEach { add(SensorFilter.Category(it)) }
            if (hasUnavailable || filter == SensorFilter.Unavailable) add(SensorFilter.Unavailable)
        }
    }
    var appliedFilter by remember { mutableStateOf(filter to order) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.xxs),
            horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.Top,
        ) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xxs),
            ) {
                FilterMenu(Icons.Rounded.FilterList, filter.label(), filters, filter, { it.label() }) { filter = it }
                FilterMenu(Icons.AutoMirrored.Rounded.Sort, order.label(), TemperatureOrder.entries, order, { it.label() }) { order = it }
            }
            CompactModeButton(compact, stringResource(if (compact) R.string.sensor_show_list else R.string.sensor_show_grid),
                onClick = onToggleCompact)
        }
        ResultTransition(SensorView(compact, filter, order), Modifier.weight(1f)) { view, _ ->
            val (grid, activeFilter, sort) = view
            val filtered = remember(readings, activeFilter) {
                when (activeFilter) {
                    SensorFilter.All -> readings.filterNot(ThermalReading::isUnavailable)
                    is SensorFilter.Category -> readings.filter {
                        !it.isUnavailable() && it.zone.category == activeFilter.category
                    }
                    SensorFilter.Unavailable -> readings.filter(ThermalReading::isUnavailable)
                }
            }
            val ranked = remember(filtered, sort) { sort.readings(filtered).map { it.zone.index } }
            var shown by remember(activeFilter, sort) { mutableStateOf(ranked) }
            val requestedFilter = activeFilter to sort
            LaunchedEffect(requestedFilter) {
                if (appliedFilter != requestedFilter) {
                    list.requestScrollToItem(0)
                    appliedFilter = requestedFilter
                }
            }
            LaunchedEffect(ranked) {
                // Keep items under the finger while live readings change rank.
                if (shown != ranked) {
                    snapshotFlow { !list.isScrollInProgress }.first { it }
                    shown = ranked
                }
            }
            if (target != null) RevealSearchPosition(shown.indexOf(target)) { list.scrollToItem(it) }
            if (shown.isEmpty()) {
                EmptyState(Icons.Rounded.Thermostat, stringResource(R.string.no_thermal), Modifier.fillMaxSize())
            } else {
                CompactCards(grid, list) {
                    itemsIndexed(shown, key = { _, id -> id }) { index, id ->
                        byId[id]?.let {
                            SearchAnchoredCard(id.toString()) { SensorItem(it, index, shown.size, grid, fahrenheit) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SensorItem(reading: ThermalReading, index: Int, count: Int, compact: Boolean, fahrenheit: Boolean) {
    val value = reading.celsius?.let { Format.temperature(it, fahrenheit) }
        ?: reading.raw?.let {
            when (reading.zone.unit) {
                Thermal.Unit.MILLIVOLTS -> stringResource(R.string.sensor_millivolts, it)
                Thermal.Unit.MILLIAMPS -> stringResource(R.string.sensor_milliamps, it)
                Thermal.Unit.PERCENT -> Format.percent(it.toFloat())
                else -> it.toString()
            }
        } ?: stringResource(R.string.unavailable)
    val colors = MaterialTheme.colorScheme
    val ext = AppTheme.ext
    val type = MaterialTheme.typography
    val celsius = reading.celsius
    val valueColor = when {
        celsius != null && celsius >= 55f -> colors.error
        celsius != null && celsius >= 42f -> ext.warning
        compact -> colors.primary
        else -> colors.onSurfaceVariant
    }
    val card = if (compact) Modifier else Modifier.padding(horizontal = Space.gutter)
        .padding(bottom = if (index < count - 1) Space.segment else 0.dp)
    Surface(
        modifier = card.fillMaxWidth(),
        shape = if (compact) MaterialTheme.shapes.large else ListItemDefaults.segmentedShapes(index, count).shape,
        color = searchCardColor(colors.surfaceContainer),
    ) {
        Row(
            Modifier.heightIn(min = if (compact) 42.dp else 48.dp)
                .padding(horizontal = if (compact) Space.m else Space.gutter, vertical = Space.s),
            horizontalArrangement = Arrangement.spacedBy(if (compact) Space.xs else Space.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(reading.zone.type, Modifier.weight(1f), style = if (compact) type.labelLarge else type.bodyLarge,
                color = if (compact) colors.onSurfaceVariant else colors.onSurface,
                maxLines = if (compact) 1 else Int.MAX_VALUE,
                overflow = if (compact) TextOverflow.MiddleEllipsis else TextOverflow.Clip)
            Text(value, style = (if (compact) type.titleMediumEmphasized else type.titleMedium).copy(fontFeatureSettings = "tnum"),
                color = valueColor,
                maxLines = if (compact) 1 else Int.MAX_VALUE, softWrap = !compact)
        }
    }
}

@Composable
private fun SensorFilter.label(): String = stringResource(when (this) {
    SensorFilter.All -> R.string.all_sensors
    SensorFilter.Unavailable -> R.string.unavailable
    is SensorFilter.Category -> when (category) {
        Thermal.Category.CPU -> R.string.tab_cpu
        Thermal.Category.GPU -> R.string.tab_gpu
        Thermal.Category.MEMORY -> R.string.sensor_memory
        Thermal.Category.BATTERY -> R.string.sensor_battery
        Thermal.Category.SOC -> R.string.sensor_soc
        Thermal.Category.CAMERA -> R.string.sensor_camera
        Thermal.Category.MODEM -> R.string.sensor_modem
        Thermal.Category.POWER -> R.string.sensor_power
        Thermal.Category.OTHER -> R.string.sensor_other
    }
})

@Composable
private fun TemperatureOrder.label(): String = stringResource(when (this) {
    TemperatureOrder.DEFAULT -> R.string.sensor_sort_default
    TemperatureOrder.ASCENDING -> R.string.sensor_sort_ascending
    TemperatureOrder.DESCENDING -> R.string.sensor_sort_descending
})
