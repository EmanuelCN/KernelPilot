package io.github.kernelpilot.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.KeyValue
import io.github.kernelpilot.ui.components.ResolvedText
import io.github.kernelpilot.flash.BackupMeta
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.FlashJournal
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.CenterEmptyListItem
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

class BackupsViewModel : ViewModel() {
    val flasher = graph.flasher
    val layout = MutableStateFlow<PartitionLayout?>(null)
    val loaded = MutableStateFlow(false)
    val libraryLoaded = MutableStateFlow(false)
    val backups = MutableStateFlow<List<Pair<File, BackupMeta>>>(emptyList())
    val legacy = MutableStateFlow<List<Pair<File, BackupMeta>>>(emptyList())
    val interrupted = MutableStateFlow<Pair<FlashJournal, Int?>?>(null)
    /** The running or last backup/restore; survives leaving the screen. */
    val op = graph.flashOps.current

    init {
        reload()
        // A finished operation changes the list.
        viewModelScope.launch { graph.flashOps.current.collect { if (it != null && !it.running) reload() } }
    }

    fun reload() = viewModelScope.launch {
        launch { layout.value = Partitions.discover(graph.priv); loaded.value = true }
        withContext(Dispatchers.IO) {
            backups.value = flasher.backups()
            legacy.value = flasher.legacyBackups()
            interrupted.value = if (graph.flashOps.current.value?.running == true) null else flasher.interrupted()
            libraryLoaded.value = true
        }
    }

    private fun start(kind: String, title: String, done: (String) -> Unit, ok: String, fail: (String?) -> String, block: suspend (FlashLog) -> Unit) {
        val started = graph.flashOps.launch(kind, title, block = block)
        if (!started) { done(graph.app.getString(R.string.flash_busy)); return }
        viewModelScope.launch {
            val end = graph.flashOps.current.first { it != null && !it.running }!!
            done(if (end.ok == true) ok else fail(end.message))
        }
    }

    fun backup(p: Partition, done: (String) -> Unit) = start("backup", graph.app.getString(R.string.backup), done,
        graph.app.getString(R.string.backup_done, p.fullName), { graph.app.getString(R.string.backup_failed, it) }) { log ->
        flasher.backup(p, System.getProperty("os.version"), log)
    }

    fun restore(dir: File, meta: BackupMeta, done: (String) -> Unit) {
        val l = layout.value ?: return
        start("restore", graph.app.getString(R.string.restore), done,
            graph.app.getString(R.string.restore_done, meta.partition + meta.slot), { graph.app.getString(R.string.restore_failed, it) }) { log ->
            flasher.restore(dir, meta, l, log)
        }
    }

    fun importLegacy(dir: File, meta: BackupMeta, done: (String) -> Unit) = viewModelScope.launch {
        val r = runCatching { flasher.importLegacy(dir, meta) }
        done(r.fold({ graph.app.getString(R.string.import_done, meta.id) }, { graph.app.getString(R.string.import_failed, it.message) }))
        reload()
    }

    fun verifyInterrupted(done: (String) -> Unit) = viewModelScope.launch {
        val (j, _) = interrupted.value ?: return@launch
        val ok = runCatching { flasher.verifyInterrupted(j) }.getOrDefault(false)
        if (ok) { flasher.dismissInterrupted(); interrupted.value = null }
        done(graph.app.getString(if (ok) R.string.verify_ok else R.string.verify_bad, j.partition))
    }

    fun dismissInterrupted() { flasher.dismissInterrupted(); interrupted.value = null }

    fun delete(dir: File) = viewModelScope.launch { withContext(Dispatchers.IO) { dir.deleteRecursively() }; reload() }
}

@Composable
fun BackupsScreen() {
    val vm: BackupsViewModel = viewModel()
    val layout by vm.layout.collectAsStateWithLifecycle()
    val loaded by vm.loaded.collectAsStateWithLifecycle()
    val libraryLoaded by vm.libraryLoaded.collectAsStateWithLifecycle()
    val backups by vm.backups.collectAsStateWithLifecycle()
    val legacy by vm.legacy.collectAsStateWithLifecycle()
    val interrupted by vm.interrupted.collectAsStateWithLifecycle()
    val op by vm.op.collectAsStateWithLifecycle()
    val busy = op?.running == true
    var importing by remember { mutableStateOf<Pair<File, BackupMeta>?>(null) }
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    var pickingPartition by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Pair<File, BackupMeta>?>(null) }
    var confirmBackup by remember { mutableStateOf<Partition?>(null) }
    var selected by remember { mutableStateOf<Pair<File, BackupMeta>?>(null) }
    var confirmRestore by remember { mutableStateOf<Pair<File, BackupMeta>?>(null) }
    var exporting by remember { mutableStateOf<Pair<File, BackupMeta>?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val e = exporting ?: return@rememberLauncherForActivityResult
        exporting = null
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { val stream = ctx.contentResolver.openOutputStream(uri) ?: error("Backup destination unavailable")
                stream.use { o -> vm.flasher.backupImage(e.first, e.second).inputStream().use { it.copyTo(o) } } }.isSuccess }
            snackbar.showSnackbar(res.getString(if (ok) R.string.saved else R.string.save_failed))
        }
    }
    fun say(m: String) { scope.launch { snackbar.showSnackbar(m) } }

    ScreenScaffold { pad ->
        val centerEmpty = libraryLoaded && backups.isEmpty() && legacy.isEmpty()
        LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = Space.s + pad.calculateBottomPadding()),
            verticalArrangement = if (centerEmpty) CenterEmptyListItem else Arrangement.Top) {
            item(key = "create") {
                val slot = layout?.activeSlot?.removePrefix("_")?.uppercase()?.takeIf { it.isNotEmpty() }
                Surface(Modifier.fillMaxWidth().padding(start = Space.gutter, end = Space.gutter, top = Space.m, bottom = Space.s),
                    color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            Icon(Icons.Rounded.Backup, null, Modifier.size(28.dp))
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.backup_create_title), style = MaterialTheme.typography.titleLargeEmphasized)
                                ResolvedText(
                                    if (slot == null) stringResource(R.string.backup_create_summary) else stringResource(R.string.backup_active_slot, slot),
                                    !loaded, placeholder = stringResource(R.string.backup_reading_partitions),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                        Button(onClick = { pickingPartition = true }, enabled = !busy && layout?.partitions?.isNotEmpty() == true) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.backup_create_action), Modifier.padding(start = Space.s))
                        }
                    }
                }
                if (loaded && layout == null) {
                    Notice(Icons.Rounded.Warning, stringResource(R.string.layout_unavailable), color = MaterialTheme.colorScheme.errorContainer)
                }
            }
            val running = op?.takeIf { it.running }
            if (running != null) item(key = "progress") {
                val progress by running.log.progress.collectAsStateWithLifecycle()
                val lines by running.log.lines.collectAsStateWithLifecycle()
                val scheme = MaterialTheme.motionScheme
                Column(Modifier.animateItem(fadeInSpec = scheme.defaultEffectsSpec(),
                    placementSpec = scheme.defaultSpatialSpec(), fadeOutSpec = scheme.fastEffectsSpec())) {
                    Text(running.title, Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
                        style = MaterialTheme.typography.titleSmallEmphasized)
                    val p = progress
                    // Real progress for reads and verification; an honest indeterminate bar while dd writes.
                    if (p != null) LinearWavyProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(Space.gutter))
                    else LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(Space.gutter))
                    lines.lastOrNull()?.let { Text(it, style = AppTheme.ext.monoSmall, modifier = Modifier.padding(horizontal = Space.gutter)) }
                }
            }
            interrupted?.let { (j, rc) ->
                item(key = "interrupted") {
                    Notice(Icons.Rounded.Warning, stringResource(R.string.flash_interrupted_text, j.partition, DateFormat.getDateTimeInstance().format(Date(j.started))) +
                        (rc?.let { "\n" + stringResource(R.string.flash_interrupted_rc, it) } ?: ""), color = MaterialTheme.colorScheme.errorContainer) {
                        Column {
                            TextButton(onClick = { vm.verifyInterrupted(::say) }, enabled = !busy) { Text(stringResource(R.string.verify_partition)) }
                            TextButton(onClick = { vm.dismissInterrupted() }) { Text(stringResource(R.string.dismiss)) }
                        }
                    }
                }
            }
            if (!centerEmpty) section(R.string.backups)
            if (!libraryLoaded) item { Loading(Modifier.size(96.dp)) }
            else if (backups.isEmpty()) item {
                EmptyState(Icons.Rounded.Inventory2, stringResource(R.string.no_backups),
                    modifier = Modifier.padding(vertical = Space.m))
            }
            itemsIndexed(backups, key = { _, b -> b.second.id }) { i, b ->
                val m = b.second
                Segment(i, backups.size, "${m.partition}${m.slot}", overline = DateFormat.getDateTimeInstance().format(Date(m.date)),
                    supporting = listOfNotNull(Format.bytes(m.size), m.kernel).joinToString(" · "),
                    leading = { Icon(Icons.Rounded.Inventory2, null, tint = MaterialTheme.colorScheme.primary) },
                    onClick = { selected = b })
            }
            if (legacy.isNotEmpty()) {
                section(R.string.legacy_backups)
                item { Notice(Icons.Rounded.Warning, stringResource(R.string.legacy_backups_note)) }
                itemsIndexed(legacy, key = { _, b -> "legacy_" + b.second.id }) { i, b ->
                    val m = b.second
                    Segment(i, legacy.size, "${m.partition}${m.slot}", overline = DateFormat.getDateTimeInstance().format(Date(m.date)),
                        supporting = "${m.size / 1_048_576} MiB · ${b.first.path}", onClick = { importing = b })
                }
            }
        }
    }
    val currentLayout = layout
    if (pickingPartition && currentLayout != null) {
        val groups = remember(currentLayout) {
            currentLayout.partitions.sortedWith(compareBy({ it.slot != currentLayout.activeSlot }, { it.name }, { it.slot }))
                .groupBy { it.slot == currentLayout.activeSlot || it.slot.isEmpty() }
        }
        AppSheet({ pickingPartition = false }) { close ->
            LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = Space.l)) {
                item("title") {
                    Text(stringResource(R.string.partitions_to_backup), Modifier.padding(horizontal = Space.xl, vertical = Space.m),
                        style = MaterialTheme.typography.headlineSmallEmphasized)
                }
                groups.forEach { (current, parts) ->
                    section(if (current) R.string.backup_current_partitions else R.string.backup_other_partitions)
                    itemsIndexed(parts, key = { _, partition -> partition.fullName }) { index, partition ->
                        Segment(index, parts.size, partition.fullName, supporting = Format.bytes(partition.size), enabled = !busy,
                            leading = { Icon(Icons.Rounded.Storage, null) },
                            onClick = { close { confirmBackup = partition } })
                    }
                }
            }
        }
    }
    importing?.let { b ->
        AppDialog(onDismissRequest = { importing = null }, icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(stringResource(R.string.import_backup_q)) },
            text = { Text(stringResource(R.string.import_backup_text, b.second.id)) },
            confirmButton = { Button(onClick = { importing = null; vm.importLegacy(b.first, b.second, ::say) }) { Text(stringResource(R.string.import_backup)) } },
            dismissButton = {
                Row {
                    TextButton(onClick = { importing = null; exporting = b; exporter.launch("${b.second.id}.img") }) { Text(stringResource(R.string.export)) }
                    TextButton(onClick = { importing = null; confirmDelete = b }) { Text(stringResource(R.string.delete)) }
                }
            })
    }
    confirmBackup?.let { p ->
        AppDialog(onDismissRequest = { confirmBackup = null }, title = { Text(stringResource(R.string.backup_partition_q, p.fullName)) },
            text = { Text(stringResource(R.string.backup_partition_text, p.path, p.size / 1_048_576)) },
            confirmButton = { Button(onClick = { confirmBackup = null; vm.backup(p, ::say) }) { Text(stringResource(R.string.backup)) } },
            dismissButton = { TextButton(onClick = { confirmBackup = null }) { Text(stringResource(R.string.cancel)) } })
    }
    selected?.let { b ->
        AppSheet({ selected = null }) { close ->
            val meta = b.second
            Column(Modifier.navigationBarsPadding().padding(horizontal = Space.xl).padding(bottom = Space.l)) {
                Text(stringResource(R.string.backup_partition_image), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
                Text("${meta.partition}${meta.slot}", style = MaterialTheme.typography.headlineSmallEmphasized)
                Spacer(Modifier.height(Space.m))
                KeyValue(stringResource(R.string.backup_date), DateFormat.getDateTimeInstance().format(Date(meta.date)))
                KeyValue(stringResource(R.string.backup_image_size), Format.bytes(meta.size))
                KeyValue("SHA-256", meta.sha256, valueMono = true)
                Spacer(Modifier.height(Space.m))
                Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Button(onClick = { close { confirmRestore = b } }, enabled = !busy) {
                        Icon(Icons.Rounded.Restore, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.restore), Modifier.padding(start = Space.xs))
                    }
                    OutlinedButton(onClick = { close { exporting = b; exporter.launch("${meta.id}.img") } }) {
                        Icon(Icons.Rounded.IosShare, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.export), Modifier.padding(start = Space.xs))
                    }
                }
                TextButton(onClick = { close { confirmDelete = b } }, enabled = !busy) {
                    Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.delete), Modifier.padding(start = Space.xs), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
    confirmDelete?.let { b ->
        AppDialog(onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.backup_delete_q, b.second.partition + b.second.slot)) },
            text = { Text(DateFormat.getDateTimeInstance().format(Date(b.second.date))) },
            confirmButton = { Button(onClick = { confirmDelete = null; vm.delete(b.first) }, enabled = !busy) {
                Text(stringResource(R.string.delete))
            } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) } })
    }
    confirmRestore?.let { b ->
        val target = layout?.find(b.second.partition, b.second.slot)
        AppDialog(onDismissRequest = { confirmRestore = null }, icon = { Icon(Icons.Rounded.Warning, null) },
            title = { Text(stringResource(R.string.restore_q)) },
            text = { Text(if (target == null) stringResource(R.string.restore_no_target) else stringResource(R.string.restore_text, b.second.id, target.fullName, target.path)) },
            confirmButton = { if (target != null) Button(onClick = { confirmRestore = null; vm.restore(b.first, b.second, ::say) }) { Text(stringResource(R.string.restore)) } },
            dismissButton = { TextButton(onClick = { confirmRestore = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
