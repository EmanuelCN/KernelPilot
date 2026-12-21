package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import io.github.kernelpilot.ui.components.submenuInsets
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Button
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import android.os.Build
import io.github.kernelpilot.ui.theme.Space
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.rounded.Info
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.ui.nav.LocalNavigate
import androidx.compose.foundation.lazy.LazyListScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.monitor.BatteryAccounting
import io.github.kernelpilot.monitor.BatterySessionIpc
import io.github.kernelpilot.monitor.ChargeCounterStats
import io.github.kernelpilot.monitor.BatteryUsage
import io.github.kernelpilot.monitor.BatteryStatsAccess
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.ContentCopy
import io.github.kernelpilot.monitor.BatteryStatsParser
import io.github.kernelpilot.monitor.MonitorAccess
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.monitor.MonitorSetup
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.search.SearchLazyColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun BatteryMonitorScreen(modifier: Modifier = Modifier) {
    BatteryOverview(LocalNavigate.current, modifier)
}

@Composable
fun BatterySettingsDestination() {
    BatteryOptionsTab(visible = true)
}

@Composable
fun BatteryDetailsDestination() {
    val ctx = LocalContext.current
    val view = rememberBatteryView()
    val sessions = remember(ctx) { BatterySessionIpc.observe(ctx) }
    val snapshot by sessions.collectAsStateWithLifecycle(null)
    val session = snapshot?.session
    val service by graph.settings.flow(Settings.batteryService).collectAsStateWithLifecycle(null)
    val refreshRate = remember(ctx) { displayRefreshRate(ctx) }
    val boot = remember(ctx) {
        android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
    }
    val start = session?.startWall?.takeIf { it > 0 }
    val end = session?.takeIf { it.bootCount == boot && boot >= 0 && it.lastElapsed > 0 }?.let {
        System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() + it.lastElapsed
    }
    val period = when {
        start == null -> null
        end != null && end > start -> timeRange(ctx, start, end)
        else -> stringResource(R.string.range_since, batteryDateTime(ctx, start))
    }
    val raw = (view?.data?.live as? BatteryUsage.Load.Ok)?.result

    SearchLazyColumn(Modifier.fillMaxSize().submenuInsets(), contentPadding = batteryListPadding()) {
        item("heading") { SubmenuHeading(stringResource(R.string.detailed_stats), period, bottomPadding = Space.xl) }
        section(R.string.monitor_session, topPadding = 0.dp)
        refreshRate?.let { hz -> item("refresh") { Notice(Icons.Rounded.Info, stringResource(R.string.display_refresh_rate, hz)) } }
        if (service == false) item("service-off") { Notice(Icons.Rounded.Info, stringResource(R.string.battery_service_off)) }
        if (session != null && start == null && service == true) item("no-session") {
            Text(stringResource(R.string.battery_monitor_session_empty),
                Modifier.padding(horizontal = Space.gutter, vertical = Space.s), style = MaterialTheme.typography.bodyMedium)
        }
        monitorSessionRows(session?.takeIf { start != null })
        if (service == true) {
            section(R.string.battery_charge_counter, topPadding = Space.m)
            item("counter") { ChargeCounterRows(snapshot?.counter) }
        }
        val load = view?.data?.live
        when (load) {
            is BatteryUsage.Load.Failed -> item("raw-failed") {
                Notice(Icons.Rounded.Info, stringResource(R.string.app_usage_failed, load.reason))
            }
            BatteryUsage.Load.NoAccess -> item("raw-no-access") {
                Notice(Icons.Rounded.Info, stringResource(R.string.battery_raw_stats_needs_access))
            }
            else -> rawStats(raw)
        }
    }
}

private fun LazyListScope.monitorSessionRows(session: BatterySession?) {
    fun pct(ms: Long, total: Long?) = if (total == null || total <= 0) "—" else "%.2f%%".format(ms * 100.0 / total)
    fun rate(value: Float?) = value?.let { "%.2f%% %s".format(it, graph.app.getString(R.string.per_hour)) } ?: "—"
    section(R.string.screen_on, topPadding = Space.m)
    val onRows = listOf(
        R.string.duration to Format.duration(session?.screenOnDrainMs),
        R.string.battery_drained to Format.percent(session?.screenOnDrain, 1),
        R.string.active_drain to rate(session?.let { BatteryAccounting.sessionRate(it.screenOnDrain, it.screenOnDrainMs) }),
    )
    itemsIndexed(onRows, key = { i, _ -> "on_$i" }) { i, (label, value) ->
        BatteryStatRow(i, onRows.size, stringResource(label), value)
    }
    section(R.string.screen_off, topPadding = Space.m)
    val off = session?.screenOffDrainMs
    val deepSleep = session?.dischargeDeepSleepMs
    val awake = if (off != null && deepSleep != null) off - deepSleep else null
    val offRows = listOf(
        R.string.duration to Format.duration(off),
        R.string.battery_drained to Format.percent(session?.screenOffDrain, 1),
        R.string.deep_sleep to (deepSleep?.let { Format.duration(it) + " (" + pct(it, off) + ")" } ?: "—"),
        R.string.awake to (awake?.let { Format.duration(it) + " (" + pct(it, off) + ")" } ?: "—"),
        R.string.idle_drain to rate(session?.let { BatteryAccounting.sessionRate(it.screenOffDrain, it.screenOffDrainMs) }),
    )
    itemsIndexed(offRows, key = { i, _ -> "off_$i" }) { i, (label, value) ->
        BatteryStatRow(i, offRows.size, stringResource(label), value)
    }
}

@Composable
private fun ChargeCounterRows(stats: ChargeCounterStats?) {
    if (stats == null) {
        Text(stringResource(R.string.counter_waiting), Modifier.padding(horizontal = Space.gutter),
            style = MaterialTheme.typography.bodyMedium)
        return
    }
    val path = stats.path
    val source = when {
        path == null -> R.string.counter_android
        stats.source.startsWith("root/") -> R.string.counter_kernel_root
        else -> R.string.counter_kernel_direct
    }
    val mode = when {
        stats.powered -> R.string.counter_paused
        stats.continuous -> R.string.counter_continuous
        else -> R.string.counter_level_based
    }
    val step = stats.smallestUah?.let { stringResource(R.string.counter_uah, it) }
    val percent = stats.smallestPercent?.let { value ->
        remember(value) {
            java.text.NumberFormat.getPercentInstance().apply {
                maximumFractionDigits = if (value < 0.001) 6 else 3
            }.format(value / 100)
        }
    }
    val detail = when {
        stats.chargeUah == null -> stringResource(R.string.counter_unavailable)
        stats.drops == 0 && stats.powered -> stringResource(R.string.counter_unplug)
        stats.drops == 0 -> stringResource(R.string.counter_collecting)
        stats.betweenLevels == 0 -> stringResource(R.string.counter_level_only, stats.drops)
        stats.drops == 1 -> stringResource(R.string.counter_only_drop)
        else -> stringResource(R.string.counter_between_levels, stats.betweenLevels, stats.drops)
    }
    Column {
        Segment(0, 4, stringResource(source), overline = stringResource(R.string.counter_source),
            supporting = path?.path, supportingMono = true)
        BatteryStatRow(1, 4, stringResource(R.string.counter_reading),
            stats.chargeUah?.let { stringResource(R.string.counter_uah, it) } ?: stringResource(R.string.unavailable))
        BatteryStatRow(2, 4, stringResource(R.string.counter_tracking), stringResource(mode))
        BatteryStatRow(3, 4, stringResource(R.string.counter_smallest_drop), when {
            step == null -> "—"
            percent == null -> step
            else -> stringResource(R.string.counter_step_percent, step, percent)
        }, stacked = true)
        Text(if (step == null) detail else stringResource(R.string.counter_resolution_note, detail),
            Modifier.padding(horizontal = Space.gutter + Space.xs, vertical = Space.s),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun LazyListScope.rawStats(raw: BatteryStatsParser.Result?) {
    if (raw == null) return
    section(R.string.raw_stats, topPadding = Space.m)
    item("raw") { RawStatsRows(raw) }
}

@Composable
private fun RawStatsRows(raw: BatteryStatsParser.Result) {
    // Android's own figures since its last statistics reset: fuel-gauge discharge counters are
    // measurements; times come from the framework's clocks.
    val rawRows = with(raw) { listOfNotNull(
        statsStart?.let { stringResource(R.string.android_stats_since) to java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(it) },
        timeOnBattery?.let { stringResource(R.string.time_on_battery) to it },
        screenOnMs?.let { stringResource(R.string.screen_on) to Format.duration(it) },
        dischargeMah?.let { stringResource(R.string.android_discharge) to String.format(Locale.US, "%.0f mAh", it) },
        screenOnDischargeMah?.let { stringResource(R.string.android_screen_on_discharge) to String.format(Locale.US, "%.0f mAh", it) },
        screenOffDischargeMah?.let { stringResource(R.string.android_screen_off_discharge) to String.format(Locale.US, "%.0f mAh", it) },
        screenOnMah?.let { stringResource(R.string.android_screen_on_estimate) to String.format(Locale.US, "%.0f mAh", it) },
        screenOffMah?.let { stringResource(R.string.android_screen_off_estimate) to String.format(Locale.US, "%.0f mAh", it) },
        brightness.takeIf { it.isNotEmpty() }?.let { b -> stringResource(R.string.screen_brightness) to
            b.entries.joinToString(" · ") { (k, v) -> "$k ${Format.duration(v / 1000 * 1000)}" } },
        learnedCapacity?.let { stringResource(R.string.learned_capacity) to it },
    ) }
    Column {
        rawRows.forEachIndexed { index, (label, value) ->
            BatteryStatRow(index, rawRows.size, label, value, stacked =
                label == stringResource(R.string.time_on_battery) || label == stringResource(R.string.screen_brightness) ||
                    label == stringResource(R.string.android_stats_since))
        }
    }
}

@Composable
private fun BatteryStatRow(index: Int, count: Int, label: String, value: String, stacked: Boolean = false) {
    val style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum")
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Segment(index, count, label,
        supportingContent = if (stacked) ({ Text(value, style = style, color = color) }) else null,
        trailing = if (!stacked) ({
            Text(value, Modifier.widthIn(max = 144.dp), style = style, color = color, textAlign = TextAlign.End)
        }) else null)
}

@Composable
private fun BatteryOptionsTab(visible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    @Composable fun <T> v(p: Pref<T>) = graph.settings.flow(p).collectAsStateWithLifecycle(p.default).value
    fun <T> set(p: Pref<T>, x: T, restart: Boolean = false) = scope.launch { graph.settings.set(p, x); if (restart) MonitorService.startIfEnabled(ctx) }
    var levelSheet by remember { mutableStateOf(false) }
    var adbSheet by rememberSaveable { mutableStateOf(false) }
    var idleSheet by remember { mutableStateOf(false) }
    var confirmBatteryReset by rememberSaveable { mutableStateOf(false) }
    var showBatteryPowerHelp by rememberSaveable { mutableStateOf(false) }
    var batteryPowerSettingsUnavailable by rememberSaveable { mutableStateOf(false) }
    val xiaomi = remember { isXiaomiDevice(Build.MANUFACTURER, Build.BRAND) }
    val chinaFirmware = remember { isHyperOsChinaBuild(Build.VERSION.INCREMENTAL, Build.DISPLAY) }
    val batteryMonitoring = v(Settings.batteryService)
    val temperatureMonitoring = v(Settings.tempNotification)
    val showPowerSettings = batteryMonitoring || temperatureMonitoring
    val monitorSetup by MonitorAccess.setup.status.collectAsStateWithLifecycle()
    LaunchedEffect(visible, batteryMonitoring, xiaomi, chinaFirmware, monitorSetup) {
        if (monitorSetup != MonitorSetup.CLEAR) {
            showBatteryPowerHelp = false
            return@LaunchedEffect
        }
        if (visible && batteryMonitoring && xiaomi && chinaFirmware && !graph.settings.get(Settings.batteryPowerPromptShown)) {
            graph.settings.set(Settings.batteryPowerPromptShown, true)
            showBatteryPowerHelp = true
        }
    }
    val level = v(Settings.resetLevel); val idle = v(Settings.idleDrainThreshold); val bf = v(Settings.batteryFahrenheit)
    SearchLazyColumn(Modifier.fillMaxSize().submenuInsets(), contentPadding = batteryListPadding()) {
        item("heading") { SubmenuHeading(stringResource(R.string.settings), bottomPadding = Space.xl) }
        if (showPowerSettings && monitorSetup == MonitorSetup.LATER) item("monitor-setup") { MonitorSetupNotice() }
        item(R.string.battery_service, contentType = "setting") { SwitchSegment(0, if (showPowerSettings) 2 else 1, stringResource(R.string.battery_service),
            batteryMonitoring, { set(Settings.batteryService, it, restart = true) },
            supporting = stringResource(R.string.battery_service_summary)) }
        if (showPowerSettings) {
            item(R.string.battery_background_settings, contentType = "setting") {
                Segment(1, 2, stringResource(R.string.battery_background_settings),
                    supporting = stringResource(R.string.battery_background_settings_summary),
                    onClick = {
                        batteryPowerSettingsUnavailable = false
                        showBatteryPowerHelp = true
                    })
            }
        }
        item(R.string.battery_since_full_charge, contentType = "setting") {
            SwitchSegment(0, 1, stringResource(R.string.battery_since_full_charge), v(Settings.batterySinceFullCharge),
                { enabled ->
                    scope.launch {
                        graph.settings.set(Settings.batterySinceFullCharge, enabled)
                        if (graph.settings.get(Settings.batteryPeriod) == Range.SESSION.name &&
                            BatterySelection.visit.value.session == null) BatterySelection.selectPeriod(null)
                    }
                }, modifier = Modifier.padding(top = Space.s),
                supporting = stringResource(R.string.battery_since_full_charge_summary))
        }
        advancedStatsSection(ctx, onSetup = { adbSheet = true })
        section(R.string.reset_stats)
        item(R.string.battery_reset_action, contentType = "setting") {
            Segment(0, 5, stringResource(R.string.battery_reset_action),
                supporting = stringResource(if (batteryMonitoring) R.string.battery_reset_summary else R.string.battery_reset_unavailable),
                enabled = batteryMonitoring,
                onClick = { confirmBatteryReset = true })
        }
        item(R.string.reset_at_level, contentType = "setting") { SwitchSegment(1, 5, stringResource(R.string.reset_at_level), v(Settings.resetAtLevelEnabled), { set(Settings.resetAtLevelEnabled, it) }) }
        item(R.string.reset_level, contentType = "setting") { Segment(2, 5, stringResource(R.string.reset_level), supporting = "$level%", onClick = { levelSheet = true }) }
        item(R.string.reset_on_plug, contentType = "setting") { SwitchSegment(3, 5, stringResource(R.string.reset_on_plug), v(Settings.resetOnPlug), { set(Settings.resetOnPlug, it) }) }
        item(R.string.reset_on_reboot, contentType = "setting") { SwitchSegment(4, 5, stringResource(R.string.reset_on_reboot), v(Settings.resetOnReboot), { set(Settings.resetOnReboot, it) }) }
        section(R.string.alerts)
        item(R.string.idle_drain_alert, contentType = "setting") { SwitchSegment(0, 2, stringResource(R.string.idle_drain_alert), v(Settings.idleDrainAlert), { set(Settings.idleDrainAlert, it) }) }
        item(R.string.idle_drain_threshold, contentType = "setting") { Segment(1, 2, stringResource(R.string.idle_drain_threshold), supporting = String.format(Locale.US, "%.1f%%", idle), onClick = { idleSheet = true }) }
        section(R.string.notification)
        item(R.string.battery_temp_unit, contentType = "setting") { Segment(0, 3, stringResource(R.string.battery_temp_unit), supporting = stringResource(if (bf) R.string.fahrenheit else R.string.celsius),
            onClick = { set(Settings.batteryFahrenheit, !bf) }) }
        item(R.string.battery_icon, contentType = "setting") { SwitchSegment(1, 3, stringResource(R.string.battery_icon), v(Settings.batteryIcon), { set(Settings.batteryIcon, it, restart = true) }) }
        item(R.string.charging_watts, contentType = "setting") { SwitchSegment(2, 3, stringResource(R.string.charging_watts), v(Settings.chargingWatts), { set(Settings.chargingWatts, it) },
            supporting = stringResource(R.string.charging_watts_summary)) }
    }
    if (visible && showPowerSettings && showBatteryPowerHelp &&
        (monitorSetup == MonitorSetup.CLEAR || monitorSetup == MonitorSetup.LATER)) {
        val configuration = LocalConfiguration.current
        var lastExit by remember(ctx, configuration) { mutableStateOf<String?>(null) }
        if (Build.VERSION.SDK_INT >= 30) {
            val noExit = stringResource(R.string.battery_no_monitor_exit)
            LaunchedEffect(ctx, configuration) {
                lastExit = withContext(Dispatchers.IO) { lastMonitorExit(ctx) } ?: noExit
            }
        }
        AppDialog(
            onDismissRequest = { showBatteryPowerHelp = false },
            title = { Text(stringResource(R.string.battery_background_settings)) },
            text = {
                val message = if (batteryPowerSettingsUnavailable) R.string.battery_background_settings_unavailable
                    else if (xiaomi) R.string.battery_background_settings_help else R.string.battery_background_settings_help_android
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    Text(stringResource(message))
                    lastExit?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall) } }
                }
            },
            confirmButton = {
                if (!batteryPowerSettingsUnavailable) {
                    Button(onClick = {
                        if (openBatteryPowerSettings(ctx, xiaomi)) showBatteryPowerHelp = false
                        else batteryPowerSettingsUnavailable = true
                    }) { Text(stringResource(R.string.battery_background_settings_open)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatteryPowerHelp = false }) {
                    Text(stringResource(if (batteryPowerSettingsUnavailable) R.string.cancel else R.string.later))
                }
            },
        )
    }
    if (confirmBatteryReset) {
        AppDialog(
            onDismissRequest = { confirmBatteryReset = false },
            title = { Text(stringResource(R.string.battery_reset_action)) },
            text = { Text(stringResource(R.string.battery_reset_summary)) },
            confirmButton = {
                Button(onClick = {
                    confirmBatteryReset = false
                    MonitorService.requestBatteryStatsReset(ctx)
                }, enabled = batteryMonitoring) { Text(stringResource(R.string.reset)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmBatteryReset = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (adbSheet) AdbSetupSheet(onDismiss = { adbSheet = false })
    if (levelSheet) ResetLevelSheet(level, onApply = { set(Settings.resetLevel, it); levelSheet = false },
        onDismiss = { levelSheet = false })
    if (idleSheet) ChoiceSheet(stringResource(R.string.idle_drain_threshold), listOf(1f, 2f, 3f, 5f, 8f, 10f), idle, { String.format(Locale.US, "%.0f%%", it) },
        { set(Settings.idleDrainThreshold, it); idleSheet = false }, { idleSheet = false })
}

@Composable
private fun ResetLevelSheet(current: Int, onApply: (Int) -> Unit, onDismiss: () -> Unit) {
    val input = rememberSaveable(current, saver = TextFieldState.Saver) { TextFieldState(current.toString()) }
    val level = input.text.toString().toIntOrNull()?.takeIf { it in 0..100 }
    AppSheet(onDismiss) { close ->
        Column(Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(bottom = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text(stringResource(R.string.reset_level), style = MaterialTheme.typography.titleLargeEmphasized)
            OutlinedTextField(input, modifier = Modifier.fillMaxWidth(), lineLimits = TextFieldLineLimits.SingleLine,
                inputTransformation = InputTransformation {
                    if (length > 3 || !asCharSequence().all(Char::isDigit)) revertAllChanges()
                },
                label = { Text(stringResource(R.string.battery_percentage)) }, suffix = { Text("%") },
                isError = input.text.isNotEmpty() && level == null,
                supportingText = { Text(stringResource(R.string.battery_reset_range)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = MaterialTheme.shapes.medium)
            Button(onClick = { level?.let { picked -> close { onApply(picked) } } },
                enabled = level != null, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.apply))
            }
        }
    }
}

private fun displayRefreshRate(ctx: android.content.Context): Int? = runCatching {
    ctx.getSystemService(android.hardware.display.DisplayManager::class.java)
        ?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate?.let { Math.round(it) }
}.getOrNull()

/**
 * Privileged statistics access, chosen by capability: an existing root grant is used automatically;
 * the ADB grant is offered only to unrooted users, and only while it is missing.
 */
private fun androidx.compose.foundation.lazy.LazyListScope.advancedStatsSection(ctx: android.content.Context, onSetup: () -> Unit) {
    section(R.string.advanced_battery_stats)
    item("advanced-access") {
        val root by graph.priv.state.collectAsStateWithLifecycle()
        val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
        // Re-check after returning from a terminal or the usage-access screen.
        val resumed by lifecycle.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
        val adb = remember(resumed, root) { BatteryStatsAccess.adbGranted(ctx) }
        val dump = remember(resumed, root) { BatteryStatsAccess.dumpGranted(ctx) }
        val usage = remember(resumed, root) { BatteryStatsAccess.usageStatsGranted(ctx) }
        val checking = root == io.github.kernelpilot.core.shell.RootState.UNKNOWN || root == io.github.kernelpilot.core.shell.RootState.CHECKING
        val (status, summary) = when {
            root == io.github.kernelpilot.core.shell.RootState.GRANTED -> R.string.access_root to R.string.access_root_summary
            checking -> R.string.access_checking to R.string.access_checking_summary
            adb -> R.string.access_adb to R.string.access_adb_summary
            dump && !usage -> R.string.access_partial to R.string.access_partial_summary
            else -> R.string.access_basic to R.string.access_basic_summary
        }
        val offerSetup = root != io.github.kernelpilot.core.shell.RootState.GRANTED && !checking && !adb
        // The same outcome the Battery monitor shows: a failed read is reported, not hidden.
        val last by graph.batteryUsage.last.collectAsStateWithLifecycle()
        val failure = (last as? BatteryUsage.Load.Failed)?.reason
        val supporting = stringResource(summary) + (failure?.let { "\n" + stringResource(R.string.access_last_read_failed, it) } ?: "")
        Segment(0, 1, stringResource(status), supporting = supporting,
            onClick = if (offerSetup) onSetup else null,
            trailing = if (offerSetup) { { Text(stringResource(R.string.set_up), color = MaterialTheme.colorScheme.primary) } } else null)
    }
}

@Composable
private fun AdbSetupSheet(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val commands = remember { BatteryStatsAccess.adbCommands(ctx.packageName) }
    var result by remember { mutableStateOf<Int?>(null) }
    AppSheet(onDismiss) { close ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl).padding(bottom = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text(stringResource(R.string.adb_setup_title), style = MaterialTheme.typography.titleLargeEmphasized)
            Text(stringResource(R.string.adb_setup_unlocks), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.adb_setup_steps), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            commands.forEach { command -> AdbCommand(command) }
            androidx.compose.material3.OutlinedButton(onClick = { copy(ctx, commands.joinToString("\n")) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.copy_all_commands))
            }
            Text(stringResource(R.string.adb_setup_usage_alt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = {
                runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text(stringResource(R.string.open_usage_access)) }
            result?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.tertiary) }
            Button(onClick = {
                graph.batteryUsage.invalidate()
                result = when {
                    BatteryStatsAccess.adbGranted(ctx) -> R.string.adb_check_ok
                    BatteryStatsAccess.dumpGranted(ctx) -> R.string.adb_check_usage_missing
                    else -> R.string.adb_check_missing
                }
                if (BatteryStatsAccess.adbGranted(ctx)) close {}
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.check_again)) }
        }
    }
}

@Composable
internal fun MonitorSetupNotice() {
    Notice(Icons.Rounded.Info, stringResource(R.string.monitor_setup_blocked)) {
        TextButton(onClick = MonitorAccess.setup::show) { Text(stringResource(R.string.set_up)) }
    }
}

private enum class MonitorChoice { OPTIONS, ADB, BATTERY }

@Composable
internal fun MonitorSetupPrompt(temperatureOnly: Boolean) {
    val setup = MonitorAccess.setup
    val state by setup.status.collectAsStateWithLifecycle()
    if (state == MonitorSetup.CLEAR || state == MonitorSetup.LATER) return
    if (temperatureOnly && !graph.settings.flow(Settings.tempNotification)
            .collectAsStateWithLifecycle(false).value) return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var choice by rememberSaveable { mutableStateOf(MonitorChoice.OPTIONS) }
    var saving by remember { mutableStateOf(false) }
    val checking = state == MonitorSetup.CHECKING
    fun applyChoice() {
        if (saving || checking) return
        if (state == MonitorSetup.SETTINGS_OPEN) {
            MonitorService.startIfEnabled(ctx, check = true)
            return
        }
        val battery = choice == MonitorChoice.BATTERY
        setup.show()
        saving = true
        scope.launch {
            try {
                graph.settings.set(Settings.monitorBatteryExemption, battery)
            } catch (_: java.io.IOException) {
                setup.saveFailed()
                return@launch
            } finally {
                saving = false
            }
            if (battery && !MonitorAccess.exempt(ctx)) {
                // Resume starts the check. Multi-window users can also check explicitly
                // while Android Settings is still open alongside Kernel Pilot.
                setup.settingsOpened(openBatteryPowerSettings(ctx, xiaomi = false, optimizationListFirst = true))
            } else {
                MonitorService.startIfEnabled(ctx, check = true)
            }
        }
    }
    AppSheet(onDismiss = setup::dismiss) { close ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl)
            .padding(bottom = Space.xl), verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text(stringResource(R.string.monitor_setup_title), style = MaterialTheme.typography.titleLargeEmphasized)
            when (choice) {
                MonitorChoice.OPTIONS -> {
                    Text(stringResource(R.string.monitor_setup_blocked))
                    Text(stringResource(R.string.monitor_setup_adb_summary), style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { choice = MonitorChoice.ADB }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.monitor_setup_adb))
                    }
                    Text(stringResource(R.string.monitor_setup_battery_summary), style = MaterialTheme.typography.bodyMedium)
                    androidx.compose.material3.OutlinedButton(onClick = { choice = MonitorChoice.BATTERY },
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.monitor_setup_battery)) }
                }
                MonitorChoice.ADB -> {
                    Text(stringResource(R.string.monitor_setup_adb_steps), style = MaterialTheme.typography.bodyMedium)
                    AdbCommand(remember(ctx) { MonitorAccess.adbCommand(ctx.packageName, android.os.Process.myUid()) })
                }
                MonitorChoice.BATTERY -> {
                    Text(stringResource(R.string.monitor_setup_battery_steps), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (choice != MonitorChoice.OPTIONS) {
                val battery = choice == MonitorChoice.BATTERY
                if (state == MonitorSetup.FAILED || state == MonitorSetup.SETTINGS_UNAVAILABLE) {
                    Text(stringResource(if (state == MonitorSetup.SETTINGS_UNAVAILABLE) R.string.battery_background_settings_unavailable
                        else R.string.monitor_setup_failed), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                }
                val label = when {
                    checking -> R.string.access_checking
                    state == MonitorSetup.SETTINGS_OPEN -> R.string.check_again
                    battery && !MonitorAccess.exempt(ctx) -> R.string.battery_background_settings_open
                    else -> R.string.check_again
                }
                Button(onClick = ::applyChoice, enabled = !saving && !checking, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(label))
                }
                TextButton(onClick = {
                    setup.show()
                    choice = MonitorChoice.OPTIONS
                }, enabled = !saving && !checking) {
                    Text(stringResource(R.string.back))
                }
            } else {
                TextButton(onClick = { close {} }) { Text(stringResource(R.string.later)) }
            }
        }
    }
}

@Composable
private fun AdbCommand(command: String) {
    val ctx = LocalContext.current
    androidx.compose.material3.Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
        Row(Modifier.fillMaxWidth().padding(start = Space.m), verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f)) {
                Text(command, Modifier.padding(vertical = Space.m), style = io.github.kernelpilot.ui.theme.AppTheme.ext.monoSmall)
            }
            io.github.kernelpilot.ui.components.IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.copy), { copy(ctx, command) })
        }
    }
}

private fun copy(ctx: android.content.Context, text: String) {
    ctx.getSystemService(android.content.ClipboardManager::class.java)
        ?.setPrimaryClip(android.content.ClipData.newPlainText("adb", text))
}
