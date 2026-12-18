package io.github.kernelpilot.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.flash.ComponentKind
import io.github.kernelpilot.flash.ExportableComponent
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.FlashOps
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.flash.SlotImageInspector
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ResolvedText
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface BackupLayout {
    data object Loading : BackupLayout
    data object Unavailable : BackupLayout
    data class Ready(val layout: PartitionLayout) : BackupLayout
}

internal suspend fun discoverBackupLayout(): BackupLayout = try {
    val layout = Partitions.discover(graph.priv)
    if (layout == null || layout.partitions.isEmpty()) BackupLayout.Unavailable else BackupLayout.Ready(layout)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    BackupLayout.Unavailable
}

internal const val backupOperationPrefix = "backup-center-"
private const val createOperation = "create"

internal fun startBackupOperation(kind: String, title: String, work: suspend (FlashLog) -> Unit): Boolean =
    graph.flashOps.launch(backupOperationPrefix + kind, title, block = work)

internal fun validBackupName(name: String) = name.trim().length in 1..96 && name.none { it.isISOControl() }

private fun ExportableComponent.selectionKey(): String = "$fullName:${kind.name}"

@Composable
internal fun activeSlotLabel(layout: PartitionLayout?): String? =
    layout?.takeIf { it.abDevice }?.activeSlot?.removePrefix("_")?.takeIf { it.isNotBlank() }?.let {
        stringResource(R.string.backup_active_slot, it.uppercase())
    }

@Composable
internal fun BackupLayoutStatus(partitions: BackupLayout, onRetry: () -> Unit) {
    when (partitions) {
        BackupLayout.Loading -> ResolvedText(
            "", waiting = true, placeholder = stringResource(R.string.backup_reading_partitions),
            modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        BackupLayout.Unavailable -> Notice(
            Icons.Rounded.Warning, stringResource(R.string.layout_unavailable), color = MaterialTheme.colorScheme.errorContainer,
        ) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.tool_retry)) }
        }
        is BackupLayout.Ready -> Unit
    }
}

@Composable
fun CreateBackupScreen() {
    val nav = LocalNav.current
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    var request by remember { mutableIntStateOf(0) }
    val partitions by produceState<BackupLayout>(BackupLayout.Loading, request) {
        value = BackupLayout.Loading
        value = discoverBackupLayout()
    }
    val layout = (partitions as? BackupLayout.Ready)?.layout
    val all = layout?.partitions.orEmpty()
    val slots = remember(all) { all.map { it.slot }.filter(String::isNotEmpty).distinct().sorted() }
    var requestedSlot by rememberSaveable { mutableStateOf<String?>(null) }
    val visibleSlot = requestedSlot?.takeIf { it in slots } ?: layout?.activeSlot?.takeIf { it in slots }
        ?: slots.firstOrNull()
    val exportSlot = visibleSlot.orEmpty()
    val visible = remember(all, visibleSlot) { all.filter { it.slot.isEmpty() || it.slot == visibleSlot } }
    val sharedNames = remember(all) { all.filter { it.slot.isEmpty() }.mapTo(mutableSetOf()) { it.name } }
    val nameField = rememberTextFieldState()
    var selection by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var componentSelection by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    val selectedNames = remember(selection) { selection.toSet() }
    val selectedComponentKeys = remember(componentSelection) { componentSelection.toSet() }

    val componentsBySlot = remember(layout?.byNameDir) { mutableStateMapOf<String, List<ExportableComponent>>() }
    var loadingComponents by remember(layout?.byNameDir, exportSlot) { mutableStateOf(false) }
    LaunchedEffect(layout, exportSlot) {
        if (layout == null || exportSlot in componentsBySlot) return@LaunchedEffect
        loadingComponents = true
        try {
            componentsBySlot[exportSlot] = SlotImageInspector.discoverLiveExportables(layout, exportSlot)
        } finally {
            loadingComponents = false
        }
    }
    val visibleComponents = componentsBySlot[exportSlot].orEmpty()
    val allDiscoveredComponents = componentsBySlot.values.flatten().distinctBy { it.selectionKey() }
    val selected = remember(all, selectedNames) { all.filter { it.fullName in selectedNames } }
    val selectedComponents = remember(allDiscoveredComponents, selectedComponentKeys) {
        allDiscoveredComponents.filter { it.selectionKey() in selectedComponentKeys }
    }
    val total = remember(selected, selectedComponents) {
        selected.sumOf { it.size } + selectedComponents.sumOf { it.size }
    }
    val totalSelectedCount = selected.size + selectedComponents.size
    var submitted by rememberSaveable { mutableStateOf(false) }
    val op by graph.flashOps.current.collectAsStateWithLifecycle()
    val busy = op?.running == true
    val operation = op?.takeIf { it.running || submitted && it.kind == backupOperationPrefix + createOperation }
    val created = submitted && operation?.ok == true
    val visibleNames = remember(visible) { visible.mapTo(mutableSetOf()) { it.fullName } }
    val visibleComponentKeys = remember(visibleComponents) { visibleComponents.mapTo(mutableSetOf()) { it.selectionKey() } }
    val allVisibleSelected = (visibleNames.isNotEmpty() || visibleComponentKeys.isNotEmpty()) &&
        selectedNames.containsAll(visibleNames) && selectedComponentKeys.containsAll(visibleComponentKeys)
    val createLabel = stringResource(R.string.backup_create_action)
    val componentsOnly = selected.isEmpty() && selectedComponents.isNotEmpty()

    var pendingExport by remember { mutableStateOf<List<ExportableComponent>?>(null) }
    var exportingComponents by remember { mutableStateOf(false) }
    val handleExportResult: (android.net.Uri?) -> Unit = { uri ->
        val items = pendingExport
        pendingExport = null
        if (uri != null && !items.isNullOrEmpty()) {
            exportingComponents = true
            scope.launch {
                val ok = try {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val out = context.contentResolver.openOutputStream(uri)
                                ?: error(resources.getString(R.string.save_failed))
                            out.use {
                                if (items.size == 1) SlotImageInspector.exportComponent(items.single(), it)
                                else SlotImageInspector.exportComponentsZip(items, it)
                            }
                        }.isSuccess
                    }
                } finally {
                    exportingComponents = false
                }
                snackbar.showSnackbar(resources.getString(if (ok) R.string.saved else R.string.save_failed))
            }
        }
    }
    val exportSingleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
        handleExportResult,
    )
    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
        handleExportResult,
    )
    fun launchComponentSaveAs(items: List<ExportableComponent>) {
        if (busy || exportingComponents) {
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.flash_busy)) }
            return
        }
        pendingExport = items
        if (items.size == 1) {
            exportSingleLauncher.launch(items.single().suggestedFilename)
        } else {
            val base = nameField.text.toString().trim().ifEmpty { "boot-components" }.replace('/', '_').replace('\\', '_')
            exportZipLauncher.launch("$base.zip")
        }
    }

    SubmenuScaffold { pad ->
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.m, bottom = pad.calculateBottomPadding() + Space.l),
        ) {
            item("heading") {
                SubmenuHeading(createLabel, context = activeSlotLabel(layout))
                Column(Modifier.padding(horizontal = Space.gutter)) {
                    val name = nameField.text.toString()
                    ToolNameField(nameField, stringResource(R.string.backup_name),
                        isError = !componentsOnly && name.isNotEmpty() && !validBackupName(name))
                }
            }
            if (partitions !is BackupLayout.Ready) item("layout") {
                BackupLayoutStatus(partitions) { request++ }
            }
            operation?.let { current ->
                item("operation") { BackupOperation(current) }
            }
            if (exportingComponents) item("exporting") {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.xs))
            }
            if (slots.size > 1) item("slots") {
                Box(Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.m)) {
                    FlashChoices(slots, visibleSlot, { slot ->
                        stringResource(R.string.backup_slot, slot.removePrefix("_").uppercase())
                    }) { requestedSlot = it }
                }
            }
            if (visible.isNotEmpty()) item("partitions") {
                ToolSectionHeading(
                    stringResource(R.string.partitions),
                    Modifier.padding(horizontal = Space.gutter).padding(top = Space.s),
                ) {
                    TextButton(
                        onClick = {
                            if (allVisibleSelected) {
                                selection = ArrayList(selectedNames - visibleNames)
                                componentSelection = ArrayList(selectedComponentKeys - visibleComponentKeys)
                            } else {
                                selection = ArrayList(selectedNames + visibleNames)
                                componentSelection = ArrayList(selectedComponentKeys + visibleComponentKeys)
                            }
                        },
                        enabled = !busy && !created && !exportingComponents, shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(if (allVisibleSelected) R.string.backup_deselect_all else R.string.backup_select_all))
                    }
                }
            }
            itemsIndexed(visible, key = { _, part -> part.fullName }) { index, part ->
                val label = if (slots.size > 1 && part.name !in sharedNames) part.name else part.fullName
                BackupPartitionRow(
                    index, visible.size, label, Format.bytes(part.size),
                    checked = part.fullName in selectedNames, enabled = !busy && !created && !exportingComponents, cardStyle = true,
                    onCheckedChange = { checked ->
                        selection = ArrayList(if (checked) selectedNames + part.fullName else selectedNames - part.fullName)
                    },
                )
            }
            if (layout != null && (loadingComponents || visibleComponents.isNotEmpty())) {
                item("kernel-ramdisk-heading") {
                    ToolSectionHeading(
                        stringResource(R.string.backup_export_components),
                        Modifier.padding(horizontal = Space.gutter).padding(top = Space.l, bottom = Space.s),
                    )
                }
                if (loadingComponents && visibleComponents.isEmpty()) {
                    item("kernel-ramdisk-loading") {
                        ResolvedText(
                            "", waiting = true, placeholder = stringResource(R.string.backup_export_loading),
                            modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    itemsIndexed(visibleComponents, key = { _, c -> c.selectionKey() }) { index, component ->
                        val key = component.selectionKey()
                        val partLabel = if (slots.size > 1) component.partitionName else component.fullName
                        val kindLabel = stringResource(
                            when (component.kind) {
                                ComponentKind.KERNEL -> R.string.slot_section_kernel
                                ComponentKind.RAMDISK -> R.string.slot_section_ramdisk
                                ComponentKind.DTB -> R.string.slot_section_dtb
                            },
                        )
                        BackupPartitionRow(
                            index, visibleComponents.size,
                            "$partLabel · $kindLabel",
                            "${component.compression.label} · ${Format.bytes(component.size)}",
                            checked = key in selectedComponentKeys,
                            enabled = !busy && !created && !exportingComponents,
                            cardStyle = true,
                            icon = Icons.Rounded.Memory,
                            onCheckedChange = { checked ->
                                componentSelection = ArrayList(if (checked) selectedComponentKeys + key else selectedComponentKeys - key)
                            },
                        )
                    }
                }
            }
            if (all.isNotEmpty()) item("submit") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.m),
                    horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        ToolCount(
                            if (selectedComponents.isEmpty()) {
                                pluralStringResource(R.plurals.backup_selected_count, selected.size, selected.size)
                            } else {
                                pluralStringResource(R.plurals.backup_items_selected_count, totalSelectedCount, totalSelectedCount)
                            },
                        )
                        Text(Format.bytes(total), style = MaterialTheme.typography.titleMedium)
                    }
                    Button(
                        enabled = created || (!busy && !exportingComponents && when {
                            componentsOnly -> true
                            else -> validBackupName(nameField.text.toString()) && selected.isNotEmpty()
                        }),
                        onClick = {
                            when {
                                created -> nav.back()
                                componentsOnly -> launchComponentSaveAs(selectedComponents)
                                else -> {
                                    val title = nameField.text.toString().trim()
                                    submitted = startBackupOperation(createOperation, createLabel) { log ->
                                        graph.flasher.backupSet(
                                            title, selected, System.getProperty("os.version"), log,
                                            components = selectedComponents,
                                        )
                                    }
                                    if (!submitted) scope.launch { snackbar.showSnackbar(resources.getString(R.string.flash_busy)) }
                                }
                            }
                        },
                        shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.s),
                    ) {
                        when {
                            created -> Text(stringResource(R.string.done))
                            componentsOnly -> {
                                Icon(Icons.Rounded.FileDownload, null, Modifier.padding(end = Space.xs).size(18.dp))
                                Text(stringResource(R.string.backup_save_as))
                            }
                            else -> {
                                Icon(Icons.Rounded.Inventory2, null, Modifier.padding(end = Space.xs).size(18.dp))
                                Text(createLabel)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BackupPartitionRow(
    index: Int, count: Int, name: String, supporting: String,
    checked: Boolean, enabled: Boolean, cardStyle: Boolean = false,
    icon: ImageVector = Icons.Rounded.Storage,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val itemColors = if (cardStyle) ListItemDefaults.segmentedColors(
        containerColor = colors.surfaceContainer,
        selectedContainerColor = colors.secondaryContainer,
        selectedContentColor = colors.onSecondaryContainer,
        selectedLeadingContentColor = colors.onSecondaryContainer,
        selectedTrailingContentColor = colors.onSecondaryContainer,
    ) else ListItemDefaults.segmentedColors()
    SegmentedListItem(
        checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
        shapes = ListItemDefaults.segmentedShapes(index, count), colors = itemColors,
        modifier = Modifier.padding(horizontal = Space.gutter)
            .padding(bottom = if (index < count - 1) Space.segment else 0.dp)
            .semantics { role = Role.Checkbox },
        leadingContent = { Icon(icon, null, Modifier.size(20.dp)) },
        trailingContent = {
            Row(Modifier.widthIn(max = 152.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(supporting, style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.weight(1f, fill = false), maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (cardStyle) BackupCardCheckbox(checked, enabled)
                else Checkbox(checked, onCheckedChange = null, enabled = enabled)
            }
        },
        contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xs),
    ) { Text(name) }
}

@Composable
internal fun BackupCardCheckbox(checked: Boolean, enabled: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.size(22.dp).alpha(if (enabled) 1f else 0.38f),
        shape = MaterialTheme.shapes.small,
        color = if (checked) colors.primary else colors.surfaceContainerHigh,
        contentColor = colors.onPrimary,
        border = if (checked) null else BorderStroke(1.dp, colors.outline),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (checked) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun BackupOperation(op: FlashOps.Op, onDismiss: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val failed = op.ok == false
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.s),
        shape = MaterialTheme.shapes.large, color = if (failed) colors.errorContainer else colors.surfaceContainerHigh,
    ) {
        Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            ToolSectionHeading(if (op.running) op.title else stringResource(
                if (failed) R.string.backup_operation_failed else R.string.backup_operation_finished, op.title,
            )) {
                if (!op.running && onDismiss != null) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
                }
            }
            if (op.running) {
                val progress by op.log.progress.collectAsStateWithLifecycle()
                val lines by op.log.lines.collectAsStateWithLifecycle()
                if (progress != null) {
                    LinearWavyProgressIndicator(progress = { (progress ?: 0f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                } else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Text(lines.lastOrNull().orEmpty(), style = AppTheme.ext.monoSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else if (failed) {
                Text(op.message.orEmpty(), style = MaterialTheme.typography.bodySmall, color = colors.onErrorContainer)
            }
        }
    }
}
