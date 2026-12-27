package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.ChargeOptions
import io.github.kernelpilot.monitor.ChargeStatus
import io.github.kernelpilot.monitor.ChargingAccess
import io.github.kernelpilot.monitor.ChargingKind
import io.github.kernelpilot.monitor.MonitorAccess
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.monitor.MonitorSetup
import io.github.kernelpilot.monitor.changeCharging
import io.github.kernelpilot.monitor.charging
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.components.submenuInsets
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun ChargingSettingsScreen() {
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val prefs by graph.settingsSnapshot.collectAsStateWithLifecycle()
    val state = remember(prefs) { prefs?.charging() } ?: return
    val options = state.options
    val initialBattery = remember { BatterySelection.view(graph.app).value?.data?.battery }
    val battery by remember { batteryStates(graph.app) }.collectAsStateWithLifecycle(initialBattery)
    val fahrenheit = prefs?.get(Settings.batteryFahrenheit.key) ?: Settings.batteryFahrenheit.default
    val bootEnabled = prefs?.get(Settings.bootEnabled.key) ?: Settings.bootEnabled.default
    val setup by MonitorAccess.setup.status.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    val preferred = state.path.takeIf { state.needsService }
    var support by remember(root, preferred) { mutableStateOf(graph.chargingDiscovery.cached(preferred)) }
    var editor by rememberSaveable { mutableStateOf<Int?>(null) }
    val owner = LocalLifecycleOwner.current
    if (root == RootState.GRANTED) LaunchedEffect(owner, preferred, refresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            support = graph.chargingDiscovery.refresh(preferred)
        }
    }
    // Saving a rule and confirming a write can produce several short-lived PENDING emissions.
    val statusLabel by produceState(state.statusLabel, state.statusLabel) {
        if (state.status == ChargeStatus.PENDING) delay(350)
        value = state.statusLabel
    }
    val device = support
    val node = device?.control
    val connected = battery?.powered == true || state.claim != null
    fun edit(change: (ChargeOptions) -> ChargeOptions) {
        if (device != null) changeCharging { it.edit(device, change) }
    }
    SearchLazyColumn(Modifier.fillMaxSize().submenuInsets(), contentPadding = batteryListPadding()) {
        item("heading", "heading") {
            val info = battery?.let { "${it.level.toInt()}% · ${Format.temperature(it.tempC, fahrenheit)}" } ?: "—"
            SubmenuHeading(stringResource(R.string.charging_settings), info, bottomPadding = Space.xl)
        }
        if (setup == MonitorSetup.LATER) item("setup", "notice") { MonitorSetupNotice() }
        if (battery?.longLife == true) item("long-life", "notice") {
            Notice(Icons.Rounded.Info, stringResource(R.string.charge_long_life), Modifier.padding(bottom = Space.s))
        }
        fun restoreRow(recovery: Boolean) {
            item("restore", "action") {
                Segment(0, 1, stringResource(if (recovery) R.string.charge_manual_retry else R.string.charge_restore),
                    modifier = if (recovery) Modifier.padding(bottom = Space.s) else Modifier.padding(top = Space.s),
                    supporting = stringResource(if (recovery) state.statusLabel else R.string.charge_restore_summary),
                    onClick = { changeCharging { it.disable(if (it.claim == null) ChargeStatus.OFF else ChargeStatus.PENDING) } })
            }
        }
        val recovery = (root != RootState.GRANTED && root != RootState.CHECKING) ||
            (device != null && node == null) || state.status == ChargeStatus.RESTORE || state.status == ChargeStatus.NO_ACCESS
        if (state.needsService && recovery) restoreRow(state.claim != null)
        if (root != RootState.GRANTED) {
            item("root", "action") {
                Segment(0, 1, stringResource(R.string.root_access), supporting = stringResource(root.label()),
                    enabled = root != RootState.CHECKING, onClick = { graph.scope.launch { graph.priv.request() } })
            }
            return@SearchLazyColumn
        }
        if (node == null) {
            item("access", "action") {
                val label = when (device?.access) {
                    null -> R.string.charge_check
                    ChargingAccess.NO_BOOT_ID -> R.string.charge_boot_missing
                    ChargingAccess.READ_ONLY -> R.string.charge_read_only
                    ChargingAccess.NO_ROOT -> R.string.root_required_message
                    else -> R.string.charge_missing
                }
                Segment(0, 1, stringResource(label), enabled = device != null, onClick = { refresh++ })
            }
            return@SearchLazyColumn
        }
        item("status", "status") {
            val detail = when {
                node.manual -> null
                node.levels -> stringResource(R.string.charge_hardware_summary)
                node.kind == ChargingKind.INPUT -> stringResource(R.string.charge_input_summary)
                else -> stringResource(R.string.charge_pause_summary)
            }
            Segment(0, 1, stringResource(statusLabel), supporting = detail,
                onClick = if (state.status == ChargeStatus.NO_ACCESS || state.status == ChargeStatus.PENDING) ({
                    refresh++
                    MonitorService.startIfEnabled(graph.app, check = true, retryCharging = true)
                }) else null)
        }
        section(R.string.charge_smart)
        item("limit", "switch") {
            SwitchSegment(0, 3, stringResource(R.string.charge_limit), options.limit,
                { edit { o -> o.copy(limit = it, fullOnce = false) } })
        }
        item("levels", "editor") {
            Segment(1, 3, stringResource(R.string.charge_levels),
                supporting = stringResource(R.string.charge_levels_summary, options.stop, options.resume),
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                onClick = { editor = R.string.charge_levels })
        }
        item(R.string.charge_once, "switch") {
            SwitchSegment(2, 3, stringResource(R.string.charge_once), options.fullOnce,
                { edit { o -> o.copy(fullOnce = it, manual = false) } },
                enabled = options.limit && (connected || options.fullOnce),
                supporting = stringResource(when {
                    !options.limit -> R.string.charge_enable_limit
                    !connected -> R.string.charge_connect
                    options.screen -> R.string.charge_once_override
                    else -> R.string.charge_once_summary
                }))
        }
        if (node.manual) {
            section(if (node.bypass) R.string.charge_bypass else R.string.charge_pause)
            item("manual", "switch") {
                SwitchSegment(0, 2, stringResource(R.string.charge_manual), options.manual,
                    { edit { o -> o.copy(manual = it, fullOnce = false) } },
                    enabled = connected || options.manual,
                    supporting = stringResource(when {
                        !connected && node.bypass -> R.string.charge_bypass_connect
                        node.bypass -> R.string.charge_bypass_summary
                        else -> R.string.charge_slate_summary
                    }))
            }
            item("screen", "switch") {
                SwitchSegment(1, 2, stringResource(R.string.charge_screen), options.screen,
                    { edit { o -> o.copy(screen = it) } },
                    supporting = stringResource(if (options.fullOnce) R.string.charge_screen_override else R.string.charge_screen_summary))
            }
        }
        if (!node.levels) {
            section(R.string.charge_protection)
            item("thermal", "switch") {
                SwitchSegment(0, 2, stringResource(R.string.charge_thermal), options.thermal,
                    { edit { o -> o.copy(thermal = it) } },
                    supporting = stringResource(R.string.charge_thermal_summary,
                        Format.temperature(options.cutoff - 2f, fahrenheit)))
            }
            item(R.string.charge_temperature, "editor") {
                Segment(1, 2, stringResource(R.string.charge_temperature),
                    supporting = Format.temperature(options.cutoff.toFloat(), fahrenheit),
                    trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                    onClick = { editor = R.string.charge_temperature })
            }
        }
        item("boot", "switch") {
            SwitchSegment(0, 1, stringResource(R.string.apply_on_boot), options.onBoot && bootEnabled,
                { edit { o -> o.copy(onBoot = it) } }, modifier = Modifier.padding(top = Space.xl),
                enabled = bootEnabled && (options.limit || options.thermal || options.screen),
                supporting = stringResource(if (bootEnabled) R.string.charge_on_boot_summary else R.string.charge_on_boot_disabled))
        }
        if (state.needsService && !recovery) restoreRow(false)
        item("background", "note") {
            Text(stringResource(R.string.charge_service_summary), Modifier.padding(horizontal = Space.gutter, vertical = Space.m),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (node != null && root == RootState.GRANTED) editor?.let { title ->
        ChargeEditor(title, options, fahrenheit, { editor = null }, ::edit)
    }
}

@Composable
private fun ChargeEditor(title: Int, options: ChargeOptions, fahrenheit: Boolean, dismiss: () -> Unit,
    edit: ((ChargeOptions) -> ChargeOptions) -> Unit) {
    var stop by rememberSaveable { mutableIntStateOf(options.stop) }
    var resume by rememberSaveable { mutableIntStateOf(options.resume) }
    var cutoff by rememberSaveable { mutableIntStateOf(options.cutoff) }
    AppSheet(dismiss) { close ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl).padding(bottom = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLargeEmphasized)
            if (title == R.string.charge_levels) {
                SliderRow(stringResource(R.string.charge_stop), stop.toFloat(), 50f..100f,
                    { "${it.roundToInt()}%" }, horizontalPadding = 0.dp) {
                    stop = it.roundToInt()
                    resume = minOf(resume, stop - 1)
                }
                SliderRow(stringResource(R.string.charge_resume), resume.toFloat(), 5f..(stop - 1f),
                    { "${it.roundToInt()}%" }, horizontalPadding = 0.dp) { resume = it.roundToInt() }
            } else {
                SliderRow(stringResource(R.string.charge_temperature), cutoff.toFloat(), 30f..45f,
                    { Format.temperature(it.roundToInt().toFloat(), fahrenheit) },
                    horizontalPadding = 0.dp) { cutoff = it.roundToInt() }
            }
            Button(onClick = { close {
                edit { if (title == R.string.charge_levels) it.copy(stop = stop, resume = resume) else it.copy(cutoff = cutoff) }
            } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.apply)) }
        }
    }
}
