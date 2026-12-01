package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.KernelConfigFile
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.graph
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Panel
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.components.KeyValue
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.nav.KernelConfigDocs
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.ManualFlasher
import io.github.kernelpilot.ui.nav.SchemaGenerator
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun FlasherScreen() {
    val navigate = LocalNavigate.current
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val src by graph.kernelSource.state.collectAsStateWithLifecycle()
    val showLogs by graph.settings.flow(Settings.flashShowLogs).collectAsStateWithLifecycle(true)
    val showHelp by graph.settings.flow(Settings.flashShowHelp).collectAsStateWithLifecycle(true)
    val daily by graph.settings.flow(Settings.dailyKernelCheck).collectAsStateWithLifecycle(false)
    var busy by rememberSaveable { mutableStateOf(false) }
    var progress by rememberSaveable { mutableStateOf<Float?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openInputStream(uri)?.use { String(it.readBytes().take(65_536).toByteArray()) } }.getOrNull() }
            KernelUpdates.parse(text ?: "").fold(
                onSuccess = { KernelUpdates.saveImported(it); snackbar.showSnackbar(res.getString(R.string.config_imported, it.kernel.name)) },
                onFailure = { snackbar.showSnackbar(res.getString(R.string.config_invalid, it.message)) },
            )
        }
    }
    val flasherDir = graph.flasher
    ScreenScaffold(floatingActionButton = {
        ExtendedFloatingActionButton(onClick = { navigate(ManualFlasher) }, icon = { Icon(Icons.Rounded.Bolt, null) }, text = { Text(stringResource(R.string.manual_flasher)) })
    }) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 112.dp)) {
            src.kernel?.let { k ->
                item("kernel") {
                    Panel(k.name, Icons.Rounded.CloudDownload, Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
                        animateSize = true) {
                        KeyValue(stringResource(R.string.latest_version), k.version)
                        KeyValue(stringResource(R.string.installed_kernel), System.getProperty("os.version") ?: "—")
                        KeyValue(stringResource(R.string.status), stringResource(if (KernelUpdates.isInstalled(k)) R.string.up_to_date else R.string.update_available))
                        k.date?.let { KeyValue(stringResource(R.string.date), it) }
                        progress?.let { p -> LinearWavyProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(vertical = Space.s)) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            OutlinedButton(enabled = !busy, onClick = {
                                busy = true
                                scope.launch {
                                    val r = runCatching { KernelUpdates.check() }
                                    snackbar.showSnackbar(r.fold({ res.getString(if (it) R.string.update_available else R.string.up_to_date) }, { res.getString(R.string.check_failed, it.message) }))
                                    busy = false
                                }
                            }) { Text(stringResource(R.string.check_now)) }
                            Button(enabled = !busy, onClick = {
                                busy = true
                                scope.launch {
                                    val dest = File(ctx.filesDir, "downloads/${k.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}-${k.version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.${if (k.type == "ak3") "zip" else "img"}")
                                    val r = runCatching { KernelUpdates.download(k, dest) { progress = it } }
                                    busy = false
                                    r.onSuccess { PendingFlash.file = it; navigate(ManualFlasher) }
                                        .onFailure { snackbar.showSnackbar(res.getString(R.string.download_failed, it.message)) }
                                }
                            }) { Text(stringResource(R.string.download_flash)) }
                            k.changelogUrl?.let { u -> TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, u.toUri())) }) { Text(stringResource(R.string.changelog)) } }
                        }
                    }
                }
            }
            section(R.string.custom_kernel_configs)
            item { Segment(0, 3, stringResource(R.string.import_config), supporting = stringResource(R.string.import_config_summary),
                onClick = { importer.launch(arrayOf("application/json", "text/plain", "*/*")) }, leading = { Icon(Icons.Rounded.Upload, null) }) }
            item { Segment(1, 3, stringResource(R.string.generate_schema), supporting = stringResource(R.string.generate_schema_summary),
                onClick = { navigate(SchemaGenerator) }, leading = { Icon(Icons.Rounded.DataObject, null) }) }
            item { Segment(2, 3, stringResource(R.string.documentation), onClick = { navigate(KernelConfigDocs) },
                leading = { Icon(Icons.AutoMirrored.Rounded.MenuBook, null) }, trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) }) }
            section(R.string.flasher_options)
            item { Segment(0, 4, stringResource(R.string.download_folder), supporting = File(ctx.filesDir, "downloads").path + "\n" +
                stringResource(R.string.backups_folder, flasherDir.backupsDir.path), supportingMono = true) }
            item { SwitchSegment(1, 4, stringResource(R.string.show_logs), showLogs, { scope.launch { graph.settings.set(Settings.flashShowLogs, it) } },
                supporting = stringResource(R.string.show_logs_summary, flasherDir.logsDir.path)) }
            item { SwitchSegment(2, 4, stringResource(R.string.show_help), showHelp, { scope.launch { graph.settings.set(Settings.flashShowHelp, it) } },
                supporting = stringResource(R.string.show_help_summary)) }
            item { SwitchSegment(3, 4, stringResource(R.string.daily_check), daily, { on ->
                scope.launch { graph.settings.set(Settings.dailyKernelCheck, on); KernelUpdates.schedule(ctx, on) }
            }, supporting = stringResource(R.string.daily_check_summary), enabled = src.kernel != null) }
        }
    }
}

private fun displayName(ctx: android.content.Context, uri: Uri): String = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
}.getOrNull() ?: uri.lastPathSegment ?: "file"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManualFlasherScreen() {
    val vm: FlashViewModel = viewModel()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val showHelp by graph.settings.flow(Settings.flashShowHelp).collectAsStateWithLifecycle(true)
    val showLogs by graph.settings.flow(Settings.flashShowLogs).collectAsStateWithLifecycle(true)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.pick(it, displayName(ctx, it)) } }
    val log by vm.log.collectAsStateWithLifecycle()
    val lines by log.lines.collectAsStateWithLifecycle()
    val progress by log.progress.collectAsStateWithLifecycle()
    var rebootAsk by rememberSaveable { mutableStateOf(false) }
    SubmenuScaffold { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).verticalScroll(rememberScrollState())
            .padding(top = Space.s, bottom = pad.calculateBottomPadding() + Space.l)) {
            SubmenuHeading(stringResource(R.string.manual_flasher))
            if (showHelp) Notice(Icons.Rounded.Info, stringResource(R.string.manual_flasher_help))
            val layout = ui.layout
            when {
                ui.layoutError -> Notice(Icons.Rounded.Warning, stringResource(R.string.layout_unavailable), color = MaterialTheme.colorScheme.errorContainer)
                layout != null -> Panel(stringResource(R.string.device), Icons.Rounded.Info, Modifier.padding(Space.gutter)) {
                    KeyValue(stringResource(R.string.ab_device), if (layout.abDevice)
                        stringResource(if (layout.virtualAb) R.string.yes_virtual_ab else R.string.yes) else stringResource(R.string.no))
                    if (layout.abDevice) KeyValue(stringResource(R.string.active_slot), layout.activeSlot)
                    KeyValue(stringResource(R.string.partitions_dir), layout.byNameDir, valueMono = true)
                }
                else -> Loading(Modifier.size(120.dp))
            }
            if (ui.phase in setOf(Phase.PICK, Phase.READY, Phase.INSPECTING, Phase.FAILED, Phase.DONE)) {
                FilledTonalButton(onClick = { vm.reset(); picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    enabled = layout != null, modifier = Modifier.padding(horizontal = Space.gutter)) {
                    Icon(Icons.Rounded.FileOpen, null); Text(stringResource(R.string.choose_file), Modifier.padding(start = Space.s))
                }
            }
            if (ui.phase == Phase.INSPECTING) Loading(Modifier.size(96.dp))
            when (val p = ui.picked) {
                is Picked.Invalid -> Notice(Icons.Rounded.Cancel, p.reason, color = MaterialTheme.colorScheme.errorContainer)
                is Picked.Image -> Panel(p.name, Icons.Rounded.FileOpen, Modifier.padding(Space.gutter)) {
                    val imageType = if (p.partitions == listOf("recovery")) stringResource(R.string.recovery_image_type) else p.info.kind.toString()
                    KeyValue(stringResource(R.string.image_type), imageType)
                    KeyValue(stringResource(R.string.header_version), p.info.headerVersion?.toString() ?: "—")
                    p.info.kernelFormat?.let { KeyValue(stringResource(R.string.kernel_format), it) }
                    KeyValue(stringResource(R.string.size), "${p.info.size} B")
                    KeyValue(stringResource(R.string.avb_footer), stringResource(if (p.info.hasAvbFooter) R.string.yes else R.string.no))
                    val targets = p.targets(layout)
                    if (targets.isNotEmpty()) {
                        Text(stringResource(R.string.target), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = Space.m))
                        if (targets.any { it.name == "recovery" }) {
                            Text(stringResource(R.string.recovery_target_hint), style = MaterialTheme.typography.bodySmall)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            targets.forEach { t ->
                                ToggleButton(checked = ui.target == t, onCheckedChange = { vm.choose(t) }, enabled = ui.phase == Phase.READY) {
                                    Text(t.fullName + if (layout?.abDevice == true && t.slot == layout.activeSlot) " · ${stringResource(R.string.active)}" else "")
                                }
                            }
                        }
                    } else Text(stringResource(R.string.no_matching_partition), color = MaterialTheme.colorScheme.error)
                }
                is Picked.Ak3 -> Panel(p.info.kernelString ?: p.name, Icons.Rounded.FileOpen, Modifier.padding(Space.gutter)) {
                    KeyValue(stringResource(R.string.package_type), "AnyKernel3")
                    KeyValue(stringResource(R.string.devices), if (p.info.deviceCheck) p.info.devices.joinToString() else stringResource(R.string.any_device))
                    p.info.supportedVersions?.let { KeyValue(stringResource(R.string.android_versions), it) }
                    KeyValue(stringResource(R.string.target), stringResource(R.string.ak3_target, layout?.activeSlot?.ifEmpty { "-" } ?: "-"))
                    Notice(Icons.Rounded.Warning, stringResource(R.string.ak3_warning), color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.padding(top = Space.s))
                }
                null -> {}
            }
            if (ui.phase == Phase.READY && (ui.picked is Picked.Ak3 || (ui.picked is Picked.Image && ui.target != null))) {
                Button(onClick = { vm.preflight() }, modifier = Modifier.padding(Space.gutter).fillMaxWidth()) { Text(stringResource(R.string.run_checks)) }
            }
            if (ui.phase == Phase.PREFLIGHT) Loading(Modifier.size(96.dp))
            if (ui.checks.isNotEmpty()) {
                SectionTitle(stringResource(R.string.preflight))
                ui.checks.forEachIndexed { i, c ->
                    Segment(i, ui.checks.size, c.label, supporting = c.detail, leading = {
                        Icon(if (c.ok) Icons.Rounded.CheckCircle else Icons.Rounded.Cancel, null, tint = if (c.ok) AppTheme.ext.success else MaterialTheme.colorScheme.error)
                    })
                }
            }
            if (ui.phase == Phase.RUNNING || ui.phase == Phase.DONE || ui.phase == Phase.FAILED) {
                val pr = progress
                if (pr != null) LinearWavyProgressIndicator(progress = { pr }, modifier = Modifier.fillMaxWidth().padding(Space.gutter))
                else if (ui.phase == Phase.RUNNING) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(Space.gutter))
                when (ui.phase) {
                    Phase.DONE -> Notice(Icons.Rounded.CheckCircle, stringResource(R.string.flash_done))
                    Phase.FAILED -> Notice(Icons.Rounded.Warning, stringResource(R.string.flash_failed, ui.message ?: ""), color = MaterialTheme.colorScheme.errorContainer)
                    else -> {}
                }
                if (showLogs || ui.phase != Phase.RUNNING) {
                    SectionTitle(stringResource(R.string.log))
                    SelectionContainer {
                        Column(Modifier.padding(horizontal = Space.gutter)) { lines.forEach { Text(it, style = AppTheme.ext.monoSmall) } }
                    }
                }
                if (ui.phase == Phase.DONE) OutlinedButton(onClick = { rebootAsk = true }, modifier = Modifier.padding(Space.gutter)) {
                    Icon(Icons.Rounded.RestartAlt, null); Text(stringResource(R.string.reboot), Modifier.padding(start = Space.s))
                }
            }
        }
    }
    if (ui.phase == Phase.CONFIRM) {
        val allOk = ui.checks.all { it.ok }
        AppDialog(
            onDismissRequest = { vm.cancel() },
            icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(stringResource(if (allOk) R.string.confirm_flash else R.string.cannot_flash)) },
            text = {
                Text(if (!allOk) stringResource(R.string.checks_failed) else when (val p = ui.picked) {
                    is Picked.Image -> stringResource(R.string.confirm_image, p.name, ui.target?.fullName ?: "", ui.target?.path ?: "")
                    is Picked.Ak3 -> stringResource(R.string.confirm_ak3, p.name, ui.layout?.activeSlot ?: "")
                    else -> ""
                })
            },
            confirmButton = { if (allOk) Button(onClick = { vm.run() }) { Text(stringResource(R.string.backup_and_flash)) } },
            dismissButton = { TextButton(onClick = { vm.cancel() }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (rebootAsk && ui.phase == Phase.DONE) AppDialog(
        onDismissRequest = { rebootAsk = false }, title = { Text(stringResource(R.string.reboot_now)) },
        text = if (ui.recoveryFlashed) {
            {
                OutlinedButton(onClick = { rebootAsk = false; vm.flasher.reboot("recovery") }) {
                    Text(stringResource(R.string.reboot_to_recovery))
                }
            }
        } else null,
        confirmButton = { Button(onClick = { rebootAsk = false; vm.flasher.reboot() }) { Text(stringResource(R.string.reboot)) } },
        dismissButton = { TextButton(onClick = { rebootAsk = false }) { Text(stringResource(R.string.later)) } },
    )
}

@Composable
private fun SectionTitle(t: String) = io.github.kernelpilot.ui.components.SectionHeader(t)

@Composable
fun KernelConfigDocsScreen() {
    SubmenuScaffold { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s,
            bottom = pad.calculateBottomPadding() + Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            item("intro") {
                SubmenuHeading(stringResource(R.string.documentation))
                Text(stringResource(R.string.docs_intro), Modifier.padding(horizontal = Space.gutter),
                    style = MaterialTheme.typography.bodyLarge)
            }
            section(R.string.docs_fields)
            item {
                Column(Modifier.padding(horizontal = Space.gutter), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    ConfigField("kernel.name · kernel.version", R.string.docs_field_version)
                    ConfigField("kernel.url · kernel.type · kernel.partition", R.string.docs_field_download)
                    ConfigField("kernel.sha256 · configUrl", R.string.docs_field_integrity)
                }
            }
            section(R.string.docs_example)
            item {
                Surface(Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                    color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.large) {
                    SelectionContainer {
                        Text(KernelUpdates.template(), Modifier.padding(Space.m), style = AppTheme.ext.monoSmall)
                    }
                }
            }
            section(R.string.docs_security)
            item { Notice(Icons.Rounded.Info, stringResource(R.string.docs_security_body)) }
        }
    }
}

@Composable
private fun ConfigField(names: String, description: Int) {
    Text(names, style = MaterialTheme.typography.titleSmallEmphasized)
    Text(stringResource(description), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Space.xs))
}

/** Builds a valid configuration from a form and saves it through the Storage Access Framework. */
@Composable
fun SchemaGeneratorScreen() {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    var name by rememberSaveable { mutableStateOf("") }
    var version by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("https://") }
    var sha by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("ak3") }
    var partition by rememberSaveable { mutableStateOf("boot") }
    var changelog by rememberSaveable { mutableStateOf("") }
    var configUrl by rememberSaveable { mutableStateOf("") }
    val cfg = KernelConfigFile(configUrl = configUrl.ifBlank { null }, kernel = KernelSource(name.trim(), version.trim(), url.trim(), sha.trim().ifBlank { null },
        type, if (type == "image") partition else null, changelog.trim().ifBlank { null }, java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())))
    val json = AppJson.encodeToString(KernelConfigFile.serializer(), cfg)
    val valid = KernelUpdates.parse(json)
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } }.isSuccess }
            snackbar.showSnackbar(res.getString(if (ok) R.string.saved else R.string.save_failed))
        }
    }
    SubmenuScaffold { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).verticalScroll(rememberScrollState())
            .padding(start = Space.gutter, end = Space.gutter, top = Space.s, bottom = pad.calculateBottomPadding() + Space.gutter)) {
            SubmenuHeading(stringResource(R.string.generate_schema), horizontalPadding = 0.dp)
            Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.kernel_name)) }, singleLine = true)
                OutlinedTextField(version, { version = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.kernel_version_field)) }, singleLine = true,
                    supportingText = { Text(stringResource(R.string.kernel_version_hint)) })
                OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.download_url)) }, singleLine = true)
                OutlinedTextField(sha, { sha = it }, Modifier.fillMaxWidth(), label = { Text("SHA-256") }, singleLine = true, textStyle = AppTheme.ext.mono)
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    ToggleButton(type == "ak3", { type = "ak3" }) { Text("AnyKernel3") }
                    ToggleButton(type == "image", { type = "image" }) { Text(stringResource(R.string.raw_image)) }
                }
                if (type == "image") Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    listOf("boot", "init_boot", "vendor_boot", "dtbo").forEach { p -> ToggleButton(partition == p, { partition = p }) { Text(p) } }
                }
                OutlinedTextField(changelog, { changelog = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.changelog_url)) }, singleLine = true)
                OutlinedTextField(configUrl, { configUrl = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.config_url)) }, singleLine = true,
                    supportingText = { Text(stringResource(R.string.config_url_hint)) })
                valid.exceptionOrNull()?.let { Text(it.message ?: "", color = MaterialTheme.colorScheme.error) }
                SelectionContainer { Text(json, style = AppTheme.ext.monoSmall) }
                Button(onClick = { saver.launch("kernel-config.json") }, enabled = valid.isSuccess) { Text(stringResource(R.string.save_json)) }
            }
        }
    }
}

