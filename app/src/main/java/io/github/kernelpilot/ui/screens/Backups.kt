package io.github.kernelpilot.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.flash.BackupMeta
import io.github.kernelpilot.flash.BackupSet
import io.github.kernelpilot.flash.ComponentKind
import io.github.kernelpilot.flash.CompressionFormat
import io.github.kernelpilot.flash.ExportableComponent
import io.github.kernelpilot.flash.FlashException
import io.github.kernelpilot.flash.FlashJournal
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.flash.SavedBackup
import io.github.kernelpilot.flash.SlotImageInspector
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.CenterEmptyListItem
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.CreateBackup
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

internal data class BackupLibrary(
    val saved: List<SavedBackup>,
    val legacy: List<SavedBackup>,
    val interrupted: Pair<FlashJournal, Int?>?,
)

internal class BackupsViewModel : ViewModel() {
    val flasher = graph.flasher
    val library = MutableStateFlow<BackupLibrary?>(null)
    val partitions = MutableStateFlow<BackupLayout>(BackupLayout.Loading)
    val op = graph.flashOps.current
    val editing = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            op.collectLatest { current -> if (current?.running != true) reload() }
        }
        refreshPartitions()
    }

    fun refreshPartitions() = viewModelScope.launch {
        partitions.value = BackupLayout.Loading
        partitions.value = discoverBackupLayout()
    }

    private suspend fun reload() {
        library.value = withContext(Dispatchers.IO) {
            BackupLibrary(
                flasher.backupSets(),
                flasher.legacyBackups().map { (folder, meta) -> SavedBackup(folder, BackupSet.fromImage(meta)) },
                flasher.interrupted(),
            )
        }
    }

    fun restore(backup: SavedBackup, selected: List<Pair<BackupMeta, Partition>>) =
        startBackupOperation("restore", graph.app.getString(R.string.restore)) { log ->
            val layout = Partitions.discover(graph.priv) ?: throw FlashException(graph.app.getString(R.string.layout_unavailable))
            if (selected.any { (image, target) -> layout.find(image.partition, image.slot) != target }) {
                throw FlashException(graph.app.getString(R.string.backup_layout_changed))
            }
            flasher.restoreSet(backup.dir, selected.map { it.first }, layout, log)
        }

    fun verify(backup: SavedBackup) = startBackupOperation("verify", graph.app.getString(R.string.backup_verify)) { log ->
        for (image in backup.set.images) {
            log.add("${image.partition}${image.slot}")
            flasher.verifyImage(backup.dir, image)
        }
        for (component in backup.set.components) {
            log.add(component.filename)
            val file = flasher.backupComponentFile(backup.dir, component)
            if (!file.isFile || file.length() != component.size || flasher.fileSha256(file) != component.sha256) {
                throw FlashException("Backup file is corrupted (size or SHA-256 mismatch)")
            }
        }
    }

    fun importLegacy(backup: SavedBackup) =
        startBackupOperation("import", graph.app.getString(R.string.import_backup)) {
            flasher.importLegacy(backup.dir, backup.set.images.single())
        }

    fun rename(backup: SavedBackup, name: String, onError: (String) -> Unit) = edit(onError) {
        backup.set.copy(name = name).writeTo(backup.dir)
    }

    fun delete(backup: SavedBackup, onError: (String) -> Unit) = edit(onError) {
        check(backup.dir.deleteRecursively()) { graph.app.getString(R.string.backup_delete_failed) }
    }

    fun deleteMany(backups: List<SavedBackup>, onError: (String) -> Unit) = edit(onError) {
        val failed = backups.count { !it.dir.deleteRecursively() }
        check(failed == 0) { graph.app.getString(R.string.backup_delete_failed) }
    }

    fun verifyInterrupted(journal: FlashJournal) =
        startBackupOperation("verify-interrupted", graph.app.getString(R.string.verify_partition)) {
            if (!flasher.verifyInterrupted(journal)) {
                throw FlashException(graph.app.getString(R.string.verify_bad, journal.partition))
            }
            withContext(Dispatchers.IO) { flasher.dismissInterrupted(journal) }
        }

    fun dismissInterrupted(journal: FlashJournal) = edit({}) { flasher.dismissInterrupted(journal) }

    private fun edit(onError: (String) -> Unit, block: () -> Unit) {
        if (editing.value || op.value?.running == true) return
        editing.value = true
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { block() } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { onError(e.message ?: graph.app.getString(R.string.save_failed)) }
            finally {
                editing.value = false
                reload()
            }
        }
    }
}

private enum class BackupSort(val label: Int, val order: Comparator<SavedBackup>) {
    NEWEST(R.string.backup_sort_newest, compareByDescending({ it.set.date })),
    OLDEST(R.string.backup_sort_oldest, compareBy({ it.set.date })),
    NAME(R.string.backup_sort_name, compareBy({ it.set.name.lowercase() }, { -it.set.date })),
    SIZE(R.string.backup_sort_size, compareByDescending<SavedBackup> { it.size }.thenByDescending { it.set.date }),
}

@Composable
fun BackupsScreen() {
    val vm: BackupsViewModel = viewModel()
    val library by vm.library.collectAsStateWithLifecycle()
    val partitions by vm.partitions.collectAsStateWithLifecycle()
    val op by vm.op.collectAsStateWithLifecycle()
    val editing by vm.editing.collectAsStateWithLifecycle()
    val busy = op?.running == true || editing
    val layout = (partitions as? BackupLayout.Ready)?.layout
    val context = LocalContext.current
    val resources = LocalResources.current
    val navigate = LocalNavigate.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    val date = remember(resources.configuration.locales) { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    var sort by rememberSaveable { mutableStateOf(BackupSort.NEWEST) }
    val saved = remember(library?.saved, sort) { library?.saved.orEmpty().sortedWith(sort.order) }
    val legacy = library?.legacy.orEmpty()
    val storage = remember(saved) { saved.sumOf { it.size } }
    var details by remember { mutableStateOf<SavedBackup?>(null) }
    var restoring by remember { mutableStateOf<SavedBackup?>(null) }
    var confirming by remember { mutableStateOf<Pair<SavedBackup, List<Pair<BackupMeta, Partition>>>?>(null) }
    var renaming by remember { mutableStateOf<SavedBackup?>(null) }
    var deleting by remember { mutableStateOf<SavedBackup?>(null) }
    var deletingMany by remember { mutableStateOf<List<SavedBackup>?>(null) }
    var importing by remember { mutableStateOf<SavedBackup?>(null) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingComponent by remember { mutableStateOf<ExportableComponent?>(null) }
    var exportingComponent by remember { mutableStateOf(false) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    val selectedSet = remember(selectedIds) { selectedIds.toSet() }
    val selectedBackups = remember(saved, selectedSet) { saved.filter { it.dir.name in selectedSet } }
    val allSavedSelected = saved.isNotEmpty() && selectedBackups.size == saved.size

    LaunchedEffect(saved) {
        val existing = saved.mapTo(mutableSetOf()) { it.dir.name }
        val filtered = selectedIds.filter { it in existing }
        if (filtered.size != selectedIds.size) selectedIds = ArrayList(filtered)
        if (saved.isEmpty() && selecting) {
            selecting = false
            selectedIds = arrayListOf()
        }
    }
    BackHandler(enabled = selecting) {
        selecting = false
        selectedIds = arrayListOf()
    }

    fun say(message: String) { scope.launch { snackbar.showSnackbar(message) } }
    fun busyMessage() = say(resources.getString(R.string.flash_busy))
    val exportComponentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val component = pendingComponent
        pendingComponent = null
        if (uri != null && component != null) {
            exportingComponent = true
            scope.launch {
                val ok = try {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val out = context.contentResolver.openOutputStream(uri)
                                ?: error(resources.getString(R.string.save_failed))
                            out.use { SlotImageInspector.exportComponent(component, it) }
                        }.isSuccess
                    }
                } finally {
                    exportingComponent = false
                }
                say(resources.getString(if (ok) R.string.saved else R.string.save_failed))
            }
        }
    }
    fun startExportComponent(component: ExportableComponent) {
        if (exportingComponent) {
            busyMessage()
            return
        }
        pendingComponent = component
        exportComponentLauncher.launch(component.suggestedFilename)
    }
    val exportResult: (android.net.Uri?) -> Unit = { uri ->
        val path = exporting
        exporting = null
        if (uri != null && path != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val backup = vm.flasher.backupSets().firstOrNull { it.dir.path == path }
                            ?: vm.flasher.legacyBackups().firstOrNull { it.first.path == path }?.let { (folder, meta) ->
                                SavedBackup(folder, BackupSet.fromImage(meta))
                            } ?: error(resources.getString(R.string.save_failed))
                        val out = context.contentResolver.openOutputStream(uri) ?: error(resources.getString(R.string.save_failed))
                        out.use { backup.set.export(backup.dir, vm.flasher, it) }
                    }.isSuccess
                }
                say(resources.getString(if (ok) R.string.saved else R.string.save_failed))
            }
        }
    }
    val exportImage = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream"), exportResult)
    val exportArchive = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip"), exportResult)
    fun export(backup: SavedBackup) {
        exporting = backup.dir.path
        val name = backup.set.name.replace('/', '_').replace('\\', '_')
        if (backup.set.images.size == 1 && backup.set.components.isEmpty()) exportImage.launch("$name.img") else exportArchive.launch("$name.zip")
    }

    SubmenuScaffold { pad ->
        LazyColumn(
            Modifier.fillMaxSize(),
            verticalArrangement = if (saved.isEmpty() && legacy.isEmpty()) CenterEmptyListItem else Arrangement.Top,
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.m, bottom = pad.calculateBottomPadding() + Space.l),
        ) {
            item("heading") {
                SubmenuHeading(stringResource(R.string.partition_backups), context = activeSlotLabel(layout))
                if (selecting) {
                    Row(
                        modifier = Modifier.padding(horizontal = Space.gutter),
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = { if (busy) busyMessage() else deletingMany = selectedBackups },
                            enabled = selectedBackups.isNotEmpty() && !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp))
                            Text(
                                stringResource(R.string.backup_delete_selected, selectedBackups.size),
                                Modifier.padding(start = Space.xs),
                            )
                        }
                        TextButton(
                            onClick = {
                                selecting = false
                                selectedIds = arrayListOf()
                            },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text(stringResource(R.string.cancel)) }
                    }
                } else {
                    FilledTonalButton(
                        onClick = { navigate(CreateBackup) }, enabled = layout?.partitions?.isNotEmpty() == true && !busy,
                        modifier = Modifier.padding(horizontal = Space.gutter), shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.backup_create_action), Modifier.padding(start = Space.xs))
                    }
                }
            }
            if (partitions !is BackupLayout.Ready) item("partitions") {
                BackupLayoutStatus(partitions) { vm.refreshPartitions() }
            }
            op?.takeIf { it.running || it.kind.startsWith(backupOperationPrefix) }?.let { operation ->
                item("operation") { BackupOperation(operation, onDismiss = { graph.flashOps.acknowledge() }) }
            }
            library?.interrupted?.takeIf { op?.running != true }?.let { (journal, rc) ->
                item("interrupted") {
                    Notice(
                        Icons.Rounded.Warning,
                        stringResource(R.string.flash_interrupted_text, journal.partition, date.format(Date(journal.started))) +
                            (rc?.let { "\n" + stringResource(R.string.flash_interrupted_rc, it) } ?: ""),
                        color = MaterialTheme.colorScheme.errorContainer,
                    ) {
                        FlowRow {
                            TextButton(onClick = { if (!vm.verifyInterrupted(journal)) busyMessage() }, enabled = !busy) {
                                Text(stringResource(R.string.verify_partition))
                            }
                            TextButton(onClick = { vm.dismissInterrupted(journal) }, enabled = !busy) { Text(stringResource(R.string.dismiss)) }
                        }
                    }
                }
            }
            if (library == null) item("loading") { Loading() }
            else if (saved.isEmpty() && legacy.isEmpty()) item("empty") {
                EmptyState(Icons.Rounded.Inventory2, stringResource(R.string.no_backups), compact = true)
            }
            if (saved.isNotEmpty()) {
                item("summary") { BackupSummary(saved.size, storage) }
                item("saved-heading") {
                    ToolSectionHeading(
                        if (selecting) pluralStringResource(R.plurals.backup_selected_backups, selectedBackups.size, selectedBackups.size)
                        else stringResource(R.string.saved_backups),
                        Modifier.padding(horizontal = Space.gutter).padding(top = Space.s),
                    ) {
                        if (selecting) {
                            TextButton(
                                onClick = {
                                    selectedIds = if (allSavedSelected) arrayListOf()
                                    else ArrayList(saved.map { it.dir.name })
                                },
                                enabled = !busy,
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(if (allSavedSelected) R.string.backup_deselect_all else R.string.backup_select_all))
                            }
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        selecting = true
                                        selectedIds = arrayListOf()
                                    },
                                    enabled = !busy,
                                    shapes = ButtonDefaults.shapes(),
                                    contentPadding = PaddingValues(horizontal = Space.xs),
                                ) {
                                    Text(stringResource(R.string.backup_select), style = MaterialTheme.typography.labelMedium)
                                }
                                BackupSortControl(sort) { sort = it }
                            }
                        }
                    }
                }
                itemsIndexed(saved, key = { _, backup -> backup.dir.name }) { index, backup ->
                    val checked = backup.dir.name in selectedSet
                    fun toggleBackup() {
                        selectedIds = ArrayList(if (checked) selectedSet - backup.dir.name else selectedSet + backup.dir.name)
                    }
                    BackupRow(
                        index, saved.size, backup, date.format(Date(backup.set.date)), busy || layout == null,
                        Modifier.animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec()),
                        selecting = selecting,
                        checked = checked,
                        onDetails = { if (selecting) toggleBackup() else details = backup },
                        onLongPress = {
                            if (!selecting && !busy) {
                                selecting = true
                                selectedIds = arrayListOf(backup.dir.name)
                            }
                        },
                        onRestore = { restoring = backup },
                        overflow = {
                            ToolOverflow(
                                R.string.tool_rename to { if (busy) busyMessage() else renaming = backup },
                                R.string.export to { export(backup) },
                                R.string.backup_verify to { if (busy || !vm.verify(backup)) busyMessage() },
                                R.string.delete to { if (busy) busyMessage() else deleting = backup },
                                label = R.string.backup_actions,
                            )
                        },
                    )
                }
            }
            if (legacy.isNotEmpty()) {
                section(R.string.legacy_backups)
                item { Notice(Icons.Rounded.Warning, stringResource(R.string.legacy_backups_note)) }
                itemsIndexed(legacy, key = { _, backup -> backup.dir.path }) { index, backup ->
                    Segment(index, legacy.size, backup.set.name, supporting = Format.bytes(backup.size),
                        onClick = { importing = backup })
                }
            }
        }
    }

    details?.let { backup ->
        BackupDetails(
            backup = backup,
            flasher = vm.flasher,
            date = date,
            canRestore = !busy && layout != null,
            exportingComponent = exportingComponent,
            onExportComponent = ::startExportComponent,
            onDismiss = { details = null },
        ) {
            details = null
            restoring = backup
        }
    }
    restoring?.let { backup ->
        RestoreSelection(backup, layout, busy, onDismiss = { restoring = null }) { selected ->
            restoring = null
            confirming = backup to selected
        }
    }
    confirming?.let { (backup, selected) ->
        AppDialog(
            onDismissRequest = { confirming = null }, icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(stringResource(R.string.restore_q)) },
            text = {
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(stringResource(R.string.backup_restore_warning, backup.set.name))
                    selected.forEach { (_, target) ->
                        Text("${target.fullName} · ${target.path}", style = AppTheme.ext.monoSmall)
                    }
                }
            },
            confirmButton = {
                Button(enabled = !busy, onClick = {
                    confirming = null
                    if (!vm.restore(backup, selected)) busyMessage()
                }) { Text(stringResource(R.string.restore)) }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    renaming?.let { backup ->
        val nameField = rememberSaveable(backup.dir.name, saver = TextFieldState.Saver) {
            TextFieldState(backup.set.name)
        }
        val name = nameField.text.toString()
        AppDialog(
            onDismissRequest = { renaming = null }, title = { Text(stringResource(R.string.tool_rename)) },
            text = { ToolNameField(nameField, stringResource(R.string.backup_name)) },
            confirmButton = {
                Button(enabled = !busy && validBackupName(name) && name.trim() != backup.set.name, onClick = {
                    vm.rename(backup, name.trim(), ::say)
                    renaming = null
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { backup ->
        AppDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.backup_delete_title, backup.set.name)) },
            text = { Text(date.format(Date(backup.set.date))) },
            confirmButton = {
                Button(enabled = !busy, onClick = { vm.delete(backup, ::say); deleting = null }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deletingMany?.let { targets ->
        val totalBytes = remember(targets) { targets.sumOf { it.size } }
        AppDialog(
            onDismissRequest = { deletingMany = null },
            icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(pluralStringResource(R.plurals.backup_delete_many_title, targets.size, targets.size)) },
            text = { Text(stringResource(R.string.backup_delete_many_text, Format.bytes(totalBytes))) },
            confirmButton = {
                Button(
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        vm.deleteMany(targets, ::say)
                        deletingMany = null
                        selecting = false
                        selectedIds = arrayListOf()
                    },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deletingMany = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    importing?.let { backup ->
        AppDialog(
            onDismissRequest = { importing = null }, icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(stringResource(R.string.import_backup_q)) },
            text = { Text(stringResource(R.string.import_backup_text, backup.set.id)) },
            confirmButton = {
                Button(enabled = !busy, onClick = { importing = null; if (!vm.importLegacy(backup)) busyMessage() }) {
                    Text(stringResource(R.string.import_backup))
                }
            },
            dismissButton = {
                FlowRow {
                    TextButton(onClick = { importing = null; export(backup) }) { Text(stringResource(R.string.export)) }
                    TextButton(enabled = !busy, onClick = { importing = null; deleting = backup }) { Text(stringResource(R.string.delete)) }
                }
            },
        )
    }
}

@Composable
private fun BackupSummary(count: Int, bytes: Long) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.m),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(Modifier.padding(Space.m), horizontalArrangement = Arrangement.spacedBy(Space.l)) {
            Column(Modifier.weight(1f)) {
                ToolCount(stringResource(R.string.backup_total_count))
                Text(count.toString(), style = MaterialTheme.typography.titleLarge)
            }
            Column(Modifier.weight(1f)) {
                ToolCount(stringResource(R.string.backup_storage_used))
                Text(Format.bytes(bytes), style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
private fun BackupSortControl(sort: BackupSort, onSort: (BackupSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, shapes = ButtonDefaults.shapes(),
            contentPadding = PaddingValues(horizontal = Space.xs)) {
            Text(stringResource(sort.label), style = MaterialTheme.typography.labelMedium)
            Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            BackupSort.entries.forEach { order ->
                DropdownMenuItem(text = { Text(stringResource(order.label)) }, onClick = { open = false; onSort(order) })
            }
        }
    }
}

@Composable
private fun BackupRow(
    index: Int, count: Int, backup: SavedBackup, date: String, restoreDisabled: Boolean, modifier: Modifier,
    selecting: Boolean, checked: Boolean,
    onDetails: () -> Unit, onLongPress: () -> Unit, onRestore: () -> Unit, overflow: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val slot = backup.slots.takeIf { it.isNotEmpty() }?.let { slots ->
        stringResource(if (slots.size == 1) R.string.backup_slot else R.string.backup_slots, slots.joinToString("/") { it.removePrefix("_").uppercase() })
    }
    Segment(
        index, count, backup.set.name, modifier,
        onClick = onDetails,
        onLongClick = if (selecting) null else onLongPress,
        containerColor = if (selecting && checked) colors.secondaryContainer else colors.surfaceContainer,
        headlineContent = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Surface(shape = MaterialTheme.shapes.medium, color = colors.secondaryContainer) {
                        Icon(Icons.Rounded.Inventory2, null, Modifier.padding(Space.s).size(18.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(backup.set.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(date, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    if (selecting) {
                        BackupCardCheckbox(checked = checked, enabled = true)
                    } else {
                        overflow()
                    }
                }
                Text(backup.partitions, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(listOfNotNull(slot, Format.bytes(backup.size)).joinToString(" · "), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    if (!selecting && backup.set.images.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = onRestore, enabled = !restoreDisabled, shapes = ButtonDefaults.shapes(),
                            contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xs),
                        ) {
                            Icon(Icons.Rounded.Restore, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.restore), Modifier.padding(start = Space.xs))
                        }
                    }
                }
            }
        },
    )
}

private fun ComponentKind.saveLabel() = when (this) {
    ComponentKind.KERNEL -> R.string.backup_save_kernel_as
    ComponentKind.RAMDISK -> R.string.backup_save_ramdisk_as
    ComponentKind.DTB -> R.string.backup_save_dtb_as
}

@Composable
private fun BackupDetails(
    backup: SavedBackup,
    flasher: io.github.kernelpilot.flash.Flasher,
    date: DateFormat,
    canRestore: Boolean,
    exportingComponent: Boolean,
    onExportComponent: (ExportableComponent) -> Unit,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
) {
    AppSheet(onDismiss) { close ->
        LazyColumn(contentPadding = PaddingValues(bottom = Space.l), modifier = Modifier.navigationBarsPadding()) {
            item {
                Column(Modifier.padding(horizontal = Space.gutter, vertical = Space.s)) {
                    Text(backup.set.name, style = MaterialTheme.typography.headlineSmall)
                    ToolCount(date.format(Date(backup.set.date)))
                }
            }
            itemsIndexed(backup.set.images, key = { _, image -> image.partition + image.slot }) { index, image ->
                val fullName = image.partition + image.slot
                val exportables by produceState<List<ExportableComponent>>(emptyList(), backup.dir.path, fullName) {
                    val file = runCatching { flasher.backupImage(backup.dir, image) }.getOrNull()
                    value = if (file != null) {
                        SlotImageInspector.discoverFileExportables(file, image.partition, fullName)
                    } else emptyList()
                }
                Segment(
                    index, backup.set.images.size, fullName,
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                            ToolCount(Format.bytes(image.size))
                            if (image.date != backup.set.date) ToolCount(date.format(Date(image.date)))
                            Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                            SelectionContainer { Text(image.sha256, style = AppTheme.ext.monoSmall) }
                            image.device?.takeIf { it.isNotBlank() }?.let { ToolCount(it) }
                            image.kernel?.let { ToolCount(it) }
                            image.headerVersion?.let { ToolCount(stringResource(R.string.backup_header_version, it)) }
                            if (exportables.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                                    modifier = Modifier.padding(top = Space.xs),
                                ) {
                                    exportables.forEach { component ->
                                        FilledTonalButton(
                                            onClick = { onExportComponent(component) },
                                            enabled = !exportingComponent,
                                            shapes = ButtonDefaults.shapes(),
                                            contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xs),
                                        ) {
                                            Icon(Icons.Rounded.FileDownload, null, Modifier.size(16.dp))
                                            Text(
                                                stringResource(component.kind.saveLabel()),
                                                Modifier.padding(start = Space.xs),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                )
            }
            if (backup.set.components.isNotEmpty()) {
                item("saved-components-heading") {
                    ToolSectionHeading(
                        stringResource(R.string.backup_export_components),
                        Modifier.padding(horizontal = Space.gutter).padding(top = Space.l, bottom = Space.s),
                    )
                }
                itemsIndexed(backup.set.components, key = { _, c -> "comp-${c.filename}" }) { index, component ->
                    val file = remember(backup.dir.path, component.filename) {
                        runCatching { flasher.backupComponentFile(backup.dir, component) }.getOrNull()
                    }
                    val kind = ComponentKind.entries.firstOrNull { it.name.equals(component.kind, ignoreCase = true) }
                        ?: return@itemsIndexed
                    val compression = CompressionFormat.entries.firstOrNull { it.label == component.compression }
                        ?: CompressionFormat.NONE
                    val exportable = file?.takeIf { it.isFile }?.let {
                        ExportableComponent(
                            partitionName = component.partition,
                            fullName = component.partition + component.slot,
                            kind = kind,
                            offset = 0L,
                            size = component.size,
                            compression = compression,
                            file = it,
                        )
                    }
                    Segment(
                        index, backup.set.components.size, component.filename,
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                                ToolCount("${component.compression} · ${Format.bytes(component.size)}")
                                Text("SHA-256", style = MaterialTheme.typography.labelMedium)
                                SelectionContainer { Text(component.sha256, style = AppTheme.ext.monoSmall) }
                                exportable?.let { item ->
                                    FilledTonalButton(
                                        onClick = { onExportComponent(item) },
                                        enabled = !exportingComponent,
                                        shapes = ButtonDefaults.shapes(),
                                        contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xs),
                                        modifier = Modifier.padding(top = Space.xs),
                                    ) {
                                        Icon(Icons.Rounded.FileDownload, null, Modifier.size(16.dp))
                                        Text(
                                            stringResource(kind.saveLabel()),
                                            Modifier.padding(start = Space.xs),
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
            if (backup.set.images.isNotEmpty()) {
                item {
                    FilledTonalButton(
                        onClick = { close(onRestore) }, enabled = canRestore,
                        modifier = Modifier.padding(horizontal = Space.gutter).padding(top = Space.s), shapes = ButtonDefaults.shapes(),
                    ) { Text(stringResource(R.string.restore)) }
                }
            }
        }
    }
}

@Composable
private fun RestoreSelection(
    backup: SavedBackup, layout: PartitionLayout?, busy: Boolean, onDismiss: () -> Unit,
    onContinue: (List<Pair<BackupMeta, Partition>>) -> Unit,
) {
    val targets = remember(backup, layout) {
        backup.set.images.map { image ->
            val target = layout?.find(image.partition, image.slot)
            val usable = image.partition !in Partitions.BACKUP_ONLY && target?.size == image.size
            image to target?.takeIf { usable }
        }
    }
    var selection by rememberSaveable(backup.dir.name) { mutableStateOf<List<String>>(arrayListOf()) }
    val selected = targets.mapNotNull { (image, target) -> target?.takeIf { it.fullName in selection }?.let { image to it } }
    AppSheet(onDismiss) { close ->
        LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PaddingValues(bottom = Space.l)) {
            item {
                SubmenuHeading(stringResource(R.string.restore_partitions))
                Text(backup.set.name, Modifier.padding(horizontal = Space.gutter).padding(bottom = Space.s), style = MaterialTheme.typography.bodyMedium)
            }
            itemsIndexed(targets, key = { _, item -> item.first.partition + item.first.slot }) { index, (image, target) ->
                val name = image.partition + image.slot
                val supporting = when {
                    image.partition in Partitions.BACKUP_ONLY -> stringResource(R.string.backup_only_partition)
                    target == null -> stringResource(R.string.backup_target_unavailable)
                    else -> Format.bytes(image.size)
                }
                BackupPartitionRow(
                    index, targets.size, name, supporting, checked = name in selection,
                    enabled = target != null && !busy,
                    onCheckedChange = { checked ->
                        selection = ArrayList(if (checked) selection + name else selection - name)
                    },
                )
            }
            item {
                Button(
                    onClick = { close { onContinue(selected) } }, enabled = selected.isNotEmpty() && !busy,
                    modifier = Modifier.padding(horizontal = Space.gutter).padding(top = Space.m), shapes = ButtonDefaults.shapes(),
                ) { Text(stringResource(R.string.backup_review_restore)) }
            }
        }
    }
}
