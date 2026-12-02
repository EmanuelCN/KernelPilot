package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.nav.FlashStorage
import io.github.kernelpilot.ui.nav.KernelConfigDocs
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.ManualFlasher
import io.github.kernelpilot.ui.nav.SchemaGenerator
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.searchAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun FlashPage(
    footer: (@Composable () -> Unit)? = null, scrollKey: Any? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(scrollKey) { if (scrollKey != null) scroll.scrollTo(0) }
    SubmenuScaffold { pad ->
        val layout = Modifier.fillMaxSize().imePadding().padding(top = pad.calculateTopPadding())
        val horizontal = Modifier.padding(horizontal = Space.gutter)
        Column(layout) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).then(horizontal)
                .padding(top = Space.s, bottom = if (footer == null) pad.calculateBottomPadding() + Space.l else Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.s), content = content)
            if (footer != null) Column(Modifier.fillMaxWidth().then(horizontal)
                .padding(bottom = pad.calculateBottomPadding() + Space.s), content = { footer() })
        }
    }
}

@Composable
internal fun FlashTitle(title: String, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = Space.xs), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        action()
    }
}

@Composable
internal fun FlashSection(@StringRes title: Int, trailing: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = Space.s, start = Space.xs, end = Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(title), Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
        trailing?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        actions()
    }
}

@Composable
internal fun FlashSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s), content = content)
    }
}

@Composable
internal fun <T> FlashChoices(options: List<T>, selected: T?, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        options.forEachIndexed { index, option ->
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                else -> ButtonGroupDefaults.connectedTrailingButtonShapes()
            }
            ToggleButton(checked = option == selected, onCheckedChange = { if (option != selected) onSelect(option) },
                modifier = Modifier.weight(1f), shapes = shapes) { Text(label(option)) }
        }
    }
}

@Composable
internal fun rememberFlashCopy(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    return { text ->
        scope.launch {
            val result = runCatching { clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("KernelPilot", text))) }
            if (result.isFailure) Toast.makeText(ctx, R.string.flash_copy_failed, Toast.LENGTH_SHORT).show()
        }
    }
}

private enum class KernelAction { IMPORT, CHECK, DOWNLOAD, REMOVE }

@Composable
fun FlasherScreen() {
    val navigate = LocalNavigate.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val src by graph.kernelSource.state.collectAsStateWithLifecycle()
    val showLogs by graph.settings.flow(Settings.flashShowLogs).collectAsStateWithLifecycle(true)
    val showHelp by graph.settings.flow(Settings.flashShowHelp).collectAsStateWithLifecycle(true)
    val daily by graph.settings.flow(Settings.dailyKernelCheck).collectAsStateWithLifecycle(false)
    val operation by graph.flashOps.current.collectAsStateWithLifecycle()
    val slot by produceState("") { value = withContext(Dispatchers.IO) { Partitions.prop("ro.boot.slot_suffix").removePrefix("_").uppercase() } }
    var action by remember { mutableStateOf<KernelAction?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var removeAsk by remember { mutableStateOf(false) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && action == null) {
            action = KernelAction.IMPORT
            scope.launch {
                val message = try {
                    val result = KernelUpdates.import(ctx, uri)
                    ctx.getString(R.string.config_imported, result.kernel.name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ctx.getString(R.string.config_invalid, e.message)
                } finally {
                    action = null
                }
                snackbar.showSnackbar(message)
            }
        }
    }
    val importConfig = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }
    FlashPage {
        SubmenuHeading(stringResource(R.string.flash_title), context = slot.takeIf(String::isNotEmpty)?.let {
            stringResource(R.string.flash_active_slot_value, it)
        }, horizontalPadding = 0.dp)
        Surface(onClick = { navigate(ManualFlasher) }, modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = MaterialTheme.shapes.large) {
            Row(Modifier.heightIn(min = 84.dp).padding(Space.m), horizontalArrangement = Arrangement.spacedBy(Space.m),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Bolt, null)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.manual_flasher), style = MaterialTheme.typography.titleMediumEmphasized)
                    Text(stringResource(R.string.flash_manual_summary), style = MaterialTheme.typography.bodySmall)
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
            }
        }
        src.kernel?.let { k ->
            Box(Modifier.searchAnchor(R.string.flash_kernel_updates)) { FlashSection(R.string.flash_kernel_updates) }
            KernelUpdateCard(k, action, progress, operation?.running != true,
                onCheck = {
                    action = KernelAction.CHECK
                    scope.launch {
                        val message = try {
                            ctx.getString(if (KernelUpdates.check()) R.string.update_available else R.string.up_to_date)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ctx.getString(R.string.check_failed, e.message)
                        } finally {
                            action = null
                        }
                        snackbar.showSnackbar(message)
                    }
                },
                onDownload = {
                    action = KernelAction.DOWNLOAD
                    scope.launch {
                        try {
                            val safe = Regex("[^A-Za-z0-9._-]")
                            val name = "${k.name.replace(safe, "_")}-${k.version.replace(safe, "_")}"
                            val dest = File(KernelUpdates.downloadsDir(ctx), "$name.${if (k.type == "ak3") "zip" else "img"}")
                            val file = KernelUpdates.download(k, dest) { progress = it }
                            PendingFlash.download = DownloadedFlash(file, k.type, k.partition)
                            navigate(ManualFlasher)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            snackbar.showSnackbar(ctx.getString(R.string.download_failed, e.message))
                        } finally {
                            action = null
                            progress = null
                        }
                    }
                },
                onChangelog = { url -> scope.launch {
                    if (runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }.isFailure) {
                        snackbar.showSnackbar(ctx.getString(R.string.flash_changelog_unavailable))
                    }
                } },
                onReplace = importConfig, onRemove = { removeAsk = true })
        }
        FlashSection(R.string.flash_kernel_configurations, stringResource(R.string.flash_import_count, if (src.kernel == null) 0 else 1))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 275.dp || LocalDensity.current.fontScale > 1.4f
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                ConfigAction(R.string.flash_import_config, R.string.flash_import_summary, Icons.Rounded.Upload, Modifier.fillMaxWidth().searchAnchor(R.string.flash_import_config), action == null, importConfig)
                ConfigAction(R.string.flash_generate_config, R.string.flash_generate_summary, Icons.Rounded.DataObject, Modifier.fillMaxWidth(), true) { navigate(SchemaGenerator) }
            } else Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                ConfigAction(R.string.flash_import_config, R.string.flash_import_summary, Icons.Rounded.Upload, Modifier.weight(1f).searchAnchor(R.string.flash_import_config), action == null, importConfig)
                ConfigAction(R.string.flash_generate_config, R.string.flash_generate_summary, Icons.Rounded.DataObject, Modifier.weight(1f), true) { navigate(SchemaGenerator) }
            }
        }
        Segment(0, 1, stringResource(R.string.documentation), onClick = { navigate(KernelConfigDocs) },
            horizontalPadding = 0.dp, leading = { Icon(Icons.AutoMirrored.Rounded.MenuBook, null) },
            trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
        FlashSection(R.string.flasher_options)
        Column {
            Segment(0, 4, stringResource(R.string.flash_storage), supporting = stringResource(R.string.flash_storage_summary),
                horizontalPadding = 0.dp, onClick = { navigate(FlashStorage) },
                leading = { Icon(Icons.Rounded.Folder, null) }, trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
            SwitchSegment(1, 4, stringResource(R.string.flash_show_live_log), showLogs, { scope.launch { graph.settings.set(Settings.flashShowLogs, it) } },
                supporting = stringResource(R.string.flash_show_live_log_summary), horizontalPadding = 0.dp, modifier = Modifier.searchAnchor(R.string.flash_show_live_log))
            SwitchSegment(2, 4, stringResource(R.string.show_help), showHelp, { scope.launch { graph.settings.set(Settings.flashShowHelp, it) } },
                supporting = stringResource(R.string.flash_show_help_summary), horizontalPadding = 0.dp, modifier = Modifier.searchAnchor(R.string.show_help))
            SwitchSegment(3, 4, stringResource(R.string.flash_daily_check), daily, { on ->
                scope.launch { graph.settings.set(Settings.dailyKernelCheck, on); KernelUpdates.schedule(ctx, on) }
            }, supporting = stringResource(if (src.kernel == null) R.string.flash_daily_unavailable else R.string.flash_daily_summary),
                enabled = src.kernel != null && action != KernelAction.REMOVE, horizontalPadding = 0.dp, modifier = Modifier.searchAnchor(R.string.flash_daily_check))
        }
    }
    if (removeAsk) AppDialog(
        onDismissRequest = { removeAsk = false }, title = { Text(stringResource(R.string.flash_remove_config)) },
        text = { Text(stringResource(R.string.flash_remove_config_prompt)) },
        dismissButton = { TextButton(onClick = { removeAsk = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { Button(onClick = {
            removeAsk = false
            action = KernelAction.REMOVE
            scope.launch {
                try {
                    KernelUpdates.removeImported(ctx)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    snackbar.showSnackbar(ctx.getString(R.string.flash_remove_failed, e.message))
                } finally {
                    action = null
                }
            }
        }) { Text(stringResource(R.string.flash_remove)) } },
    )
}

@Composable
private fun ConfigAction(@StringRes title: Int, @StringRes summary: Int, icon: ImageVector, modifier: Modifier,
    enabled: Boolean, onClick: () -> Unit) {
    Surface(onClick, modifier, enabled = enabled, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(title), style = MaterialTheme.typography.titleSmallEmphasized)
            Text(stringResource(summary), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun KernelUpdateCard(kernel: KernelSource, action: KernelAction?, progress: Float?, canDownload: Boolean,
    onCheck: () -> Unit, onDownload: () -> Unit, onChangelog: (String) -> Unit, onReplace: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val installed by produceState<Boolean?>(null, kernel) {
        value = null
        value = withContext(Dispatchers.IO) { KernelUpdates.isInstalled(kernel) }
    }
    FlashSurface {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Icon(Icons.Rounded.Memory, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(kernel.name, style = MaterialTheme.typography.titleMediumEmphasized)
                Text(stringResource(when (installed) {
                    true -> R.string.up_to_date
                    false -> R.string.update_available
                    null -> R.string.metric_waiting
                }), style = MaterialTheme.typography.bodySmall)
            }
            Box {
                IconAction(Icons.Rounded.MoreVert, stringResource(R.string.flash_manage_config), { menu = true }, enabled = action == null)
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.check_now)) }, onClick = { menu = false; onCheck() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.flash_replace_config)) }, onClick = { menu = false; onReplace() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.flash_remove_config)) }, onClick = { menu = false; onRemove() })
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.installed_kernel), style = MaterialTheme.typography.labelMedium)
                Text(if (installed == true) kernel.version else System.getProperty("os.version") ?: "—", style = MaterialTheme.typography.bodySmall)
            }
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.latest_version), style = MaterialTheme.typography.labelMedium)
                Text(kernel.version, style = MaterialTheme.typography.titleSmall)
                kernel.date?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        Column(Modifier.animateContentSize()) {
            when {
                action == KernelAction.DOWNLOAD && progress != null ->
                    LinearWavyProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                action == KernelAction.DOWNLOAD || action == KernelAction.CHECK ->
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            kernel.changelogUrl?.let { url ->
                FilledTonalButton(onClick = { onChangelog(url) }) { Text(stringResource(R.string.changelog)) }
            }
            Button(onClick = onDownload, enabled = action == null && canDownload) {
                Icon(Icons.Rounded.CloudDownload, null)
                Text(stringResource(R.string.flash_download_review), Modifier.padding(start = Space.xs))
            }
        }
    }
}

@Composable
internal fun FlashStorageScreen() {
    val ctx = LocalContext.current
    val copy = rememberFlashCopy()
    val paths = listOf(
        R.string.flash_downloads to KernelUpdates.downloadsDir(ctx),
        R.string.flash_partition_backups to graph.flasher.backupsDir,
        R.string.flash_logs to graph.flasher.logsDir,
    )
    FlashPage {
        SubmenuHeading(stringResource(R.string.flash_storage), horizontalPadding = 0.dp)
        Column {
            paths.forEachIndexed { index, (label, file) ->
                Segment(index, paths.size, stringResource(label), horizontalPadding = 0.dp,
                    supportingContent = { Text(file.absolutePath, style = AppTheme.ext.monoSmall) },
                    leading = { Icon(Icons.Rounded.Folder, null, tint = MaterialTheme.colorScheme.primary) },
                    trailing = { IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.flash_copy_path), { copy(file.absolutePath) }) })
            }
        }
    }
}
