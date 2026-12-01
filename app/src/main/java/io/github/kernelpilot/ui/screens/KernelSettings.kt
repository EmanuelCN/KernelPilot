package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.data.CustomTunable
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.Misc
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.TunableGroupAction
import io.github.kernelpilot.ui.components.TunableList
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.EemTunables
import io.github.kernelpilot.ui.nav.IoTunables
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.LocalMenuSettled
import io.github.kernelpilot.ui.nav.PrefetchChildren
import io.github.kernelpilot.ui.nav.PathBrowser
import io.github.kernelpilot.ui.nav.PpmTunables
import io.github.kernelpilot.ui.nav.Route
import io.github.kernelpilot.ui.nav.SchedulerTunables
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val kernelTabs = listOf(
    KernelPage.CPU to R.string.tab_cpu,
    KernelPage.GPU to R.string.tab_gpu,
    KernelPage.DDR to R.string.tab_ddr,
    KernelPage.IO to R.string.tab_io,
    KernelPage.MEMORY to R.string.tab_memory,
    KernelPage.SCHEDULER to R.string.tab_scheduler,
    KernelPage.MISC to R.string.tab_misc,
    KernelPage.CUSTOM to R.string.tab_custom,
)

@Composable
fun KernelSettingsScreen(modifier: Modifier = Modifier, initialTab: Int = KernelPage.CPU) {
    val memoryLabel = memoryTabLabel()
    val initialPage = kernelTabs.indexOfFirst { it.first == initialTab }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initialPage) { kernelTabs.size }
    ScreenScaffold(modifier = modifier, belowBar = {
        ExpressiveTabs(pager, kernelTabs.map { (page, label) -> if (page == KernelPage.DDR) memoryLabel else label })
    }) { pad ->
        val inner = PaddingValues(bottom = pad.calculateBottomPadding())
        HorizontalPager(pager, Modifier.padding(top = pad.calculateTopPadding()).fillMaxSize(), key = { kernelTabs[it].first }) { page ->
            val entrySettled = LocalMenuSettled.current
            val settled = remember(pager, page, entrySettled) {
                derivedStateOf { entrySettled.value && pager.settledPage == page && !pager.isScrollInProgress }
            }
            CompositionLocalProvider(LocalMenuSettled provides settled) {
                when (kernelTabs[page].first) {
                    KernelPage.CPU -> CpuSettingsTab(inner)
                    KernelPage.GPU -> GpuSettingsTab(inner)
                    KernelPage.DDR -> DdrTab(inner)
                    KernelPage.IO -> IoTab(inner)
                    KernelPage.MEMORY -> {
                        val vm = viewModel(key = "mem") {
                            TunablesViewModel("mem", restoreAdapters = { stored ->
                                Memory.zramSpecs(graph.io) + stored.filter { it.id.startsWith("vm.") }
                            }) { Memory.specs(graph.io) }
                        }
                        TunableList(vm, inner)
                    }
                    KernelPage.SCHEDULER -> SchedulerTab(inner)
                    KernelPage.MISC -> MiscTab(inner)
                    else -> CustomTab(inner)
                }
            }
        }
    }
}

@Composable
private fun MiscTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val sections by produceState<List<Pair<Int, Route>>>(emptyList(), root) {
        value = onLane(Lane.DISCOVERY) {
            buildList {
                if (Eem.available(graph.io)) add(R.string.eem_settings to EemTunables)
                if (MediaTek.ppmAvailable(graph.io)) add(R.string.ppm_settings to PpmTunables)
            }
        }
    }
    val vm = viewModel(key = "misc") {
        TunablesViewModel("misc") { Misc.specs(graph.io, KernelInfo.atLeast(5, 18)) }
    }
    TunableList(vm, pad, showEmpty = sections.isEmpty(), header = {
        itemsIndexed(sections, key = { _, (title, _) -> title }) { index, (title, route) ->
            Segment(index, sections.size, stringResource(title), onClick = { navigate(route) },
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
        }
    })
}

@Composable
fun EemTunablesScreen() {
    val vm = viewModel(key = "eem") { TunablesViewModel("eem") { Eem.specs(graph.io) } }
    SubmenuScaffold { pad -> TunableList(vm, pad, title = stringResource(R.string.eem_settings)) }
}

@Composable
fun PpmTunablesScreen() {
    val vm = viewModel(key = "ppm") { TunablesViewModel("ppm") { MediaTek.ppmSpecs(graph.io) } }
    SubmenuScaffold { pad -> TunableList(vm, pad, title = stringResource(R.string.ppm_settings)) }
}

@Composable
private fun IoTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val vm = viewModel(key = "io") { TunablesViewModel("io") { Block.schedulerSpecs(graph.io) } }
    val state by vm.state.collectAsStateWithLifecycle()
    var showHidden by rememberSaveable { mutableStateOf(false) }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val devices by produceState<List<String>?>(null, showHidden, root) {
        value = if (showHidden) graph.io.list("/sys/block") else null
    }
    val refreshing = remember(state.items) { state.items.any { it.availability == Availability.REFRESHING } }
    val active = remember(state.items) { state.items.filter { !it.value.isNullOrBlank() && it.value != "none" } }
    val activeNames = remember(active) { active.mapTo(HashSet()) { it.spec.group } }
    val hiddenNames = remember(devices, activeNames) { devices?.minus(activeNames) }
    val candidates = remember(active, hiddenNames) {
        (active.asSequence().map { it.spec.group } + hiddenNames.orEmpty().asSequence())
            .distinct().take(2).map(::IoTunables).toList()
    }
    PrefetchChildren(candidates, !state.loading && !refreshing)
    val queueLabel = stringResource(R.string.tunables)
    TunableList(vm, pad, emptyText = stringResource(R.string.no_block), visible = active, showEmpty = !refreshing, groupAction = { device ->
        TunableGroupAction(queueLabel, after = { true }) { navigate(IoTunables(device)) }
    }, footer = {
        if (refreshing && active.isEmpty()) return@TunableList
        item("hidden_devices", contentType = "device_toggle") {
            Spacer(Modifier.height(Space.l))
            Segment(0, 1, stringResource(R.string.hidden_io_devices),
                onClick = { showHidden = !showHidden },
                trailing = { Icon(if (showHidden) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null) })
            if (showHidden) Spacer(Modifier.height(Space.s))
        }
        if (showHidden) {
            when {
                hiddenNames == null -> item("hidden_loading") {
                    androidx.compose.material3.LinearProgressIndicator(Modifier.padding(horizontal = Space.gutter, vertical = Space.m))
                }
                hiddenNames.isEmpty() -> item("hidden_empty") {
                    Text(stringResource(R.string.no_hidden_io_devices), Modifier.padding(horizontal = Space.gutter, vertical = Space.s))
                }
                else -> itemsIndexed(hiddenNames, key = { _, name -> "hidden_$name" }) { index, name ->
                    val scheme = MaterialTheme.motionScheme
                    IoDeviceLink(index, hiddenNames.size, name, Modifier.animateItem(
                        fadeInSpec = scheme.defaultEffectsSpec(), placementSpec = scheme.defaultSpatialSpec(),
                        fadeOutSpec = scheme.fastEffectsSpec(),
                    )) { navigate(IoTunables(name)) }
                }
            }
        }
    })
}

@Composable
private fun IoDeviceLink(index: Int, count: Int, name: String, modifier: Modifier, open: () -> Unit) {
    Segment(index, count, name, modifier = modifier, supporting = stringResource(R.string.queue_tunables), onClick = open,
        trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
}

@Composable
private fun schedulerModel() =
    viewModel(key = "sched") {
        TunablesViewModel("sched", restoreAdapters = { Sched.restore(it) }) { Sched.specs(graph.io) + Cgroups.schedulerSpecs(graph.io) }
    }

@Composable
private fun SchedulerTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val vm = schedulerModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val groups = remember(state.items) {
        val populated = state.items.map { it.spec }
        val scheduler = Sched.Group.entries
            .filter { group -> group != Sched.Group.GENERAL && group != Sched.Group.EAS && populated.any { it.group == group.label } }
            .map { it.name to it.label }
        val cgroups = Cgroups.Category.entries
            .filter { it != Cgroups.Category.CPUSETS && populated.any(it::owns) }
            .map { it.name to it.title }
        scheduler + cgroups
    }
    val general = remember(state.items) {
        state.items.mapNotNull {
            when (it.spec.group) {
                Sched.Group.GENERAL.label -> it
                Sched.Group.EAS.label -> it.copy(spec = it.spec.copy(group = Sched.Group.GENERAL.label))
                else -> null
            }
        }
    }
    TunableList(vm, pad, visible = general, showEmpty = groups.isEmpty(), header = {
        if (groups.isNotEmpty()) {
            section(R.string.scheduler_categories)
            itemsIndexed(groups, key = { _, group -> group.first }) { index, (id, label) ->
                Segment(index, groups.size, label, onClick = { navigate(SchedulerTunables(id)) },
                    trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
            }
        }
    })
}

@Composable
fun SchedulerTunablesScreen(group: String) {
    val cgroup = Cgroups.Category.entries.firstOrNull { it.name == group && it != Cgroups.Category.CPUSETS }
    val category = Sched.Group.entries.firstOrNull { it.name == group }
    val title = cgroup?.title ?: category?.label ?: return
    val vm = schedulerModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val items = remember(state.items, group) {
        state.items.filter { if (cgroup != null) cgroup.owns(it.spec) else it.spec.group == category?.label }
            .map { if (category == Sched.Group.VENDOR) it.copy(spec = it.spec.copy(group = Sched.vendorSection(it.spec.path))) else it }
    }
    SubmenuScaffold { padding -> TunableList(vm, padding, visible = items, title = title) }
}

@Composable
private fun DdrTab(padding: PaddingValues) {
    val vm = viewModel(key = "ddr") { TunablesViewModel("ddr") { Bus.specs(graph.io, graph.monitor.busNodes()) } }
    TunableList(vm, padding)
}

@Composable
fun BusControlScreen(modifier: Modifier = Modifier) {
    KernelSettingsScreen(modifier = modifier, initialTab = KernelPage.DDR)
}

@Composable
fun IoTunablesScreen(device: String) {
    val vm = viewModel(key = "iotun_$device") {
        TunablesViewModel("iotun_$device", deps = { Block.dependencies(device) }) {
            Block.deviceSpecs(graph.io, device)
        }
    }
    SubmenuScaffold { pad ->
        TunableList(vm, pad, title = stringResource(R.string.tunables), context = device, header = {
            item { Notice(Icons.Rounded.Info, stringResource(R.string.iosched_note)) }
        })
    }
}

/** Paths a custom tunable may point at: kernel control filesystems only. */
fun validCustomPath(p: String): Boolean {
    val n = p.trim()
    if (!n.startsWith("/") || ".." in n.split('/') || n.contains('\n')) return false
    return listOf("/sys/", "/proc/sys/", "/dev/cpuset/", "/dev/stune/", "/dev/cpuctl/").any { n.startsWith(it) }
}

@Composable
private fun CustomTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val custom by graph.custom.state.collectAsStateWithLifecycle()
    val vm = viewModel(key = "custom") { TunablesViewModel("custom") { graph.custom.value.items.map { graph.customSpec(it.path, it.label) } } }
    LaunchedEffect(custom) { vm.refresh(rediscover = true) }
    var menu by rememberSaveable { mutableStateOf(false) }
    var entering by rememberSaveable { mutableStateOf(false) }
    var path by rememberSaveable { mutableStateOf("/sys/") }
    var removing by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    Box(Modifier.fillMaxSize()) {
        if (custom.items.isEmpty()) EmptyState(Icons.Rounded.Description, stringResource(R.string.no_custom_tunables), Modifier.fillMaxSize())
        else TunableList(vm, PaddingValues(bottom = pad.calculateBottomPadding() + 72.dp), footer = {
            item { Segment(0, 1, stringResource(R.string.remove_custom), onClick = { removing = true }, leading = { Icon(Icons.Rounded.Delete, null) }) }
        })
        Box(Modifier.align(Alignment.BottomEnd).padding(bottom = pad.calculateBottomPadding()).padding(Space.l)) {
            ExtendedFloatingActionButton(onClick = { menu = true }, icon = { Icon(Icons.Rounded.Add, null) }, text = { Text(stringResource(R.string.add_tunable)) })
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.enter_path)) }, leadingIcon = { Icon(Icons.Rounded.Keyboard, null) }, onClick = { menu = false; entering = true })
                DropdownMenuItem(text = { Text(stringResource(R.string.browse_kernel_files)) }, leadingIcon = { Icon(Icons.Rounded.Folder, null) }, onClick = { menu = false; navigate(PathBrowser("/sys")) })
            }
        }
    }
    if (entering) AppDialog(
        onDismissRequest = { entering = false }, title = { Text(stringResource(R.string.enter_path)) },
        text = { OutlinedTextField(path, { path = it }, singleLine = true, textStyle = AppTheme.ext.mono, supportingText = { Text(stringResource(R.string.custom_path_hint)) }) },
        confirmButton = {
            TextButton(enabled = validCustomPath(path), onClick = {
                entering = false
                scope.launch {
                    val p = path.trim()
                    val ok = withContext(Dispatchers.IO) { graph.io.read(p) != null }
                    if (!ok) snackbar.showSnackbar(graph.app.getString(R.string.custom_unreadable))
                    else graph.custom.update { c -> if (c.items.any { it.path == p }) c else c.copy(items = c.items + CustomTunable(p)) }
                }
            }) { Text(stringResource(R.string.add)) }
        },
        dismissButton = { TextButton(onClick = { entering = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (removing) AppDialog(onDismissRequest = { removing = false }, title = { Text(stringResource(R.string.remove_custom)) },
        text = {
            LazyColumn {
                itemsIndexed(custom.items) { i, c ->
                    Segment(i, custom.items.size, c.label, supporting = c.path, supportingMono = true, trailing = {
                        IconButton(onClick = {
                            scope.launch {
                                graph.custom.update { it.copy(items = it.items - c) }
                                graph.boot.update { it.copy(values = it.values - "custom:${c.path}") }
                            }
                        }) { Icon(Icons.Rounded.Delete, stringResource(R.string.delete)) }
                    })
                }
            }
        },
        confirmButton = { TextButton(onClick = { removing = false }) { Text(stringResource(R.string.done)) } })
}

/** Root file browser limited to kernel control filesystems, to pick custom tunables. */
@Composable
fun PathBrowserScreen(start: String) {
    var dir by rememberSaveable { mutableStateOf(start) }
    val nav = io.github.kernelpilot.ui.components.LocalNav.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val entries by produceState<List<Pair<String, Boolean>>?>(null, dir) {
        value = null
        value = withContext(Dispatchers.IO) {
            val r = graph.priv.run("cd ${io.github.kernelpilot.core.shell.q(dir)} && for f in *; do [ -e \"\$f\" ] || continue; if [ -d \"\$f\" ]; then echo \"d \$f\"; elif [ -f \"\$f\" ]; then echo \"f \$f\"; fi; done")
            if (r.ok) r.out.mapNotNull { l -> l.substringAfter(' ').takeIf { it.isNotEmpty() }?.let { it to l.startsWith("d") } }
            else graph.io.list(dir).map { n -> n to graph.io.file("$dir/$n").isDirectory }
        }
    }
    SubmenuScaffold { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s, bottom = pad.calculateBottomPadding() + Space.l)) {
            item { SubmenuHeading(stringResource(R.string.browse_kernel_files), dir) }
            if (dir.count { it == '/' } > 1) item { Segment(0, 1, "..", onClick = { dir = dir.substringBeforeLast('/') }, leading = { Icon(Icons.Rounded.Folder, null) }) }
            val list = entries.orEmpty()
            itemsIndexed(list, key = { _, e -> e.first }) { i, (name, isDir) ->
                Segment(i, list.size, name, leading = { Icon(if (isDir) Icons.Rounded.Folder else Icons.Rounded.Description, null) }, onClick = {
                    val p = "$dir/$name"
                    if (isDir) dir = p
                    else if (!validCustomPath(p)) scope.launch { snackbar.showSnackbar(graph.app.getString(R.string.custom_path_hint)) }
                    else scope.launch {
                        graph.custom.update { c -> if (c.items.any { it.path == p }) c else c.copy(items = c.items + CustomTunable(p)) }
                        snackbar.showSnackbar(graph.app.getString(R.string.custom_added, name))
                        nav.back()
                    }
                })
            }
        }
    }
}
