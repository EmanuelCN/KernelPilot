package io.github.kernelpilot.ui.screens

import androidx.compose.animation.EnterExitState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.MemoryFlush
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Panel
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.TunableGroupAction
import io.github.kernelpilot.ui.components.TunableGroupCard
import io.github.kernelpilot.ui.components.TunableList
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.EemTunables
import io.github.kernelpilot.ui.nav.IoTunables
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.LocalMenuSettled
import io.github.kernelpilot.ui.nav.PrefetchChildren
import io.github.kernelpilot.ui.nav.PpmTunables
import io.github.kernelpilot.ui.nav.Route
import io.github.kernelpilot.ui.nav.SchedulerTunables
import io.github.kernelpilot.ui.kernelSectionSpecs
import io.github.kernelpilot.ui.theme.Space

internal val kernelTabs = listOf(
    KernelPage.CPU to R.string.tab_cpu,
    KernelPage.GPU to R.string.tab_gpu,
    KernelPage.DISPLAY to R.string.tab_display,
    KernelPage.IO to R.string.tab_io,
    KernelPage.DDR to R.string.tab_memory_hw,
    KernelPage.MEMORY to R.string.tab_memory,
    KernelPage.SCHEDULER to R.string.tab_scheduler,
    KernelPage.MISC to R.string.tab_misc,
    KernelPage.CUSTOM to R.string.tab_custom,
)

@Composable
fun KernelSettingsScreen(modifier: Modifier = Modifier, initialTab: Int = KernelPage.CPU) {
    val initialPage = kernelTabs.indexOfFirst { it.first == initialTab }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initialPage) { kernelTabs.size }
    ScreenScaffold(modifier = modifier, belowBar = {
        ExpressiveTabs(pager, kernelTabs.map { it.second })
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
                    KernelPage.DDR -> MemoryHardwareTab(inner)
                    KernelPage.IO -> IoTab(inner)
                    KernelPage.MEMORY -> MemoryTab(inner)
                    KernelPage.SCHEDULER -> SchedulerTab(inner)
                    KernelPage.MISC -> MiscTab(inner)
                    else -> {
                        // Start foreground reads during entry, never for a neighboring page being composed.
                        val transition = LocalNavAnimatedContentScope.current.transition
                        val visible = transition.targetState == EnterExitState.Visible
                        val selected = visible && pager.settledPage == page
                        if (kernelTabs[page].first == KernelPage.DISPLAY) {
                            DisplayRefreshRateTab(inner, selected, visible && pager.currentPage == page)
                        } else CustomTab(inner, visible && pager.currentPage == page)
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryTab(pad: PaddingValues) {
    val vm = viewModel(key = "mem") {
        TunablesViewModel("mem", restoreAdapters = { stored ->
            Memory.zramSpecs(graph.io) + stored.filter { it.id.startsWith("vm.") }
        }) { graph.kernelSectionSpecs("mem") }
    }
    // Keep the first key stable while root resolves. Inserting a header above
    // existing rows makes LazyColumn preserve the old first row instead.
    TunableList(vm, pad, showEmpty = false, header = {
        item(R.string.flush_memory) { MemoryCleanupPanel() }
    })
}

@Composable
private fun MemoryCleanupPanel() {
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val flush = graph.memoryFlush
    val busy by flush.busy.collectAsStateWithLifecycle()
    val report by flush.report.collectAsStateWithLifecycle()
    var confirm by rememberSaveable { mutableStateOf(false) }
    val enabled = root == RootState.GRANTED && !busy

    Panel(stringResource(R.string.memory_cleanup), Icons.Rounded.Memory,
        modifier = Modifier.padding(horizontal = Space.gutter, vertical = Space.xs)) {
        val latest = report
        if (!busy && latest != null) {
            MemoryCleanupReport(latest)
        } else {
            val hint = when (root) {
                RootState.GRANTED, RootState.UNKNOWN, RootState.CHECKING -> R.string.flush_memory_summary
                else -> R.string.root_required_message
            }
            Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Button(onClick = { confirm = true }, enabled = enabled, shapes = ButtonDefaults.shapes(),
            modifier = Modifier.padding(top = Space.m).fillMaxWidth()) {
            if (busy) CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = Space.xxs)
            else Icon(Icons.Rounded.CleaningServices, null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(if (busy) R.string.flush_memory_running else R.string.flush_memory))
        }
    }
    if (confirm && enabled) ConfirmMemoryCleanup(
        onDismiss = { confirm = false },
        onConfirm = {
            confirm = false
            flush.request(graph.scope)
        },
    )
}

@Composable
internal fun MemoryCleanupReport(latest: MemoryFlush.Report) {
    val delta = latest.changeMiB
    Text(
        if (delta == null) stringResource(R.string.flush_memory_no_reading)
        else stringResource(R.string.flush_memory_change, requireNotNull(latest.beforeMiB), requireNotNull(latest.afterMiB), delta),
        style = MaterialTheme.typography.titleMediumEmphasized, color = MaterialTheme.colorScheme.primary,
    )
    val processes = latest.apps.processes?.let { pluralStringResource(R.plurals.flush_memory_processes, it, it) }
        ?: stringResource(R.string.flush_memory_processes_unknown)
    val cards = latest.apps.cards?.let { pluralStringResource(R.plurals.flush_memory_cards, it, it) }
        ?: stringResource(R.string.flush_memory_cards_unknown)
    val cache = stringResource(when (latest.cache) {
        MemoryFlush.Cache.REQUESTED -> R.string.flush_memory_requested
        MemoryFlush.Cache.NO_ROOT -> R.string.root_required_message
        MemoryFlush.Cache.UNAVAILABLE -> R.string.flush_memory_unavailable
        MemoryFlush.Cache.UNCONFIRMED -> R.string.flush_memory_unconfirmed
        MemoryFlush.Cache.FAILED -> R.string.flush_memory_failed
    })
    Text("$processes · $cards\n$cache", modifier = Modifier.padding(top = Space.xs),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ConfirmMemoryCleanup(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.flush_memory)) },
        text = { Text(stringResource(R.string.flush_memory_prompt)) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { Button(onClick = onConfirm) { Text(stringResource(R.string.flush_memory)) } },
    )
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
        TunablesViewModel("misc") { graph.kernelSectionSpecs("misc") }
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
    val vm = viewModel(key = "eem") { TunablesViewModel("eem") { graph.kernelSectionSpecs("eem") } }
    SubmenuScaffold { pad -> TunableList(vm, pad, title = stringResource(R.string.eem_settings)) }
}

@Composable
fun PpmTunablesScreen() {
    val vm = viewModel(key = "ppm") { TunablesViewModel("ppm") { graph.kernelSectionSpecs("ppm") } }
    SubmenuScaffold { pad -> TunableList(vm, pad, title = stringResource(R.string.ppm_settings)) }
}

@Composable
private fun IoTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val vm = viewModel(key = Block.IO_MENU_SECTION) {
        TunablesViewModel(Block.IO_MENU_SECTION) { Block.menuSchedulerSpecs(graph.io) }
    }
    val state by vm.state.collectAsStateWithLifecycle()
    val refreshing = remember(state.items) { state.items.any { it.availability == Availability.REFRESHING } }
    val candidates = remember(state.items) {
        state.items.take(2).map { IoTunables(it.spec.group) }
    }
    PrefetchChildren(candidates, !state.loading && !refreshing)
    val queueLabel = stringResource(R.string.tunables)
    TunableList(vm, pad, emptyText = stringResource(R.string.no_block), groupAction = { device ->
        TunableGroupAction(queueLabel, after = { true }) { navigate(IoTunables(device)) }
    })
}

@Composable
private fun schedulerModel() =
    viewModel(key = "sched") {
        TunablesViewModel("sched", restoreAdapters = { Sched.restore(it) }) { graph.kernelSectionSpecs("sched") }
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

private val hardwareStateGroups = setOf("DDR", "LLCC", "L3", "Secondary L3")

@Composable
private fun MemoryHardwareTab(padding: PaddingValues) {
    val vm = viewModel(key = "ddr") { TunablesViewModel("ddr") { graph.kernelSectionSpecs("ddr") } }
    val state by vm.state.collectAsStateWithLifecycle()
    val ordered = remember(state.items) {
        val settings = state.items
        if (settings.none { it.spec.id.startsWith("ufs:") }) settings
        else settings.sortedBy {
            when {
                it.spec.id.startsWith("ufs:") -> 0
                it.spec.group == "DDR" -> 1
                else -> 2
            }
        }
    }
    TunableList(
        vm,
        padding,
        visible = ordered,
        groupCard = { group, items ->
            if (group !in hardwareStateGroups) null
            else {
                val readOnly = items.filter { it.spec.readOnly || it.availability == Availability.READ_ONLY }
                if (readOnly.size < 2) null
                else {
                    val readOnlyIds = readOnly.mapTo(HashSet()) { it.spec.id }
                    val remaining = items.filterNot { it.spec.id in readOnlyIds }
                    TunableGroupCard(remaining = remaining) { firstInList ->
                        HardwareStateCard(
                            domain = group,
                            items = readOnly,
                            firstInList = firstInList,
                            hasFollowingRows = remaining.isNotEmpty(),
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun hardwareStateLabel(item: io.github.kernelpilot.kernel.Tunable): String = when {
    item.spec.id.endsWith(".current") && item.spec.label == "Aggregated frequency vote" ->
        stringResource(R.string.bus_aggregated_freq)
    item.spec.id.endsWith(".hw_min") || item.spec.label == "Hardware minimum" ->
        stringResource(R.string.bus_min_freq)
    item.spec.id.endsWith(".hw_max") || item.spec.label == "Hardware maximum" ->
        stringResource(R.string.bus_max_freq)
    else -> item.spec.label
}

@Composable
private fun HardwareStateCard(
    domain: String,
    items: List<io.github.kernelpilot.kernel.Tunable>,
    firstInList: Boolean,
    hasFollowingRows: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val domainTitle = if (domain == "DDR") stringResource(R.string.tab_ddr) else domain
    Surface(
        modifier = Modifier.fillMaxWidth()
            .padding(horizontal = Space.gutter)
            .padding(
                top = if (firstInList) Space.xs else Space.xl,
                bottom = if (hasFollowingRows) Space.s else Space.xs,
            ),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surfaceContainerHigh,
        contentColor = colors.onSurface,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "$domainTitle · ${stringResource(R.string.ddr_hardware_state)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                    Text(
                        stringResource(R.string.read_only),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            items.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    row.forEachIndexed { index, item ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            Text(
                                hardwareStateLabel(item),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                item.display,
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                ),
                                color = if (index == 0) colors.primary else colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
fun BusControlScreen(modifier: Modifier = Modifier) {
    KernelSettingsScreen(modifier = modifier, initialTab = KernelPage.DDR)
}

@Composable
fun IoTunablesScreen(device: String) {
    val vm = viewModel(key = "iotun_$device") {
        TunablesViewModel("iotun_$device", deps = { Block.dependencies(device) }) {
            graph.kernelSectionSpecs("iotun_$device")
        }
    }
    SubmenuScaffold { pad ->
        TunableList(vm, pad, title = stringResource(R.string.tunables), context = device, header = {
            item { Notice(Icons.Rounded.Info, stringResource(R.string.iosched_note)) }
        })
    }
}
