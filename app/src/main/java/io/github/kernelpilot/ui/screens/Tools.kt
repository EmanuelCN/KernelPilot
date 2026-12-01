package io.github.kernelpilot.ui.screens

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.BuildConfig
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.SavedProp
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Props
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.scripts.Scripts
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.BootToggle
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.CenterEmptyListItem
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.ScriptEditor
import io.github.kernelpilot.ui.nav.startPages
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

// ---------------------------------------------------------------- Scripts

@Composable
fun ScriptsScreen() {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val navigate = LocalNavigate.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val scripts = remember { Scripts(ctx) }
    var version by remember { mutableIntStateOf(0) }
    val files = remember(version) { scripts.list() }
    val legacy = remember(version) { scripts.legacy() }
    var reviewing by remember { mutableStateOf<Pair<File, String>?>(null) }
    val tiles by graph.tiles.state.collectAsStateWithLifecycle()
    var tilePick by remember { mutableStateOf<Int?>(null) }
    var output by remember { mutableStateOf<Pair<String, ShellResult>?>(null) }
    var running by remember { mutableStateOf<String?>(null) }
    var actions by remember { mutableStateOf<File?>(null) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val name = ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "script"
                    scripts.import(name, ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
                }
            }
            version++
            snackbar.showSnackbar(r.fold({ res.getString(R.string.script_imported, it.name) }, { res.getString(R.string.import_failed, it.message) }))
        }
    }
    var showTiles by rememberSaveable { mutableStateOf(false) }
    ScreenScaffold { pad ->
        LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s, bottom = pad.calculateBottomPadding() + Space.s),
            verticalArrangement = if (files.isEmpty() && legacy.isEmpty()) CenterEmptyListItem else Arrangement.Top) {
            item("actions") {
                androidx.compose.foundation.layout.FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.s),
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Button(onClick = { navigate(ScriptEditor(null)) }) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.new_script), Modifier.padding(start = Space.s))
                    }
                    FilledTonalButton(onClick = { importer.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Rounded.UploadFile, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.import_script), Modifier.padding(start = Space.s))
                    }
                }
            }
            item("shortcuts") {
                Segment(0, 1, stringResource(R.string.quick_tiles), leading = { Icon(Icons.Rounded.Settings, null) },
                    onClick = { showTiles = !showTiles }, trailing = {
                        Icon(if (showTiles) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                    })
            }
            if (showTiles) {
                item("shortcut-help") {
                    Text(stringResource(R.string.quick_tiles_info), Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(3, key = { "shortcut-$it" }) { index ->
                    Segment(index, 3, stringResource(R.string.tile_n, index + 1),
                        supporting = tiles.scripts.getOrNull(index)?.removeSuffix(".sh") ?: stringResource(R.string.not_set),
                        onClick = { tilePick = index })
                }
            }
            if (files.isEmpty()) item("empty") { EmptyState(Icons.Rounded.Description, stringResource(R.string.no_scripts)) }
            else section(R.string.scripts)
            itemsIndexed(files, key = { _, f -> f.name }) { i, f ->
                Segment(i, files.size, f.name, supporting = if (running == f.name) stringResource(R.string.running) else null,
                    leading = { Icon(Icons.Rounded.Code, null, tint = MaterialTheme.colorScheme.primary) },
                    onClick = { actions = f }, trailing = {
                        if (running == f.name) CircularProgressIndicator(Modifier.padding(Space.m).size(20.dp), strokeWidth = 2.dp)
                        else FilledTonalIconButton(enabled = running == null, onClick = {
                            running = f.name
                            scope.launch {
                                try { output = f.name to scripts.run(f) } finally { running = null }
                            }
                        }) { Icon(Icons.Rounded.PlayArrow, stringResource(R.string.run)) }
                    })
            }
            if (legacy.isNotEmpty()) {
                section(R.string.legacy_scripts)
                item { Notice(Icons.Rounded.Warning, stringResource(R.string.legacy_scripts_note)) }
                itemsIndexed(legacy, key = { _, f -> "legacy_" + f.name }) { i, f ->
                    Segment(i, legacy.size, f.name, supporting = stringResource(R.string.review_import), onClick = {
                        scope.launch { reviewing = f to withContext(Dispatchers.IO) { runCatching { f.readText().take(200_000) }.getOrDefault("") } }
                    })
                }
            }
        }
    }
    // The user reads exactly what will be imported; that text, not the file again, is saved.
    reviewing?.let { (f, text) ->
        AppDialog(onDismissRequest = { reviewing = null }, icon = { Icon(Icons.Rounded.Warning, null) }, title = { Text(f.name) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.script_root_warning), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = Space.s))
                    SelectionContainer { Text(text.ifBlank { stringResource(R.string.no_output) }, style = AppTheme.ext.monoSmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    reviewing = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { scripts.importReviewed(f, text) } }
                        version++
                        snackbar.showSnackbar(r.fold({ res.getString(R.string.script_imported, it.name) }, { res.getString(R.string.import_failed, it.message) }))
                    }
                }) { Text(stringResource(R.string.import_script)) }
            },
            dismissButton = { TextButton(onClick = { reviewing = null; f.delete(); version++ }) { Text(stringResource(R.string.delete)) } })
    }
    tilePick?.let { slot ->
        val none = stringResource(R.string.not_set)
        ChoiceSheet(stringResource(R.string.tile_n, slot + 1), listOf(none) + files.map { it.name }, tiles.scripts.getOrNull(slot) ?: none, { it }, { pick ->
            scope.launch { graph.tiles.update { t -> t.copy(scripts = t.scripts.toMutableList().also { l -> while (l.size < 3) l += null; l[slot] = if (pick == none) null else pick }) } }
            tilePick = null
        }, { tilePick = null })
    }
    actions?.let { f ->
        AppSheet({ actions = null }) { close ->
            Column(Modifier.padding(bottom = Space.xl)) {
                Text(f.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = Space.xl, vertical = Space.s))
                Segment(0, 2, stringResource(R.string.edit), leading = { Icon(Icons.Rounded.Edit, null) }, onClick = { close { navigate(ScriptEditor(f.name)) } })
                Segment(1, 2, stringResource(R.string.delete), leading = { Icon(Icons.Rounded.Delete, null) }, onClick = {
                    close {}; f.delete(); version++
                    scope.launch { graph.tiles.update { t -> t.copy(scripts = t.scripts.map { if (it == f.name) null else it }) } }
                })
            }
        }
    }
    output?.let { (name, r) ->
        AppDialog(onDismissRequest = { output = null }, title = { Text(name) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.exit_code, r.code), style = MaterialTheme.typography.labelLarge)
                    SelectionContainer { Text((r.out + r.err).joinToString("\n").ifBlank { stringResource(R.string.no_output) }, style = AppTheme.ext.monoSmall) }
                }
            },
            confirmButton = { TextButton(onClick = { output = null }) { Text(stringResource(R.string.done)) } })
    }
}

@Composable
fun ScriptEditorScreen(name: String?) {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val nav = LocalNav.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val scripts = remember { Scripts(ctx) }
    var title by rememberSaveable { mutableStateOf(name?.removeSuffix(".sh") ?: "") }
    var body by rememberSaveable { mutableStateOf(name?.let { runCatching { File(scripts.dir, it).readText() }.getOrNull() } ?: "#!/system/bin/sh\n") }
    SubmenuScaffold(floatingActionButton = {
        ExtendedFloatingActionButton(onClick = {
            scope.launch {
                val r = runCatching { withContext(Dispatchers.IO) { scripts.save(title.trim(), body) } }
                r.onSuccess { if (name != null && it.name != name) File(scripts.dir, name).delete(); nav.back() }
                    .onFailure { snackbar.showSnackbar(it.message ?: "") }
            }
        }, icon = { Icon(Icons.Rounded.Save, null) }, text = { Text(stringResource(R.string.save)) })
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(
            start = Space.gutter, end = Space.gutter, top = pad.calculateTopPadding() + Space.s,
            bottom = pad.calculateBottomPadding() + Space.gutter,
        )) {
            SubmenuHeading(name ?: stringResource(R.string.new_script), horizontalPadding = 0.dp)
            OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) }, singleLine = true,
                isError = title.isNotEmpty() && !scripts.validName(title))
            OutlinedTextField(body, { body = it }, Modifier.fillMaxWidth().weight(1f).padding(top = Space.s), textStyle = AppTheme.ext.mono,
                label = { Text(stringResource(R.string.script)) })
            Text(stringResource(R.string.script_root_warning), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = Space.s))
        }
    }
}

// ---------------------------------------------------------------- Build.prop editor

@Composable
fun PropsScreen() {
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    val snackbar = LocalSnackbar.current
    val saved by graph.props.state.collectAsStateWithLifecycle()
    var version by remember { mutableIntStateOf(0) }
    val props by produceState<List<Pair<String, String>>?>(null, version) { value = Props.list() }
    var query by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<Pair<String, String>?>(null) }
    val tool by produceState<String?>("?") { value = if (graph.priv.ensure()) Props.resetpropPath(graph.priv) else null }
    ScreenScaffold(floatingActionButton = {
        ExtendedFloatingActionButton(onClick = { editing = "" to "" }, icon = { Icon(Icons.Rounded.Add, null) }, text = { Text(stringResource(R.string.add_entry)) })
    }) { pad ->
        val list = props
        if (list == null) { Loading(); return@ScreenScaffold }
        val shown = remember(list, query) {
            if (query.isBlank()) list else list.filter { it.first.contains(query, true) || it.second.contains(query, true) }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 112.dp)) {
            item {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(Space.gutter), singleLine = true,
                    leadingIcon = { Icon(Icons.Rounded.Search, null) }, placeholder = { Text(stringResource(R.string.search_props)) })
            }
            if (tool == null) item { Notice(Icons.Rounded.Info, stringResource(R.string.no_resetprop)) }
            itemsIndexed(shown, key = { _, p -> p.first }) { i, (k, v) ->
                val boot = saved.props[k]?.onBoot == true
                Segment(i, shown.size, k, supporting = v.ifEmpty { "\"\"" }, onClick = { editing = k to v },
                    modifier = Modifier.animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec()),
                    trailing = {
                        BootToggle(boot) { on -> scope.launch { graph.props.update { c -> c.copy(props = if (on) c.props + (k to SavedProp(v, true)) else c.props - k) } } }
                    })
            }
        }
    }
    editing?.let { (k0, v0) ->
        var k by rememberSaveable(k0) { mutableStateOf(k0) }
        var v by rememberSaveable(k0) { mutableStateOf(v0) }
        AppDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(if (k0.isEmpty()) R.string.add_entry else R.string.edit_property)) },
            text = {
                Column {
                    OutlinedTextField(k, { k = it.trim() }, singleLine = true, enabled = k0.isEmpty(), label = { Text(stringResource(R.string.name)) },
                        isError = k.isNotEmpty() && !Props.validName(k))
                    OutlinedTextField(v, { v = it }, singleLine = true, label = { Text(stringResource(R.string.value)) }, textStyle = AppTheme.ext.mono)
                    Text(stringResource(R.string.props_note), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = Space.s))
                }
            },
            confirmButton = {
                Button(enabled = Props.validName(k), shapes = ButtonDefaults.shapes(), onClick = {
                    editing = null
                    scope.launch {
                        val r = Props.set(graph.io, k, v)
                        if (r is Props.Result.Ok && graph.props.value.props.containsKey(k)) graph.props.update { c -> c.copy(props = c.props + (k to SavedProp(v, true))) }
                        snackbar.showSnackbar(if (r is Props.Result.Error) graph.app.getString(R.string.prop_failed, r.msg) else graph.app.getString(R.string.prop_set, k))
                        version++
                    }
                }) { Text(stringResource(R.string.apply)) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    if (k0.isNotEmpty()) FilledTonalButton(shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.filledTonalButtonColors(MaterialTheme.colorScheme.errorContainer,
                            MaterialTheme.colorScheme.onErrorContainer), onClick = {
                        editing = null
                        scope.launch {
                            val r = Props.delete(graph.io, k0)
                            graph.props.update { c -> c.copy(props = c.props - k0) }
                            snackbar.showSnackbar(if (r is Props.Result.Error) graph.app.getString(R.string.prop_failed, r.msg) else graph.app.getString(R.string.prop_deleted, k0))
                            version++
                        }
                    }) { Text(stringResource(R.string.delete)) }
                    FilledTonalButton(shapes = ButtonDefaults.shapes(), onClick = { editing = null }) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
}

// ---------------------------------------------------------------- Settings

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val preferences by graph.settingsSnapshot.collectAsStateWithLifecycle()
    fun <T> v(p: Pref<T>) = preferences?.get(p.key) ?: p.default
    fun <T> set(p: Pref<T>, x: T) = scope.launch { graph.settings.set(p, x) }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    var sheet by remember { mutableStateOf<String?>(null) }
    // Through the system picker: the user chooses the file to trust, instead of whatever is newest in a shared folder.
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { ctx.contentResolver.openOutputStream(uri)!!.use { it.write(exportSettings().toByteArray()) } } }
            snackbar.showSnackbar(r.fold({ res.getString(R.string.saved) }, { res.getString(R.string.save_failed) }))
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val r = runCatching { importSettings(withContext(Dispatchers.IO) { ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }) }
            snackbar.showSnackbar(r.fold({ res.getString(R.string.settings_restored) }, { res.getString(R.string.restore_settings_failed, it.message) }))
        }
    }
    val theme = v(Settings.theme); val start = v(Settings.startPage); val tab = v(Settings.liveMonitorStartTab)
    val delay = v(Settings.bootDelaySec); val bootOn = v(Settings.bootEnabled); val reason = v(Settings.bootDisabledReason)
    val bootCount by graph.boot.state.collectAsStateWithLifecycle()
    val themeNames = mapOf("system" to stringResource(R.string.theme_system), "light" to stringResource(R.string.theme_light), "dark" to stringResource(R.string.theme_dark))
    val pageNames = mapOf("dashboard" to R.string.nav_dashboard, "live_monitor" to R.string.live_monitor, "cpu_gpu" to R.string.cpu_settings, "kernel" to R.string.nav_kernel,
        "flasher" to R.string.nav_flasher, "backups" to R.string.nav_backups, "profiles" to R.string.nav_profiles, "scripts" to R.string.nav_scripts, "props" to R.string.nav_props)
        .mapValues { res.getString(it.value) }
    val tabNames = MonitorPage.entries.associate { it.preferenceId to res.getString(it.label) }
    val startTab = MonitorPage.fromPreference(tab).preferenceId

    ScreenScaffold { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + Space.l)) {
            section(R.string.root_access)
            item {
                Segment(0, 1, stringResource(R.string.root_status), supporting = stringResource(when (root) {
                    RootState.GRANTED -> R.string.root_granted; RootState.DENIED -> R.string.root_denied; RootState.UNKNOWN -> R.string.root_unknown
                    RootState.CHECKING -> R.string.root_checking; RootState.UNAVAILABLE -> R.string.root_unavailable; RootState.LOST -> R.string.root_lost
                }), enabled = root != RootState.CHECKING, onClick = { scope.launch { graph.priv.request() } })
            }
            section(R.string.settings_backup)
            item {
                Segment(0, 2, stringResource(R.string.backup_settings), supporting = stringResource(R.string.backup_settings_summary), onClick = {
                    exporter.launch("kernelpilot-settings-${System.currentTimeMillis()}.json")
                })
            }
            item {
                Segment(1, 2, stringResource(R.string.restore_settings), onClick = {
                    importer.launch(arrayOf("application/json", "text/plain", "*/*"))
                })
            }
            section(R.string.interface_section)
            item { Segment(0, 6, stringResource(R.string.theme), supporting = themeNames[theme], onClick = { sheet = "theme" }) }
            item { SwitchSegment(1, 6, stringResource(R.string.dynamic_color), v(Settings.dynamicColor), { set(Settings.dynamicColor, it) },
                supporting = stringResource(if (Build.VERSION.SDK_INT >= 31) R.string.dynamic_color_summary else R.string.dynamic_color_unsupported), enabled = Build.VERSION.SDK_INT >= 31) }
            item {
                val reduced = v(Settings.reduceAppMotion)
                SwitchSegment(2, 6, stringResource(R.string.reduce_app_motion), reduced,
                    { set(Settings.reduceAppMotion, it) },
                    supporting = stringResource(R.string.reduce_app_motion_summary),
                    modifier = Modifier.semantics {
                        role = Role.Switch
                        toggleableState = ToggleableState(reduced)
                    },
                )
            }
            item { Segment(3, 6, stringResource(R.string.startup_page), supporting = pageNames[start], onClick = { sheet = "start" }) }
            item { Segment(4, 6, stringResource(R.string.live_monitor_start), supporting = tabNames[startTab], onClick = { sheet = "tab" }) }
            item { Segment(5, 6, stringResource(R.string.refresh_interval), supporting = stringResource(R.string.refresh_interval_value, v(Settings.refreshMs)), onClick = { sheet = "refresh" }) }
            section(R.string.cpu_temperature)
            item { SwitchSegment(0, 2, stringResource(R.string.show_notification), v(Settings.tempNotification), { on ->
                scope.launch { graph.settings.set(Settings.tempNotification, on); MonitorService.startIfEnabled(ctx) } }, supporting = stringResource(R.string.show_notification_summary)) }
            item { val f = v(Settings.fahrenheit)
                Segment(1, 2, stringResource(R.string.unit), supporting = stringResource(if (f) R.string.fahrenheit else R.string.celsius), onClick = { set(Settings.fahrenheit, !f) }) }
            section(R.string.apply_on_boot)
            if (reason.isNotBlank() && !bootOn) item { Notice(Icons.Rounded.Info, reason, color = MaterialTheme.colorScheme.errorContainer) }
            item { SwitchSegment(0, 4, stringResource(R.string.apply_on_boot_enabled), bootOn, { on ->
                scope.launch { graph.settings.set(Settings.bootEnabled, on); if (on) { graph.settings.set(Settings.bootDisabledReason, ""); graph.settings.set(Settings.bootStrikes, 0) } } },
                supporting = stringResource(R.string.boot_saved_count, bootCount.values.size)) }
            item { Segment(1, 4, stringResource(R.string.boot_delay), supporting = stringResource(R.string.seconds, delay), onClick = { sheet = "delay" }) }
            item { Segment(2, 4, stringResource(R.string.clear_boot_settings), onClick = { scope.launch { graph.boot.update { it.copy(values = emptyMap()) }; snackbar.showSnackbar(res.getString(R.string.cleared)) } }) }
            item { SwitchSegment(3, 4, stringResource(R.string.boot_recovery), v(Settings.bootProtection),
                onChange = { on -> scope.launch { graph.settings.setBootProtection(on) } },
                supporting = stringResource(R.string.boot_recovery_summary)) }
        }
    }
    when (sheet) {
        "theme" -> ChoiceSheet(stringResource(R.string.theme), themeNames.keys.toList(), theme, { themeNames[it]!! }, { set(Settings.theme, it); sheet = null }, { sheet = null })
        "start" -> ChoiceSheet(stringResource(R.string.startup_page), startPages.keys.toList(), start, { pageNames[it] ?: it }, { set(Settings.startPage, it); sheet = null }, { sheet = null })
        "tab" -> ChoiceSheet(stringResource(R.string.live_monitor_start), tabNames.keys.toList(), startTab, { tabNames.getValue(it) }, { set(Settings.liveMonitorStartTab, it); sheet = null }, { sheet = null })
        "refresh" -> ChoiceSheet(stringResource(R.string.refresh_interval), listOf(500L, 1000L, 2000L, 3000L, 5000L), v(Settings.refreshMs), { "$it ms" }, { set(Settings.refreshMs, it); sheet = null }, { sheet = null })
        "delay" -> ChoiceSheet(stringResource(R.string.boot_delay), listOf(0, 10, 20, 30, 60, 120), delay, { res.getString(R.string.seconds, it) }, { set(Settings.bootDelaySec, it); sheet = null }, { sheet = null })
    }
}

/** One JSON file: tagged preferences plus every JSON store. Restoring validates each part. */
private suspend fun exportSettings(): String {
    val prefs = graph.settings.export()
    val stores = graph.backupStores.mapValues { (_, s) -> Json.parseToJsonElement(s.exportJson()) }
    val root = JsonObject(mapOf("version" to JsonPrimitive(1), "prefs" to JsonObject(prefs.mapValues { JsonPrimitive(it.value) }), "stores" to JsonObject(stores)))
    return AppJson.encodeToString(JsonObject.serializer(), root)
}

private suspend fun importSettings(text: String) {
    val root = Json.parseToJsonElement(text).jsonObject
    root["prefs"]?.jsonObject?.let { p -> graph.settings.import(p.mapValues { it.value.jsonPrimitive.content }) }
    root["stores"]?.jsonObject?.forEach { (name, el) -> graph.backupStores[name]?.importJson(el.toString()) }
}

// ---------------------------------------------------------------- About

@Composable
fun AboutScreen() {
    val context = LocalContext.current
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val licenses = listOf(
        "libsu" to "Apache License 2.0 — topjohnwu",
        "AndroidX, Jetpack Compose, Material 3" to "Apache License 2.0 — The Android Open Source Project",
        "kotlinx.coroutines, kotlinx.serialization" to "Apache License 2.0 — JetBrains",
        "KernelFlasher" to "MIT — capntrips. Reference for partition discovery, backups and the AnyKernel3 invocation.",
        "AnyKernel3" to "osm0sis. Packages run their own update-binary and busybox; nothing is bundled.",
    )
    ScreenScaffold { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + Space.l)) {
            item {
                Column(Modifier.fillMaxWidth().padding(Space.xl), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.displaySmallEmphasized)
                    Text(BuildConfig.VERSION_NAME, style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(R.string.about_summary), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, modifier = Modifier.padding(top = Space.m))
                }
            }
            item {
                Segment(0, 1, stringResource(R.string.about_telegram), supporting = "t.me/KernelPilot",
                    trailing = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, null) }, onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, "tg://resolve?domain=KernelPilot".toUri()))
                        } catch (_: ActivityNotFoundException) {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, "https://t.me/KernelPilot".toUri()))
                            } catch (_: ActivityNotFoundException) {
                                scope.launch { snackbar.showSnackbar(context.getString(R.string.about_link_unavailable)) }
                            }
                        }
                    })
            }
            section(R.string.device)
            item { Segment(0, 3, stringResource(R.string.model), supporting = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})") }
            item { Segment(1, 3, stringResource(R.string.soc), supporting = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE) }
            item { Segment(2, 3, "Android", supporting = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · Linux ${System.getProperty("os.version")}") }
            section(R.string.licenses)
            itemsIndexed(licenses) { i, (n, l) -> Segment(i, licenses.size, n, supporting = l) }
        }
    }
}
