package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.LocalTunableTarget
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.TweakTarget
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private data class SearchRow(
    val title: String, val subtitle: String, val target: TweakTarget, val terms: String,
) {
    val normalizedTitle = normalize(title)
    val searchable = normalize("$title $subtitle $terms")
}

private val separators = Regex("[^\\p{L}\\p{N}]+")
private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace(separators, " ").trim()

private data class SearchSection(val key: String, val title: Int, val aliases: String)
private val sections = listOf(
    SearchSection("cpu", R.string.tab_cpu, "processor cpufreq governor min max frequency clock"),
    SearchSection("gpu", R.string.tab_gpu, "graphics kgsl mali gpufreq opp min max frequency load"),
    SearchSection("io", R.string.tab_io, "storage block queue disk iosched"),
    SearchSection("mem", R.string.tab_memory, "vm virtual memory zram swap swappiness dirty pages"),
    SearchSection("sched", R.string.tab_scheduler, "scheduler eas walt schedtune uclamp"),
    SearchSection("misc", R.string.tab_misc, "tcp congestion usb"),
    SearchSection("custom", R.string.tab_custom, "custom paths"),
    SearchSection("ddr", R.string.ddr_settings, "dram memory bus bandwidth dvfs"),
)

@Composable
fun TweakSearchScreen() {
    val navigate = LocalNavigate.current
    val focus = LocalFocusManager.current
    val motion = MaterialTheme.motionScheme
    var query by rememberSaveable { mutableStateOf("") }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val custom by graph.custom.state.collectAsStateWithLifecycle()
    val titles = sections.associate { it.key to stringResource(it.title) }
    val eemTitle = stringResource(R.string.eem_settings)
    val ppmTitle = stringResource(R.string.ppm_settings)
    val staticRows = remember(titles) {
        sections.map { SearchRow(titles.getValue(it.key), "", TweakTarget(it.key), it.aliases) }
    }
    val rows by produceState(staticRows, root, custom, staticRows) {
        val granted = root == RootState.GRANTED
        value = staticRows
        value = withContext(Dispatchers.Default) {
            val metadata = graph.sections.searchable(granted) +
                ("custom" to custom.items.map { graph.customSpec(it.path, it.label) })
            staticRows + metadata.flatMap { (section, specs) ->
                specs.map { spec ->
                    val path = spec.note?.let { "$it · " }.orEmpty() + spec.path
                    val aliases = sections.firstOrNull { it.key == section }?.aliases.orEmpty()
                    val title = when (section) {
                        "eem" -> eemTitle
                        "ppm" -> ppmTitle
                        else -> titles[section].orEmpty()
                    }
                    val terms = listOf(spec.group, spec.id, title, aliases).joinToString(" ")
                    SearchRow(spec.label, path, target(section, spec), terms)
                }
            }.distinctBy { it.target }
        }
    }
    val results = remember(query, rows) {
        val normalized = normalize(query)
        if (normalized.isEmpty()) staticRows else {
            val words = normalized.split(' ')
            val buckets = Array(4) { ArrayList<SearchRow>() }
            for (row in rows) {
                if (!words.all(row.searchable::contains)) continue
                val rank = when {
                    row.normalizedTitle == normalized -> 0
                    row.normalizedTitle.startsWith(normalized) -> 1
                    row.normalizedTitle.contains(normalized) -> 2
                    else -> 3
                }
                if (buckets[rank].size < 80) buckets[rank].add(row)
            }
            buckets.asSequence().flatten().take(80).toList()
        }
    }
    ScreenScaffold { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding())) {
            OutlinedTextField(query, { query = it.take(160) }, modifier = Modifier.fillMaxWidth()
                .padding(horizontal = Space.gutter, vertical = Space.s), singleLine = true,
                label = { Text(stringResource(R.string.tweak_search_hint)) },
                leadingIcon = { Icon(Icons.Rounded.Search, null) })
            Box(Modifier.weight(1f)) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = pad.calculateBottomPadding() + Space.l)) {
                    itemsIndexed(results, key = { _, row -> row.target.toString() }) { index, row ->
                        Segment(index, results.size, row.title, supporting = row.subtitle.takeIf { it.isNotEmpty() },
                            modifier = Modifier.animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec()),
                            onClick = { focus.clearFocus(); navigate(row.target) })
                    }
                }
                if (results.isEmpty()) {
                    EmptyState(Icons.Rounded.SearchOff, stringResource(R.string.tweak_search_empty), Modifier.fillMaxSize())
                }
            }
        }
    }
}

private fun target(section: String, spec: TunableSpec): TweakTarget {
    if (section == "sched") {
        val cgroup = Cgroups.Category.entries.firstOrNull { it != Cgroups.Category.CPUSETS && it.owns(spec) }
        val scheduler = Sched.Group.entries.firstOrNull {
            it != Sched.Group.GENERAL && it != Sched.Group.EAS && it.label == spec.group
        }
        return TweakTarget(section, spec.id, cgroup?.name ?: scheduler?.name)
    }
    if (section == "cpu" && Cgroups.Category.CPUSETS.owns(spec)) return TweakTarget("cgroups", spec.id)
    return TweakTarget(section, spec.id)
}

@Composable
fun TweakTargetScreen(target: TweakTarget) = CompositionLocalProvider(LocalTunableTarget provides target.id) {
    val key = target.section
    when {
        target.group != null && key == "sched" -> SchedulerTunablesScreen(target.group)
        key == "eem" || key == "misc" && target.id?.startsWith("eem:") == true -> EemTunablesScreen()
        key == "ppm" || key == "gpu" && target.id?.startsWith("mtk.ppm.") == true -> PpmTunablesScreen()
        key == "ddr" -> BusControlScreen()
        key == "corectl" -> CoreControlScreen()
        key == "cgroups" -> CgroupsScreen()
        key.startsWith("gov_") -> GovernorParamsScreen(key.removePrefix("gov_"))
        key.startsWith("iotun_") -> IoTunablesScreen(key.removePrefix("iotun_"))
        else -> KernelSettingsScreen(initialTab = when (key) {
            "cpu" -> KernelPage.CPU
            "gpu" -> KernelPage.GPU
            "mem" -> KernelPage.MEMORY
            "sched" -> KernelPage.SCHEDULER
            "misc" -> KernelPage.MISC
            "custom" -> KernelPage.CUSTOM
            else -> KernelPage.IO
        })
    }
}
