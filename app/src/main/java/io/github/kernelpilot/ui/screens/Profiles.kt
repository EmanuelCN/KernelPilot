package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.profiles.PerAppService
import io.github.kernelpilot.profiles.SpecialSettings
import io.github.kernelpilot.ui.SectionCache
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.ProfileEditor
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val profileTabs = listOf(R.string.tab_new, R.string.tab_apply, R.string.tab_editor, R.string.tab_options)

@Composable
fun ProfilesScreen() {
    val pager = rememberPagerState { profileTabs.size }
    val pageMotion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val scope = rememberCoroutineScope()
    ScreenScaffold(belowBar = {
        ExpressiveTabs(pager, profileTabs)
    }) { pad ->
        HorizontalPager(pager, Modifier.padding(top = pad.calculateTopPadding()).fillMaxSize(), key = { it }) { page ->
            when (page) {
                0 -> ProfileEditorContent(null, onSaved = { scope.launch { pager.animateScrollToPage(2, animationSpec = pageMotion) } })
                1 -> ApplyTab()
                2 -> EditorTab()
                else -> OptionsTab()
            }
        }
    }
}

@Composable
fun ProfileEditorScreen(name: String?) {
    val nav = LocalNav.current
    SubmenuScaffold { pad ->
        Box(Modifier.padding(top = pad.calculateTopPadding())) {
            ProfileEditorContent(name, onSaved = nav.back, title = name ?: stringResource(R.string.tab_new))
        }
    }
}

private const val PROFILE_KERNEL = "profile:kernel"
private const val PROFILE_BUS = "profile:bus"
private const val PROFILE_VALUE_AGE_MS = 2500L

/** Editor state; values default to "unchanged" so a profile only touches what the user picked. */
class ProfileEditorModel(private val original: String?) : ViewModel() {
    val kernelTunables = MutableStateFlow(cachedControls(graph.priv.isRoot))
    val kernel = MutableStateFlow<Map<String, String>>(emptyMap())
    val special = MutableStateFlow(SpecialParams())
    val current = MutableStateFlow<SpecialParams?>(null)

    init {
        graph.profiles.value.profiles.firstOrNull { it.name == original }?.let { kernel.value = it.kernel; special.value = it.special }
        viewModelScope.launch {
            graph.priv.ensure()
            graph.priv.state.map { it == RootState.GRANTED }.distinctUntilChanged().collectLatest { rooted ->
                kernelTunables.value = cachedControls(rooted)
                current.value = null
                coroutineScope {
                    if (rooted) launch { current.value = SpecialSettings.read(graph.priv) }
                    val main = loadControls(PROFILE_KERNEL, rooted, discover = {
                        val topology = graph.topology()
                        val gpu = graph.monitor.gpuNodes()?.let { nodes ->
                            Gpu.specs(graph.io, nodes).filter { it.id in setOf("gpu.max", "gpu.min", "gpu.gov") }
                        }.orEmpty()
                        topology.clusters.flatMap(Cpu::freqSpecs) + gpu + Cpu.hotplugSpecs(graph.io, topology)
                    })
                    kernelTunables.value = main + cached(PROFILE_BUS, rooted)?.items.orEmpty()
                    val bus = loadControls(PROFILE_BUS, rooted, discover = {
                        Bus.specs(graph.io, graph.monitor.busNodes()).filter {
                            it.allowBoot && !it.readOnly && it.kind == ValueKind.FREQ
                        }
                    }, filter = { it.availability == Availability.WRITABLE && it.value in it.choices })
                    kernelTunables.value = main + bus
                }
            }
        }
    }

    private fun cached(key: String, rooted: Boolean) = graph.sections[key]?.takeIf { it.rooted == rooted }

    private fun cachedControls(rooted: Boolean): List<Tunable>? =
        cached(PROFILE_KERNEL, rooted)?.let { it.items + cached(PROFILE_BUS, rooted)?.items.orEmpty() }

    private suspend fun loadControls(
        key: String, rooted: Boolean,
        discover: suspend () -> List<TunableSpec>,
        filter: (Tunable) -> Boolean = { true },
    ): List<Tunable> = withContext(Dispatchers.IO) {
        onLane(Lane.DISCOVERY) {
            graph.sections.load(key) {
                val now = SystemClock.elapsedRealtime()
                val identity = graph.sections.identity()
                val generation = graph.sections.generation
                val cached = cached(key, rooted)?.takeIf { it.identity == identity }
                if (cached != null && now - cached.checkedAt in 0 until PROFILE_VALUE_AGE_MS)
                    return@load cached.items

                graph.io.batch {
                    val plan = cached?.takeIf { it.specs.isNotEmpty() && now - it.at in 0 until SectionCache.MAX_AGE_MS }
                    var specs = plan?.specs ?: discover()
                    var items = graph.tunables.load(specs)
                    val readable = plan?.items.orEmpty().filter { it.raw != null }.mapTo(HashSet()) { it.spec.id }
                    val vanished = items.any { it.raw == null && it.spec.id in readable }
                    if (vanished) {
                        graph.io.fresh {
                            specs = discover()
                            items = graph.tunables.load(specs)
                        }
                    }
                    val visible = items.filter(filter)
                    if (graph.priv.isRoot == rooted) {
                        graph.sections.put(key, SectionCache.Entry(specs, emptyMap(), visible,
                            at = if (vanished) now else plan?.at ?: now, checkedAt = SystemClock.elapsedRealtime(), rooted = rooted,
                            identity = identity), generation)
                    }
                    visible
                }
            }
        }
    }

    suspend fun save(name: String) {
        val p = AppProfile(name.trim(), kernel.value, special.value)
        graph.profiles.update { cfg ->
            val renamed = original != null && original != p.name
            cfg.copy(
                profiles = cfg.profiles.filterNot { it.name == p.name || it.name == original } + p,
                assignments = if (renamed) cfg.assignments.mapValues { (_, v) -> if (v == original) p.name else v } else cfg.assignments,
            )
        }
    }
}

private const val UNCHANGED = "\u0000unchanged"

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileEditorContent(name: String?, onSaved: () -> Unit, title: String? = null) {
    val vm = viewModel(key = "profile_${name ?: "new"}") { ProfileEditorModel(name) }
    val tunables by vm.kernelTunables.collectAsStateWithLifecycle()
    val kernel by vm.kernel.collectAsStateWithLifecycle()
    val special by vm.special.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf<Picker?>(null) }
    var naming by rememberSaveable { mutableStateOf(false) }
    var profileName by rememberSaveable { mutableStateOf(name ?: "") }
    val unchanged = stringResource(R.string.unchanged)
    Box(Modifier.fillMaxSize()) {
        val ts = tunables
        val sp = specialRows(special, current)
        val nowFmt = stringResource(R.string.now_x, "%s")
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
            top = if (title == null) 0.dp else Space.s,
            bottom = LocalToolbarClearance.current + 112.dp,
        )) {
            if (title != null) item("heading") { SubmenuHeading(title) }
            section(R.string.special_parameters)
            itemsIndexed(sp, key = { _, r -> r.key }) { i, r ->
                Segment(i, sp.size, stringResource(r.label), supporting = r.value ?: unchanged + (r.current?.let { " · " + nowFmt.replace("%s", it) } ?: ""),
                    onClick = { picking = Picker.Special(r) })
            }
            section(R.string.kernel_parameters)
            if (ts == null) {
                item("loading") { Loading(Modifier.fillMaxWidth().padding(Space.l)) }
                return@LazyColumn
            }
            val freq = ts.filter { it.spec.kind != ValueKind.BOOL }
            itemsIndexed(freq, key = { _, t -> t.spec.id }) { i, t ->
                val v = kernel[t.spec.id]
                Segment(i, freq.size, "${t.spec.group} · ${t.spec.label}",
                    supporting = v?.let { t.displayChoice(it) } ?: "$unchanged · ${stringResource(R.string.now_x, t.display)}",
                    onClick = { picking = Picker.Kernel(t) })
            }
            val cores = ts.filter { it.spec.kind == ValueKind.BOOL }
            if (cores.isNotEmpty()) {
                section(R.string.cpu_cores)
                item {
                    FlowRow(Modifier.padding(horizontal = Space.gutter), horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.s)) {
                        cores.forEach { t ->
                            val v = kernel[t.spec.id]
                            ToggleButton(checked = v != null, onCheckedChange = {
                                vm.kernel.value = when (v) { null -> kernel + (t.spec.id to "0"); "0" -> kernel + (t.spec.id to "1"); else -> kernel - t.spec.id }
                            }) {
                                Text("${t.spec.label} · " + when (v) { null -> unchanged; "0" -> stringResource(R.string.offline); else -> stringResource(R.string.online) })
                            }
                        }
                    }
                    Text(stringResource(R.string.cores_hint), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(Space.gutter))
                }
            }
        }
        if (ts != null) ExtendedFloatingActionButton(onClick = { naming = true }, icon = { Icon(Icons.Rounded.Save, null) }, text = { Text(stringResource(R.string.save)) },
            modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = LocalToolbarClearance.current).padding(Space.l))
    }
    when (val p = picking) {
        is Picker.Kernel -> {
            val opts = listOf(UNCHANGED) + p.t.choices
            ChoiceSheet(p.t.spec.label, opts, kernel[p.t.spec.id] ?: UNCHANGED, { if (it == UNCHANGED) unchanged else p.t.displayChoice(it) }, { v ->
                vm.kernel.value = if (v == UNCHANGED) kernel - p.t.spec.id else kernel + (p.t.spec.id to v); picking = null
            }, { picking = null })
        }
        is Picker.Special -> ChoiceSheet(stringResource(p.row.label), p.row.options.map { it.first }, p.row.value ?: unchanged, { it }, { label ->
            val idx = p.row.options.indexOfFirst { it.first == label }
            vm.special.value = p.row.options[idx].second(special); picking = null
        }, { picking = null })
        null -> {}
    }
    if (naming) AppDialog(
        onDismissRequest = { naming = false }, title = { Text(stringResource(R.string.profile_name)) },
        text = { OutlinedTextField(profileName, { profileName = it.take(40) }, singleLine = true) },
        confirmButton = { TextButton(enabled = profileName.isNotBlank(), onClick = { naming = false; scope.launch { vm.save(profileName); onSaved() } }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = { naming = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

private sealed interface Picker {
    data class Kernel(val t: Tunable) : Picker
    data class Special(val row: SpecialRow) : Picker
}

private data class SpecialRow(val key: String, val label: Int, val value: String?, val current: String?, val options: List<Pair<String, (SpecialParams) -> SpecialParams>>)

@Composable
private fun specialRows(s: SpecialParams, cur: SpecialParams?): List<SpecialRow> {
    val un = stringResource(R.string.unchanged); val on = stringResource(R.string.enabled); val off = stringResource(R.string.disabled)
    fun b(v: Boolean?) = v?.let { if (it) on else off }
    val locNames = if (android.os.Build.VERSION.SDK_INT >= 30) listOf(stringResource(R.string.location_off), stringResource(R.string.location_on))
    else listOf(stringResource(R.string.location_off), stringResource(R.string.location_sensors), stringResource(R.string.location_battery), stringResource(R.string.location_high))
    fun loc(v: Int?) = v?.let { if (android.os.Build.VERSION.SDK_INT >= 30) locNames[if (it == 0) 0 else 1] else locNames.getOrNull(it) }
    val orient = listOf(stringResource(R.string.portrait), stringResource(R.string.landscape), stringResource(R.string.reverse_portrait), stringResource(R.string.reverse_landscape))
    val native = stringResource(R.string.native_value)
    return listOf(
        SpecialRow("wifi", R.string.wifi_status, b(s.wifi), b(cur?.wifi), listOf(un to { p: SpecialParams -> p.copy(wifi = null) }, on to { p -> p.copy(wifi = true) }, off to { p -> p.copy(wifi = false) })),
        SpecialRow("saver", R.string.battery_saver, b(s.batterySaver), b(cur?.batterySaver),
            listOf(un to { p: SpecialParams -> p.copy(batterySaver = null) }, on to { p -> p.copy(batterySaver = true) }, off to { p -> p.copy(batterySaver = false) })),
        SpecialRow("loc", R.string.location_mode, loc(s.locationMode), loc(cur?.locationMode),
            listOf<Pair<String, (SpecialParams) -> SpecialParams>>(un to { p -> p.copy(locationMode = null) }) +
                locNames.mapIndexed { i, n -> n to { p: SpecialParams -> p.copy(locationMode = if (android.os.Build.VERSION.SDK_INT >= 30) (if (i == 0) 0 else 3) else i) } }),
        SpecialRow("res", R.string.display_resolution, s.resolution?.let { if (it == "reset") native else it }, cur?.resolution,
            listOf<Pair<String, (SpecialParams) -> SpecialParams>>(un to { p -> p.copy(resolution = null) }, native to { p -> p.copy(resolution = "reset") }) +
                resolutionsFor(cur?.resolution).map { r -> r to { p: SpecialParams -> p.copy(resolution = r) } }),
        SpecialRow("dpi", R.string.display_density, s.density?.let { if (it == 0) native else "$it dpi" }, cur?.density?.let { "$it dpi" },
            listOf<Pair<String, (SpecialParams) -> SpecialParams>>(un to { p -> p.copy(density = null) }, native to { p -> p.copy(density = 0) }) +
                listOf(320, 360, 400, 420, 440, 480, 520, 560).map { d -> "$d dpi" to { p: SpecialParams -> p.copy(density = d) } }),
        SpecialRow("rot", R.string.display_orientation, s.orientation?.let { orient[it] }, cur?.orientation?.let { orient.getOrNull(it) },
            listOf<Pair<String, (SpecialParams) -> SpecialParams>>(un to { p -> p.copy(orientation = null) }) + orient.mapIndexed { i, n -> n to { p: SpecialParams -> p.copy(orientation = i) } }),
        SpecialRow("bright", R.string.display_brightness, s.brightnessPercent?.let { "$it%" }, cur?.brightnessPercent?.let { "$it%" },
            listOf<Pair<String, (SpecialParams) -> SpecialParams>>(un to { p -> p.copy(brightnessPercent = null) }) +
                listOf(10, 25, 40, 50, 60, 75, 90, 100).map { v -> "$v%" to { p: SpecialParams -> p.copy(brightnessPercent = v) } }),
    )
}

/** Scaled-down resolutions that keep the panel's aspect ratio. */
private fun resolutionsFor(native: String?): List<String> {
    val (w, h) = native?.split('x')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: return emptyList()
    return listOf(0.75, 0.66, 0.5).map { f -> "${(w * f).toInt() / 2 * 2}x${(h * f).toInt() / 2 * 2}" }
}

private data class AppEntry(val pkg: String, val label: String, val icon: Drawable?)

@Composable
private fun ApplyTab() {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val cfg by graph.profiles.state.collectAsStateWithLifecycle()
    if (cfg.profiles.isEmpty()) { EmptyState(Icons.AutoMirrored.Rounded.Label, stringResource(R.string.no_profiles_yet), Modifier.fillMaxSize()); return }
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf<AppEntry?>(null) }
    val apps by produceState<List<AppEntry>?>(null) {
        value = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
                .asSequence().distinctBy { it.activityInfo.packageName }
                .filter { it.activityInfo.packageName != ctx.packageName }
                .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString(), runCatching { it.loadIcon(pm) }.getOrNull()) }
                .sortedBy { it.label.lowercase() }.toList()
        }
    }
    val list = apps
    if (list == null) { Loading(); return }
    val shown = list.filter { query.isBlank() || it.label.contains(query, true) || it.pkg.contains(query, true) }
        .sortedByDescending { it.pkg in cfg.assignments }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = LocalToolbarClearance.current + Space.l)) {
        item {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(Space.gutter), singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, null) }, placeholder = { Text(stringResource(R.string.search_apps)) })
        }
        itemsIndexed(shown, key = { _, a -> a.pkg }) { i, a ->
            Segment(i, shown.size, a.label, supporting = cfg.assignments[a.pkg] ?: stringResource(R.string.no_profile), onClick = { picking = a },
                leading = { a.icon?.let { d -> Image(remember(a.pkg) { d.toBitmap(96, 96).asImageBitmap() }, null, Modifier.size(36.dp)) } })
        }
    }
    picking?.let { a ->
        val none = stringResource(R.string.no_profile)
        ChoiceSheet(a.label, listOf(none) + cfg.profiles.map { it.name }, cfg.assignments[a.pkg] ?: none, { it }, { choice ->
            scope.launch { graph.profiles.update { c -> c.copy(assignments = if (choice == none) c.assignments - a.pkg else c.assignments + (a.pkg to choice)) } }
            picking = null
        }, { picking = null })
    }
}

@Composable
private fun EditorTab() {
    val cfg by graph.profiles.state.collectAsStateWithLifecycle()
    val navigate = LocalNavigate.current
    val scope = rememberCoroutineScope()
    if (cfg.profiles.isEmpty()) { EmptyState(Icons.AutoMirrored.Rounded.Label, stringResource(R.string.no_profiles_yet), Modifier.fillMaxSize()); return }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.s)) {
        itemsIndexed(cfg.profiles, key = { _, p -> p.name }) { i, p ->
            val apps = cfg.assignments.count { it.value == p.name }
            Segment(i, cfg.profiles.size, p.name, supporting = stringResource(R.string.profile_summary, p.kernel.size, apps),
                onClick = { navigate(ProfileEditor(p.name)) }, leading = { Icon(Icons.Rounded.Edit, null) },
                trailing = {
                    IconButton(onClick = { scope.launch { graph.profiles.update { c -> c.copy(profiles = c.profiles - p, assignments = c.assignments.filterValues { it != p.name }) } } }) {
                        Icon(Icons.Rounded.Delete, stringResource(R.string.delete))
                    }
                })
        }
    }
}

@Composable
private fun OptionsTab() {
    val ctx = LocalContext.current
    val res = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val enabled by graph.settings.flow(Settings.perAppService).collectAsStateWithLifecycle(false)
    val toasts by graph.settings.flow(Settings.perAppToasts).collectAsStateWithLifecycle(false)
    var a11yOn by remember { mutableStateOf(PerAppService.isAllowed(ctx)) }
    fun accessibilitySettings() = Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
    fun enable() = scope.launch {
        if (PerAppService.isAllowed(ctx)) {
            graph.settings.set(Settings.perAppService, true)
            if (!graph.priv.ensure()) snackbar.showSnackbar(res.getString(R.string.root_required_message))
        }
    }
    val authorization = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        a11yOn = PerAppService.isAllowed(ctx)
        if (a11yOn) enable()
    }
    LifecycleResumeEffect(Unit) {
        a11yOn = PerAppService.isAllowed(ctx)
        if (!a11yOn) scope.launch {
            if (!PerAppService.isAllowed(ctx) && graph.settings.get(Settings.perAppService))
                graph.settings.set(Settings.perAppService, false)
        }
        onPauseOrDispose {}
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.l, bottom = LocalToolbarClearance.current + Space.xl)) {
        item { Notice(Icons.Rounded.Info, stringResource(R.string.per_app_explanation)) }
        section(R.string.per_app_service)
        item {
            SwitchSegment(0, 3, stringResource(R.string.per_app_service), enabled && a11yOn, { on ->
                if (!on) scope.launch { graph.settings.set(Settings.perAppService, false) }
                else if (PerAppService.isAllowed(ctx)) enable()
                else authorization.launch(accessibilitySettings())
            }, supporting = stringResource(if (a11yOn) R.string.a11y_enabled else R.string.a11y_disabled))
        }
        item { Segment(1, 3, stringResource(R.string.open_a11y_settings), onClick = { ctx.startActivity(accessibilitySettings()) }) }
        item { SwitchSegment(2, 3, stringResource(R.string.status_messages), toasts, { scope.launch { graph.settings.set(Settings.perAppToasts, it) } },
            supporting = stringResource(R.string.status_messages_summary), enabled = enabled && a11yOn) }
    }
}

