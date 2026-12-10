package io.github.kernelpilot.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Brightness5
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.BootConfig
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.RestoreEntry
import io.github.kernelpilot.data.RestoreResult
import io.github.kernelpilot.data.RestoreStatus
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.ThemeMode
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.supportsWallpaperColors
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.startPages
import io.github.kernelpilot.ui.nav.floatingShortcut
import io.github.kernelpilot.ui.nav.floatingShortcuts
import io.github.kernelpilot.ui.nav.requestHomeShortcut
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchCardColor
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalSystemRemovesAnimations
import io.github.kernelpilot.ui.theme.Space
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SettingsChoice { PAGE, MONITOR_TAB, REFRESH, BOOT_DELAY, SHORTCUT, HOME_SHORTCUT }

internal class SettingsTransferModel : ViewModel() {
    var busy by mutableStateOf(false)
        private set
    var result by mutableStateOf<RestoreResult?>(null)
        private set

    fun dismiss() { result = null }

    fun restore(resolver: ContentResolver, uri: Uri) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { graph.settingsBackup.restore(it) }
                        ?: throw IOException("File could not be opened")
                }
                val entries = imported.entries.toMutableList()
                if (imported.refreshNotifications) MonitorService.startIfEnabled(graph.app)
                if (imported.refreshKernelChecks) {
                    try {
                        KernelUpdates.schedule(graph.app,
                            graph.kernelSource.value.kernel != null && graph.settings.get(Settings.dailyKernelCheck))
                    } catch (_: RuntimeException) {
                        entries += RestoreEntry(RestoreStatus.FAILED, graph.app.getString(R.string.flash_daily_check),
                            graph.app.getString(R.string.restore_schedule_failed))
                    }
                }
                result = imported.copy(entries = entries)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = RestoreResult(listOf(RestoreEntry(RestoreStatus.FAILED, "", null)))
            } finally {
                busy = false
            }
        }
    }

    fun export(resolver: ContentResolver, uri: Uri, onComplete: suspend (Boolean) -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    resolver.openOutputStream(uri, "wt")?.use { graph.settingsBackup.export(it) }
                        ?: throw IOException("File could not be opened")
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                busy = false
            }
            onComplete(saved)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen() {
    val app = graph
    val context = LocalContext.current
    val resources = LocalResources.current
    val openAppUpdate = LocalOpenAppUpdate.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val transferModel: SettingsTransferModel = viewModel()
    val preferences by graph.settingsSnapshot.collectAsStateWithLifecycle()
    fun <T> value(pref: Pref<T>) = preferences?.get(pref.key) ?: pref.default
    fun <T> set(pref: Pref<T>, next: T) { scope.launch { graph.settings.set(pref, next) } }

    val root by graph.priv.state.collectAsStateWithLifecycle()
    val boot by graph.boot.state.collectAsStateWithLifecycle()
    val properties by graph.props.state.collectAsStateWithLifecycle()
    val scriptConfig by graph.tiles.state.collectAsStateWithLifecycle()
    val savedCount = boot.values.size + properties.props.count { it.value.onBoot } + scriptConfig.bootScripts.size
    var choice by rememberSaveable { mutableStateOf<SettingsChoice?>(null) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) transferModel.export(context.contentResolver, uri) { saved ->
            snackbar.showSnackbar(resources.getString(if (saved) R.string.saved else R.string.save_failed))
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transferModel.restore(context.contentResolver, uri)
    }
    val logFolder = value(Settings.kernelLogFolder).takeIf { it.isNotBlank() }?.let(Uri::parse)
    val logFolderName by produceState<String?>(null, logFolder) {
        value = logFolder?.let { tree ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val id = DocumentsContract.getTreeDocumentId(tree)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: id
                }.getOrNull()
            }
        }
    }
    var enableLogFolderOnPick by rememberSaveable { mutableStateOf(false) }
    val logFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val enable = enableLogFolderOnPick
        val resolver = context.contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        app.scope.launch(Dispatchers.Main.immediate) {
            try {
                withContext(Dispatchers.IO) { resolver.takePersistableUriPermission(uri, flags) }
                try {
                    app.settings.setKernelLogFolder(uri.toString(), enable)
                } catch (e: IOException) {
                    if (logFolder != uri) withContext(Dispatchers.IO) {
                        runCatching { resolver.releasePersistableUriPermission(uri, flags) }
                    }
                    throw e
                }
                if (logFolder != null && logFolder != uri) withContext(Dispatchers.IO) {
                    runCatching { resolver.releasePersistableUriPermission(logFolder, flags) }
                }
            } catch (_: IOException) {
                snackbar.showSnackbar(resources.getString(R.string.kernel_log_folder_unavailable))
            } catch (_: SecurityException) {
                snackbar.showSnackbar(resources.getString(R.string.kernel_log_folder_unavailable))
            }
        }
    }
    fun pickLogFolder(enable: Boolean) {
        enableLogFolderOnPick = enable
        try {
            logFolderPicker.launch(logFolder)
        } catch (_: ActivityNotFoundException) {
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.kernel_log_folder_unavailable)) }
        }
    }

    val pages = remember(resources) { mapOf("dashboard" to R.string.nav_dashboard, "live_monitor" to R.string.live_monitor,
        "cpu_gpu" to R.string.cpu_settings, "kernel" to R.string.nav_kernel, "flasher" to R.string.nav_flasher,
        "backups" to R.string.nav_backups, "profiles" to R.string.nav_profiles, "scripts" to R.string.nav_scripts,
        "props" to R.string.nav_props) }
    val start = value(Settings.startPage).takeIf { it in pages } ?: Settings.startPage.default
    val shortcut = floatingShortcut(value(Settings.floatingShortcut))
    val startTab = MonitorPage.fromPreference(value(Settings.liveMonitorStartTab))
    val delay = value(Settings.bootDelaySec)
    val refresh = value(Settings.refreshMs)
    val bootOn = value(Settings.bootEnabled)
    val protection = value(Settings.bootProtection)
    val disabledReason = value(Settings.bootDisabledReason)
    val canUseDynamicColor = supportsWallpaperColors
    val dynamicColor = canUseDynamicColor && value(Settings.dynamicColor)

    SubmenuScaffold { pad ->
        SearchLazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s,
                bottom = pad.calculateBottomPadding() + Space.l),
        ) {
            item("heading") { SubmenuHeading(stringResource(R.string.nav_settings)) }
            item(R.string.root_status) {
                Segment(0, 1, stringResource(R.string.root_access), supporting = stringResource(root.label()),
                    leading = { Icon(if (root == RootState.GRANTED) Icons.Rounded.VerifiedUser else Icons.Rounded.Security, null) },
                    enabled = root != RootState.CHECKING, onClick = { scope.launch { graph.priv.request() } })
            }
            section(R.string.app_updates, topPadding = Space.l)
            item(R.string.app_update_automatic) {
                SettingSwitch(0, 3, R.string.app_update_automatic, value(Settings.automaticAppUpdates),
                    { set(Settings.automaticAppUpdates, it) }, summary = R.string.app_update_automatic_summary)
            }
            item(R.string.app_update_floating) {
                SettingSwitch(1, 3, R.string.app_update_floating, value(Settings.showAppUpdateButton),
                    { set(Settings.showAppUpdateButton, it) }, summary = R.string.app_update_floating_summary)
            }
            item(R.string.app_update_check) {
                Segment(2, 3, stringResource(R.string.app_update_check), onClick = { openAppUpdate(true) })
            }
            section(R.string.settings_appearance, topPadding = Space.l)
            item(R.string.theme) {
                ThemeSelection(ThemeMode.fromId(value(Settings.theme))) { scope.launch { graph.settings.selectTheme(it) } }
            }
            item(R.string.dynamic_color) {
                SettingSwitch(1, 6, R.string.dynamic_color, dynamicColor,
                    { scope.launch { graph.settings.setDynamicColor(it) } },
                    summary = if (canUseDynamicColor) R.string.dynamic_color_summary else R.string.dynamic_color_unsupported,
                    enabled = canUseDynamicColor)
            }
            item(R.string.accent_color) {
                AccentSelection(Accent.fromId(value(Settings.accentColor)), dynamicColor) {
                    scope.launch { graph.settings.selectAccent(it) }
                }
            }
            item(R.string.reduce_app_motion) {
                SettingSwitch(3, 6, R.string.reduce_app_motion, value(Settings.reduceAppMotion), { set(Settings.reduceAppMotion, it) },
                    summary = R.string.reduce_app_motion_summary)
            }
            item(R.string.predictive_back_animations) {
                SettingSwitch(4, 6, R.string.predictive_back_animations, value(Settings.predictiveBackAnimations),
                    { set(Settings.predictiveBackAnimations, it) },
                    summary = R.string.predictive_back_animations_summary)
            }
            item(R.string.format_kernel_tweak_names) {
                SettingSwitch(5, 6, R.string.format_kernel_tweak_names, value(Settings.formatKernelTweakNames),
                    { set(Settings.formatKernelTweakNames, it) }, summary = R.string.format_kernel_tweak_names_summary)
            }
            section(R.string.settings_navigation_monitoring, topPadding = Space.l)
            item(R.string.startup_page) {
                SettingChoiceRow(0, 5, R.string.startup_page, stringResource(pages.getValue(start))) { choice = SettingsChoice.PAGE }
            }
            item(R.string.live_monitor_start) {
                SettingChoiceRow(1, 5, R.string.live_monitor_start, stringResource(startTab.label)) { choice = SettingsChoice.MONITOR_TAB }
            }
            item(R.string.refresh_interval) {
                SettingChoiceRow(2, 5, R.string.refresh_interval, stringResource(R.string.settings_refresh_value, refresh)) {
                    choice = SettingsChoice.REFRESH
                }
            }
            item(R.string.shortcut_destination) {
                SettingChoiceRow(3, 5, R.string.shortcut_destination, shortcut.label(resources)) {
                    choice = SettingsChoice.SHORTCUT
                }
            }
            item(R.string.home_shortcut_add) {
                Segment(4, 5, stringResource(R.string.home_shortcut_add), onClick = { choice = SettingsChoice.HOME_SHORTCUT })
            }
            section(R.string.tab_kernel_log, topPadding = Space.l)
            item(R.string.kernel_log_use_folder) {
                SettingSwitch(0, 2, R.string.kernel_log_use_folder, value(Settings.kernelLogUseFolder) && logFolder != null,
                    { on ->
                        if (on && logFolder == null) pickLogFolder(enable = true)
                        else set(Settings.kernelLogUseFolder, on)
                    })
            }
            item(R.string.kernel_log_choose_folder) {
                SettingChoiceRow(1, 2, R.string.kernel_log_choose_folder,
                    logFolderName ?: stringResource(R.string.kernel_log_no_folder)) { pickLogFolder(enable = false) }
            }
            section(R.string.cpu_temperature, topPadding = Space.l)
            item(R.string.show_notification) {
                SettingSwitch(0, 2, R.string.show_notification, value(Settings.tempNotification), { on ->
                    scope.launch {
                        graph.settings.set(Settings.tempNotification, on)
                        MonitorService.startIfEnabled(context)
                    }
                })
            }
            item(R.string.unit) {
                TemperatureSetting(value(Settings.fahrenheit)) { set(Settings.fahrenheit, it) }
            }
            section(R.string.apply_on_boot, topPadding = Space.l)
            if (disabledReason.isNotBlank() && !bootOn) {
                item("boot_guard_notice") {
                    Notice(Icons.Rounded.Info, disabledReason, color = MaterialTheme.colorScheme.errorContainer)
                }
            }
            item(R.string.apply_on_boot_enabled) {
                SettingSwitch(0, 4, R.string.apply_on_boot_enabled, bootOn, { on ->
                    scope.launch { graph.settings.setBootEnabled(on) }
                })
            }
            item(R.string.boot_delay) {
                Segment(1, 4, "", headlineContent = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        BootMetric(stringResource(R.string.settings_saved_count, savedCount),
                            stringResource(R.string.settings_saved_label), Modifier.weight(1f))
                        BootMetric(stringResource(R.string.seconds, delay), stringResource(R.string.boot_delay),
                            Modifier.weight(1f), onClick = { choice = SettingsChoice.BOOT_DELAY })
                    }
                })
            }
            item(R.string.boot_recovery) {
                SettingSwitch(2, 4, R.string.boot_recovery, protection || boot.imported.isNotEmpty(),
                    { on -> scope.launch { graph.settings.setBootProtection(on) } },
                    summary = if (boot.imported.isEmpty()) R.string.boot_recovery_summary else R.string.restore_boot_protected,
                    enabled = boot.imported.isEmpty())
            }
            item(R.string.clear_boot_settings) {
                Segment(3, 4, "", headlineContent = {
                    FilledTonalButton(onClick = { confirmClear = true }, enabled = savedCount != 0,
                        modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.clear_boot_settings), Modifier.padding(start = Space.s),
                            style = MaterialTheme.typography.bodyLarge)
                    }
                })
            }
            section(R.string.settings_backup, topPadding = Space.l)
            item("backup_actions") {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = Space.gutter), maxItemsInEachRow = 2,
                    horizontalArrangement = Arrangement.spacedBy(Space.segment)) {
                    BackupTile(R.string.settings_backup_tile, R.string.settings_export_label, Icons.Rounded.Upload,
                        transferModel.busy, Modifier.weight(1f).fillMaxRowHeight(), leading = true) {
                        exporter.launch("kernelpilot-settings-${System.currentTimeMillis()}.json")
                    }
                    BackupTile(R.string.settings_restore_tile, R.string.settings_import_label, Icons.Rounded.Download,
                        transferModel.busy, Modifier.weight(1f).fillMaxRowHeight(), leading = false) {
                        importer.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                }
            }
            if (transferModel.busy) item("backup_progress") {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.s))
            }
        }
    }

    when (choice) {
        SettingsChoice.SHORTCUT -> ChoiceSheet(stringResource(R.string.shortcut_destination), floatingShortcuts, shortcut,
            { it.label(resources) }, { set(Settings.floatingShortcut, it.id); choice = null }, { choice = null })
        SettingsChoice.HOME_SHORTCUT -> ChoiceSheet(stringResource(R.string.home_shortcut_add), floatingShortcuts, null,
            { it?.label(resources).orEmpty() }, { destination ->
                choice = null
                if (destination != null && !requestHomeShortcut(context, destination)) {
                    scope.launch { snackbar.showSnackbar(resources.getString(R.string.home_shortcut_unavailable)) }
                }
            }, { choice = null })
        SettingsChoice.PAGE -> ChoiceSheet(stringResource(R.string.startup_page), startPages.keys.toList(), start,
            { resources.getString(pages.getValue(it)) }, { set(Settings.startPage, it); choice = null }, { choice = null })
        SettingsChoice.MONITOR_TAB -> ChoiceSheet(stringResource(R.string.live_monitor_start), MonitorPage.entries, startTab,
            { resources.getString(it.label) }, { set(Settings.liveMonitorStartTab, it.preferenceId); choice = null }, { choice = null })
        SettingsChoice.REFRESH -> ChoiceSheet(stringResource(R.string.refresh_interval), listOf(500L, 1000L, 2000L, 3000L, 5000L),
            refresh, { resources.getString(R.string.settings_refresh_value, it) },
            { set(Settings.refreshMs, it); choice = null }, { choice = null })
        SettingsChoice.BOOT_DELAY -> ChoiceSheet(stringResource(R.string.boot_delay), listOf(0, 10, 20, 30, 60, 120), delay,
            { resources.getString(R.string.seconds, it) }, { set(Settings.bootDelaySec, it); choice = null }, { choice = null })
        null -> Unit
    }
    if (confirmClear) AppDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text(stringResource(R.string.clear_boot_settings)) },
        text = { Text(stringResource(R.string.settings_clear_boot_message)) },
        confirmButton = {
            TextButton(onClick = {
                confirmClear = false
                scope.launch {
                    try {
                        graph.boot.restore { BootConfig() }
                        graph.propertyEditor.clearBootOverrides()
                        graph.scripts.clearBootScripts()
                        snackbar.showSnackbar(resources.getString(R.string.cleared))
                    } catch (_: IOException) {
                        snackbar.showSnackbar(resources.getString(R.string.save_failed))
                    }
                }
            }) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) } },
    )
    transferModel.result?.let { RestoreResultDialog(it, transferModel::dismiss) }
}

internal fun RootState.label() = when (this) {
    RootState.GRANTED -> R.string.root_granted
    RootState.DENIED -> R.string.root_denied
    RootState.UNKNOWN -> R.string.root_unknown
    RootState.CHECKING -> R.string.root_checking
    RootState.UNAVAILABLE -> R.string.root_unavailable
    RootState.LOST -> R.string.root_lost
}

@Composable
private fun ThemeSelection(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val tileColors = ToggleButtonDefaults.colors(
        containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant,
        checkedContainerColor = colors.secondaryContainer, checkedContentColor = colors.onSecondaryContainer,
    )
    Segment(0, 6, "", headlineContent = {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val rows = if (maxWidth < 288.dp * LocalDensity.current.fontScale) ThemeMode.entries.chunked(2)
                else listOf(ThemeMode.entries)
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(stringResource(R.string.theme), style = MaterialTheme.typography.bodyLarge)
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                    for (modes in rows) {
                        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                            modes.forEachIndexed { index, mode ->
                                val (label, icon) = when (mode) {
                                    ThemeMode.SYSTEM -> R.string.theme_system to Icons.Rounded.PhoneAndroid
                                    ThemeMode.LIGHT -> R.string.theme_light to Icons.Rounded.Brightness5
                                    ThemeMode.DARK -> R.string.theme_dark to Icons.Rounded.DarkMode
                                    ThemeMode.AMOLED -> R.string.theme_amoled to Icons.Rounded.Contrast
                                }
                                ToggleButton(
                                    checked = selected == mode, onCheckedChange = { if (it) onSelect(mode) },
                                    modifier = Modifier.weight(1f).fillMaxHeight().semantics { role = Role.RadioButton },
                                    contentPadding = PaddingValues(horizontal = Space.xs, vertical = Space.s),
                                    colors = tileColors,
                                    shapes = when (index) {
                                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                        modes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                    },
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                                        Icon(icon, null, Modifier.size(20.dp))
                                        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    })
}

@Composable
private fun SettingSwitch(index: Int, count: Int, label: Int, checked: Boolean, change: (Boolean) -> Unit,
    summary: Int? = null, enabled: Boolean = true,
) {
    SwitchSegment(index, count, stringResource(label), checked, change,
        supporting = if (summary == null) null else stringResource(summary), enabled = enabled,
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(checked)
        })
}

@Composable
internal fun SettingChoiceRow(
    index: Int, count: Int, label: Int, value: String, enabled: Boolean = true,
    animateValue: Boolean = false, onClick: () -> Unit,
) {
    Segment(index, count, "", onClick = onClick, enabled = enabled, trailing = {
        Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
    }, headlineContent = {
        val labelText = stringResource(label)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 220.dp || LocalDensity.current.fontScale > 1.25f) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                    Text(labelText, style = MaterialTheme.typography.bodyLarge)
                    SettingChoiceValue(value, animateValue)
                }
            } else {
                val valueWidth = maxWidth * 0.45f
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
                    Text(labelText, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    SettingChoiceValue(value, animateValue, Modifier.widthIn(max = valueWidth), TextAlign.End)
                }
            }
        }
    })
}

@Composable
private fun SettingChoiceValue(
    value: String, animate: Boolean, modifier: Modifier = Modifier, textAlign: TextAlign = TextAlign.Start,
) {
    val style = MaterialTheme.typography.bodyMedium
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (animate && !LocalReducedMotion.current && !LocalSystemRemovesAnimations.current) {
        val effects = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
        AnimatedContent(
            targetState = value,
            modifier = modifier,
            transitionSpec = { ContentTransform(fadeIn(effects), ExitTransition.None, sizeTransform = null) },
            contentAlignment = if (textAlign == TextAlign.End) Alignment.CenterEnd else Alignment.CenterStart,
            label = "Setting value",
        ) { text ->
            Text(text, style = style, color = color, textAlign = textAlign)
        }
    } else {
        Text(value, modifier, style = style, color = color, textAlign = textAlign)
    }
}

@Composable
private fun TemperatureSetting(fahrenheit: Boolean, onSelect: (Boolean) -> Unit) {
    Segment(1, 2, "", headlineContent = {
        val label = stringResource(R.string.settings_temperature_unit)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 220.dp || LocalDensity.current.fontScale > 1.4f) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(label, style = MaterialTheme.typography.bodyLarge)
                    TemperatureUnits(fahrenheit, onSelect)
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    TemperatureUnits(fahrenheit, onSelect)
                }
            }
        }
    })
}

@Composable
private fun TemperatureUnits(fahrenheit: Boolean, onSelect: (Boolean) -> Unit) {
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        for (f in listOf(false, true)) ToggleButton(
            checked = fahrenheit == f, onCheckedChange = { onSelect(f) },
            modifier = Modifier.semantics { role = Role.RadioButton },
            shapes = if (f) ButtonGroupDefaults.connectedTrailingButtonShapes() else ButtonGroupDefaults.connectedLeadingButtonShapes(),
            contentPadding = PaddingValues(horizontal = Space.s),
        ) {
            Text(stringResource(if (f) R.string.settings_unit_f else R.string.settings_unit_c),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun BootMetric(value: String, label: String, modifier: Modifier, onClick: (() -> Unit)? = null) {
    val shape = MaterialTheme.shapes.medium
    val color = MaterialTheme.colorScheme.surfaceContainerHigh
    val content: @Composable () -> Unit = {
        Column(Modifier.padding(Space.s), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                if (onClick != null) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp))
            }
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (onClick == null) Surface(modifier, shape, color, content = content)
    else Surface(onClick = onClick, modifier = modifier, shape = shape, color = color, content = content)
}

@Composable
private fun BackupTile(
    label: Int, supporting: Int, icon: ImageVector, busy: Boolean, modifier: Modifier, leading: Boolean,
    onClick: () -> Unit,
) {
    val outer = MaterialTheme.shapes.large
    val inner = MaterialTheme.shapes.small
    val shape = if (leading) outer.copy(topEnd = inner.topEnd, bottomEnd = inner.bottomEnd)
        else outer.copy(topStart = inner.topStart, bottomStart = inner.bottomStart)
    FilledTonalButton(onClick = onClick, enabled = !busy, modifier = modifier,
        shapes = ButtonDefaults.shapes(shape = shape, pressedShape = inner),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = searchCardColor(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(Space.m),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(supporting), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RestoreResultDialog(result: RestoreResult, onDismiss: () -> Unit) {
    var details by remember(result) { mutableStateOf(false) }
    val fileFailed = result.entries.singleOrNull()?.name == ""
    val title = when {
        result.invalid != null -> R.string.restore_invalid
        fileFailed || result.entries.isNotEmpty() && result.entries.all { it.status == RestoreStatus.FAILED } ->
            R.string.restore_file_failed
        result.entries.any { it.status != RestoreStatus.RESTORED } -> R.string.restore_partial
        else -> R.string.settings_restored
    }
    AppDialog(onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Download, null) },
        title = { Text(stringResource(title)) },
        text = {
            when {
                result.invalid != null -> Text(result.invalid)
                fileFailed -> Text(stringResource(R.string.restore_open_failed))
                details -> LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    items(result.entries) { entry ->
                        Column {
                            Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                            val label = stringResource(entry.status.label())
                            Text(entry.reason?.let { "$label · $it" } ?: label, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    for (status in RestoreStatus.entries) Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Text(stringResource(status.label()), Modifier.weight(1f))
                        Text(stringResource(R.string.settings_saved_count, result.counts[status] ?: 0))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) } },
        dismissButton = if (result.invalid == null && !fileFailed && result.entries.isNotEmpty()) {
            { TextButton(onClick = { details = !details }) {
                Text(stringResource(if (details) R.string.restore_show_summary else R.string.restore_show_details))
            } }
        } else null,
    )
}

private fun RestoreStatus.label() = when (this) {
    RestoreStatus.RESTORED -> R.string.restore_status_restored
    RestoreStatus.UNAVAILABLE -> R.string.restore_status_unavailable
    RestoreStatus.PERMISSION -> R.string.restore_status_permission
    RestoreStatus.FAILED -> R.string.restore_status_failed
}
