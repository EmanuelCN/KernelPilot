package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.theme.Space
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.CenterEmptyListItem
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.TunableGroupAction
import io.github.kernelpilot.ui.components.TunableList
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.CgroupsRoute
import io.github.kernelpilot.ui.nav.CoreControl
import io.github.kernelpilot.ui.nav.GovernorParams
import io.github.kernelpilot.ui.nav.GovernorProfilesRoute
import io.github.kernelpilot.ui.nav.LocalNavigate
import kotlinx.coroutines.launch

private val arrow: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) }

@Composable
fun CpuSettingsTab(pad: PaddingValues) {
    val navigate = LocalNavigate.current
    val vm = viewModel(key = "cpu") {
        TunablesViewModel("cpu") { graph.topology().clusters.flatMap(Cpu::freqSpecs) + Cgroups.specs(graph.io, Cgroups.Category.CPUSETS) }
    }
    val state by vm.state.collectAsStateWithLifecycle()
    val topology by produceState<io.github.kernelpilot.kernel.CpuTopology?>(null) { value = graph.topology() }
    val clusters = topology?.clusters.orEmpty().associateBy(Cpu::clusterGroup)
    val label = stringResource(R.string.governor_parameters)
    val cpusets = state.items.any { it.raw != null && Cgroups.Category.CPUSETS.owns(it.spec) }
    val cpuItems = state.items.filterNot { Cgroups.Category.CPUSETS.owns(it.spec) }
    TunableList(vm, pad, emptyText = stringResource(R.string.no_cpufreq), visible = cpuItems, groupAction = { group ->
        clusters[group]?.let { cluster ->
            TunableGroupAction(label, after = { it.spec.id == "cpu.${cluster.key}.gov" }) { navigate(GovernorParams(cluster.key)) }
        }
    }, footer = {
        section(R.string.miscellaneous)
        val misc = listOf(R.string.governor_profiles to GovernorProfilesRoute, R.string.core_control to CoreControl) +
            if (cpusets) listOf(R.string.cpusets to CgroupsRoute) else emptyList()
        itemsIndexed(misc, key = { _, m -> "misc_${m.first}" }) { i, (title, route) ->
            Segment(i, misc.size, stringResource(title), onClick = { navigate(route) }, trailing = arrow)
        }
    })
}

@Composable
fun GovernorParamsScreen(clusterKey: String) {
    val vm = viewModel(key = "gov_$clusterKey") {
        suspend fun cluster() = graph.topology().clusters.firstOrNull { it.key == clusterKey }
        TunablesViewModel("gov_$clusterKey", deps = { cluster()?.let(Cpu::governorDependencies).orEmpty() }) {
            cluster()?.let { Cpu.governorSpecs(graph.io, it) } ?: emptyList()
        }
    }
    val topology by produceState<io.github.kernelpilot.kernel.CpuTopology?>(null) { value = graph.topology() }
    val subtitle = topology?.clusters?.firstOrNull { it.key == clusterKey }?.let(Cpu::clusterGroup)
    SubmenuScaffold { pad ->
        TunableList(vm, pad, title = stringResource(R.string.governor_parameters), context = subtitle, emptyText = stringResource(R.string.no_governor_params), header = {
            item { Notice(Icons.Rounded.Info, stringResource(R.string.governor_params_note)) }
        })
    }
}

@Composable
fun CoreControlScreen() {
    val vm = viewModel(key = "corectl") {
        // core_ctl dirs follow CPU hotplug, so online state changes mean rediscovery.
        TunablesViewModel("corectl", deps = { graph.topology().possible.map(Cpu::onlinePath) }) {
            val t = graph.topology(); Cpu.hotplugSpecs(graph.io, t) + Cpu.coreCtlSpecs(graph.io, t)
        }
    }
    SubmenuScaffold { pad ->
        TunableList(vm, pad, title = stringResource(R.string.core_control), emptyText = stringResource(R.string.no_hotplug), header = {
            item { Notice(Icons.Rounded.Info, stringResource(R.string.hotplug_note)) }
        })
    }
}

@Composable
fun CgroupsScreen() {
    val vm = viewModel(key = "cgroups") { TunablesViewModel("cgroups") { Cgroups.specs(graph.io, Cgroups.Category.CPUSETS) } }
    SubmenuScaffold { pad ->
        TunableList(vm, pad, title = stringResource(R.string.cpusets), emptyText = stringResource(R.string.no_cgroups))
    }
}

@Composable
fun GpuSettingsTab(pad: PaddingValues) {
    val vm = viewModel(key = "gpu") {
        TunablesViewModel("gpu") { Gpu.controlSpecs(graph.io, graph.monitor.gpuNodes()) }
    }
    TunableList(vm, pad, emptyText = stringResource(R.string.no_gpu))
}

/** Saves the governor and its parameters of every cluster under a name, and applies them back. */
@Composable
fun GovernorProfilesScreen() {
    val profiles by graph.governorProfiles.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    var naming by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    SubmenuScaffold(floatingActionButton = {
        ExtendedFloatingActionButton(onClick = { name = ""; naming = true }, icon = { Icon(Icons.Rounded.Add, null) }, text = { Text(stringResource(R.string.save_current)) })
    }) { pad ->
        val list = profiles.profiles.entries.toList()
        LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = pad.calculateTopPadding() + Space.s, bottom = pad.calculateBottomPadding() + if (list.isEmpty()) 0.dp else 96.dp),
            verticalArrangement = if (list.isEmpty()) CenterEmptyListItem else Arrangement.Top) {
            item { SubmenuHeading(stringResource(R.string.governor_profiles)) }
            item { Notice(Icons.Rounded.Info, stringResource(R.string.governor_profiles_note)) }
            if (list.isEmpty()) item { EmptyState(Icons.Rounded.Tune, stringResource(R.string.no_governor_profiles)) }
            itemsIndexed(list, key = { _, e -> e.key }) { i, (n, values) ->
                Segment(i, list.size, n, supporting = stringResource(R.string.n_values, values.size), onClick = {
                    scope.launch {
                        val specs = graph.discoverAll().associateBy { it.id }
                        var ok = 0; var bad = 0
                        graph.tunables.applyAll(values.mapNotNull { (id, v) -> specs[id]?.let { it to v } }) { _, o -> if (o is WriteOutcome.Applied) ok++ else bad++ }
                        snackbar.showSnackbar(graph.app.getString(R.string.profile_apply_result, n, ok, bad + values.size - ok - bad))
                    }
                }, trailing = { IconButton(onClick = { deleting = n }) { Icon(Icons.Rounded.Delete, stringResource(R.string.delete)) } })
            }
        }
    }
    if (naming) AppDialog(
        onDismissRequest = { naming = false }, title = { Text(stringResource(R.string.save_current)) },
        text = { OutlinedTextField(name, { name = it.take(40) }, singleLine = true, label = { Text(stringResource(R.string.name)) }) },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                naming = false
                scope.launch {
                    val t = graph.topology()
                    val specs = t.clusters.flatMap { c -> Cpu.freqSpecs(c).filter { it.id.endsWith(".gov") } + Cpu.governorSpecs(graph.io, c) }
                    val values = graph.tunables.load(specs).mapNotNull { tt -> tt.value?.let { tt.spec.id to it } }.toMap()
                    graph.governorProfiles.update { it.copy(profiles = it.profiles + (name.trim() to values)) }
                }
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = { naming = false }) { Text(stringResource(R.string.cancel)) } },
    )
    deleting?.let { n ->
        AppDialog(onDismissRequest = { deleting = null }, title = { Text(stringResource(R.string.delete_confirm, n)) },
            confirmButton = { TextButton(onClick = { scope.launch { graph.governorProfiles.update { it.copy(profiles = it.profiles - n) } }; deleting = null }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
