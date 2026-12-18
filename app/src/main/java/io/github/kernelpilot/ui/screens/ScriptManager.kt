package io.github.kernelpilot.ui.screens

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.graph
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.data.ScriptTileConfig
import io.github.kernelpilot.scripts.requestScriptTile
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.nav.ScriptEditor
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.RevealSearchPosition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
private fun ScriptRunButton(
    running: Boolean,
    canRun: Boolean,
    applyOnBoot: Boolean,
    onApplyOnBoot: (Boolean) -> Unit,
    onRun: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    SplitButtonLayout(
        leadingButton = {
            SplitButtonDefaults.TonalLeadingButton(
                onClick = onRun,
                enabled = canRun,
                modifier = Modifier.width(48.dp),
                contentPadding = PaddingValues(0.dp),
            ) {
                Crossfade(running, animationSpec = motion.fastEffectsSpec()) {
                    if (it) {
                        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                            CircularWavyProgressIndicator(Modifier.size(18.dp))
                        }
                    } else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.run))
                }
            }
        },
        trailingButton = {
            SplitButtonDefaults.TonalTrailingButton(
                checked = applyOnBoot,
                onCheckedChange = onApplyOnBoot,
                modifier = Modifier.width(48.dp),
                colors = if (applyOnBoot) ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.primary,
                    contentColor = colors.onPrimary,
                ) else ButtonDefaults.filledTonalButtonColors(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Icon(Icons.Rounded.RestartAlt, stringResource(R.string.apply_on_boot))
            }
        },
    )
}

@Composable
fun ScriptsScreen() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val navigate = LocalNavigate.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val scripts = graph.scripts
    val revision by scripts.revision.collectAsStateWithLifecycle()
    var legacyRevision by remember { mutableIntStateOf(0) }
    val library by produceState<Pair<List<File>, List<File>>?>(null, revision, legacyRevision) {
        value = withContext(Dispatchers.IO) { scripts.list() to scripts.legacy() }
    }
    val files = library?.first.orEmpty()
    val legacy = library?.second.orEmpty()
    val filenames = remember(files) { files.map { it.name } }
    val tiles by graph.tiles.state.collectAsStateWithLifecycle()
    val configured = remember(tiles) { tiles.migrated().configured }
    val tileItems = remember(configured) { configured.entries.sortedBy { it.key } }
    val available = remember(filenames) { filenames.toSet() }
    val grid = rememberLazyGridState()
    when (LocalSearchLanding.current?.anchor) {
        "actions" -> RevealSearchPosition(0) { grid.scrollToItem(it) }
        "shortcuts" -> RevealSearchPosition(if (library == null) -1 else 2 + files.size.coerceAtLeast(1)) {
            grid.scrollToItem(it)
        }
    }
    val motion = MaterialTheme.motionScheme
    var reviewing by remember { mutableStateOf<Pair<File, String>?>(null) }
    var tileSlot by rememberSaveable { mutableStateOf<Int?>(null) }
    var newTileScript by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingTile by rememberSaveable { mutableStateOf<Int?>(null) }
    var output by remember { mutableStateOf<Pair<String, ShellResult>?>(null) }
    var running by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<File?>(null) }
    var deleting by remember { mutableStateOf<File?>(null) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }

    fun <T> perform(success: suspend (T) -> Unit = {}, action: suspend () -> T) {
        scope.launch {
            try { success(action()) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { snackbar.showSnackbar(e.message ?: resources.getString(R.string.save_failed)) }
        }
    }

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    fun createTile(script: String?) {
        when {
            files.isEmpty() -> message(resources.getString(R.string.script_tile_needs_script))
            configured.size >= QuickTiles.CAPACITY -> message(resources.getString(R.string.script_tiles_full))
            else -> newTileScript = script ?: files.first().name
        }
    }

    fun requestAdd(slot: Int, tile: ScriptTileConfig) {
        if (tile.reviewRequired || !tile.filenames.all { it in available }) tileSlot = slot
        else requestScriptTile(context, slot, tile, ::message)
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        perform({ name -> snackbar.showSnackbar(resources.getString(R.string.script_imported, name)) }) {
            withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "script.sh"
                val stream = resolver.openInputStream(uri) ?: error(resources.getString(R.string.script_missing))
                stream.use { scripts.import(name, it).name }
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-shellscript")) { uri ->
        val filename = exporting
        exporting = null
        if (uri != null && filename != null) perform({ snackbar.showSnackbar(resources.getString(R.string.saved)) }) {
            withContext(Dispatchers.IO) {
                val stream = context.contentResolver.openOutputStream(uri) ?: error(resources.getString(R.string.save_failed))
                stream.use { scripts.export(File(filename), it) }
            }
        }
    }

    SubmenuScaffold { pad ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            state = grid,
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.m, bottom = pad.calculateBottomPadding() + Space.l),
        ) {
            item("actions", span = { GridItemSpan(maxLineSpan) }, contentType = "actions") {
                Column {
                    SubmenuHeading(stringResource(R.string.scripts))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        Button(
                            onClick = { navigate(ScriptEditor(null)) }, modifier = Modifier.weight(1f),
                            shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.s),
                        ) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.new_script), Modifier.padding(start = Space.xs))
                        }
                        FilledTonalButton(
                            onClick = { importer.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f),
                            shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.s),
                        ) {
                            Icon(Icons.Rounded.UploadFile, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.import_script), Modifier.padding(start = Space.xs))
                        }
                    }
                }
            }
            item("scripts-heading", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                ToolSectionHeading(
                    stringResource(R.string.your_scripts),
                    Modifier.padding(horizontal = Space.gutter).padding(top = Space.l, bottom = Space.s),
                ) {
                    if (library != null) ToolCount(pluralStringResource(R.plurals.script_count, files.size, files.size))
                }
            }
            if (library == null) item("loading", span = { GridItemSpan(maxLineSpan) }, contentType = "loading") {
                Loading(Modifier.size(64.dp))
            } else if (files.isEmpty()) item("empty", span = { GridItemSpan(maxLineSpan) }, contentType = "empty") {
                EmptyState(Icons.Rounded.Terminal, stringResource(R.string.no_scripts), compact = true)
            }
            itemsIndexed(files, key = { _, file -> "script/${file.name}" },
                span = { _, _ -> GridItemSpan(maxLineSpan) }, contentType = { _, _ -> "script" }) { index, file ->
                val isRunning = running == file.name
                Segment(
                    index, files.size, file.name.removeSuffix(".sh"),
                    modifier = Modifier.animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec()),
                    supportingContent = {
                        Text(file.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leading = { Icon(Icons.Rounded.Terminal, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { navigate(ScriptEditor(file.name)) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ScriptRunButton(
                                running = isRunning,
                                canRun = running == null,
                                applyOnBoot = file.name in tiles.bootScripts,
                                onApplyOnBoot = { enabled -> perform { scripts.setApplyOnBoot(file.name, enabled) } },
                                onRun = {
                                    running = file.name
                                    scope.launch {
                                        try { output = file.name to scripts.run(file.name) }
                                        catch (e: CancellationException) { throw e }
                                        catch (e: Exception) {
                                            output = file.name to ShellResult(1, emptyList(), listOf(e.message.orEmpty()))
                                        } finally { running = null }
                                    }
                                },
                            )
                            ToolOverflow(
                                R.string.script_tile_create to { createTile(file.name) },
                                R.string.tool_rename to { renaming = file },
                                R.string.tool_duplicate to { perform { scripts.duplicate(file) } },
                                R.string.export to { exporting = file.name; exporter.launch(file.name) },
                                R.string.delete to { deleting = file },
                                label = R.string.script_actions,
                            )
                        }
                    },
                )
            }
            item("shortcuts", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                ToolSectionHeading(
                    stringResource(R.string.quick_tile_shortcuts),
                    Modifier.padding(horizontal = Space.gutter).padding(top = Space.l, bottom = Space.s),
                ) {
                    if (library != null) ToolCount(stringResource(R.string.script_tiles_configured, configured.size))
                }
            }
            itemsIndexed(tileItems, key = { _, item -> item.key }, contentType = { _, _ -> "tile" }) { index, (slot, tile) ->
                val left = index % 2 == 0
                ScriptTileCard(
                    tile, missingScript = tile.filenames.firstOrNull { it !in available },
                    modifier = Modifier
                        .animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec())
                        .padding(start = if (left) Space.gutter else Space.xs, end = if (left) Space.xs else Space.gutter,
                            bottom = Space.s),
                    onEdit = { tileSlot = slot },
                    onAdd = { requestAdd(slot, tile) },
                    onDelete = { deletingTile = slot },
                )
            }
            item("add-tile", span = { GridItemSpan(maxLineSpan) }, contentType = "add-tile") {
                OutlinedButton(
                    onClick = { createTile(null) }, enabled = library != null,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.script_tile_add), Modifier.padding(start = Space.xs))
                }
            }
            if (legacy.isNotEmpty()) {
                item("legacy-heading", span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                    ToolSectionHeading(stringResource(R.string.legacy_scripts),
                        Modifier.padding(horizontal = Space.gutter).padding(top = Space.l, bottom = Space.s))
                }
                item("legacy-notice", span = { GridItemSpan(maxLineSpan) }, contentType = "notice") {
                    Notice(Icons.Rounded.Warning, stringResource(R.string.legacy_scripts_note))
                }
                itemsIndexed(legacy, key = { _, file -> "legacy/${file.name}" },
                    span = { _, _ -> GridItemSpan(maxLineSpan) }, contentType = { _, _ -> "legacy" }) { index, file ->
                    Segment(index, legacy.size, file.name, supporting = stringResource(R.string.review_import), onClick = {
                        perform({ reviewing = file to it }) {
                            scripts.reviewLegacy(file)
                        }
                    })
                }
            }
        }
    }

    val editing = configured[tileSlot]
    val initialScript = editing?.script ?: newTileScript
    if (initialScript != null && library != null) {
        ScriptTileSheet(
            slot = tileSlot, existing = editing, initialScript = initialScript, filenames = filenames,
            onDismiss = { tileSlot = null; newTileScript = null },
            onSave = scripts::saveTile,
            onCreated = { slot, tile -> requestScriptTile(context, slot, tile, ::message) },
        )
    }
    deletingTile?.let { slot ->
        configured[slot]?.let { tile ->
            AppDialog(
                onDismissRequest = { deletingTile = null },
                title = { Text(stringResource(R.string.script_tile_delete_title, tile.name)) },
                confirmButton = {
                    Button(onClick = { deletingTile = null; perform { scripts.deleteTile(slot) } }) {
                        Text(stringResource(R.string.delete))
                    }
                },
                dismissButton = { TextButton(onClick = { deletingTile = null }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
    renaming?.let { file ->
        val nameField = rememberSaveable(file.name, saver = TextFieldState.Saver) {
            TextFieldState(file.name.removeSuffix(".sh"))
        }
        val name = nameField.text.toString()
        AppDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.tool_rename)) },
            text = { ToolNameField(nameField, stringResource(R.string.script_name), name.isNotBlank() && !scripts.validName(name.trim())) },
            confirmButton = {
                Button(enabled = scripts.validName(name.trim()), onClick = {
                    renaming = null
                    perform { scripts.rename(file, name.trim()) }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { file ->
        AppDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.script_delete_title, file.name)) },
            text = if (configured.values.any { it.script == file.name }) {
                { Text(stringResource(R.string.script_delete_with_tiles)) }
            } else null,
            confirmButton = {
                Button(onClick = { deleting = null; perform { scripts.delete(file) } }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    // Only the text shown in this review is imported from shared storage.
    reviewing?.let { (file, text) ->
        AppDialog(
            onDismissRequest = { reviewing = null }, icon = { Icon(Icons.Rounded.Warning, null) }, title = { Text(file.name) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.script_root_warning), Modifier.padding(bottom = Space.s), style = MaterialTheme.typography.bodyMedium)
                    SelectionContainer { Text(text.ifBlank { stringResource(R.string.no_output) }, style = AppTheme.ext.monoSmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    reviewing = null
                    perform({ imported -> snackbar.showSnackbar(resources.getString(R.string.script_imported, imported)) }) {
                        scripts.importReviewed(file, text).name
                    }
                }) { Text(stringResource(R.string.import_script)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    reviewing = null
                    perform { withContext(Dispatchers.IO) { check(file.delete()) }; legacyRevision++ }
                }) { Text(stringResource(R.string.delete)) }
            },
        )
    }
    output?.let { (name, result) ->
        AppDialog(
            onDismissRequest = { output = null }, title = { Text(name) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.exit_code, result.code), style = MaterialTheme.typography.labelLarge)
                    SelectionContainer {
                        Text((result.out + result.err).joinToString("\n").ifBlank { stringResource(R.string.no_output) }, style = AppTheme.ext.monoSmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { output = null }) { Text(stringResource(R.string.done)) } },
        )
    }
}
