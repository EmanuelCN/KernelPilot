package io.github.kernelpilot.ui.search

import android.content.res.Configuration
import androidx.core.os.ConfigurationCompat
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.ui.kernelSearchSections
import io.github.kernelpilot.ui.kernelSectionSpecs
import io.github.kernelpilot.ui.nav.*
import io.github.kernelpilot.ui.validCustomPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SearchSnapshot(
    val entries: List<SearchEntry>,
    private val deviceTiers: Map<String, Boolean> = emptyMap(),
) {
    private val keys = entries.mapTo(HashSet()) { it.key }
    fun contains(entry: SearchEntry, hasRoot: Boolean) =
        entry.key in keys && (deviceTiers[entry.key]?.let { it == hasRoot } ?: true)
}

/** Process-wide metadata. Each publisher replaces just its own partition. */
internal class AppSearchIndex(private val graph: AppGraph) {
    private data class Partition(val entries: List<SearchEntry>, val rooted: Boolean?)
    private val partitions = linkedMapOf<String, Partition>()
    private val _index = MutableStateFlow(SearchSnapshot(emptyList()))
    val index = _index.asStateFlow()
    private val locale = MutableStateFlow(ConfigurationCompat.getLocales(graph.app.resources.configuration))
    private val rootTier = graph.priv.state.map { state ->
        when (state) {
            RootState.UNKNOWN, RootState.CHECKING -> null
            else -> state == RootState.GRANTED
        }
    }.distinctUntilChanged()

    fun configurationChanged(config: Configuration) {
        locale.value = ConfigurationCompat.getLocales(config)
    }

    fun isCurrent(entry: SearchEntry): Boolean = index.value.contains(entry, graph.priv.isRoot)

    private fun publish(key: String, entries: List<SearchEntry>, rooted: Boolean? = null) = synchronized(partitions) {
        if (rooted != null && rooted != graph.priv.isRoot) return@synchronized
        if (entries.isEmpty()) {
            if (partitions.remove(key) == null) return@synchronized
        } else {
            partitions[key] = Partition(entries, rooted)
        }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val entries = LinkedHashMap<String, SearchEntry>()
        val deviceTiers = HashMap<String, Boolean>()
        for ((rows, rooted) in partitions.values) {
            for (row in rows) {
                if (entries.putIfAbsent(row.key, row) == null && rooted != null) deviceTiers[row.key] = rooted
            }
        }
        _index.value = SearchSnapshot(entries.values.toList(), deviceTiers)
    }

    init {
        graph.scope.launch {
            val monitoring = graph.settings.observe { prefs ->
                (prefs[Settings.batteryService.key] ?: Settings.batteryService.default) ||
                    (prefs[Settings.tempNotification.key] ?: Settings.tempNotification.default)
            }.distinctUntilChanged()
            combine(monitoring,
                graph.kernelSource.state.map { it.kernel != null }.distinctUntilChanged(), locale,
            ) { batteryService, kernelConfig, _ -> batteryService to kernelConfig }.collectLatest { (service, config) ->
                publish("conditional", graph.deviceSettingEntries(service, config))
            }
        }
        graph.scope.launch {
            locale.collectLatest { publish("app", graph.appSearchEntries()) }
        }
        graph.scope.launch {
            combine(
                graph.propertyEditor.snapshot.map { rows -> rows?.map { it.name } }.distinctUntilChanged(), locale,
            ) { names, _ -> names.orEmpty() }.collectLatest { names ->
                val title = graph.app.getString(R.string.nav_props)
                publish("properties", names.map { name ->
                    SearchEntry(name, SearchCategory.TOOLS, SearchLanding(PropsRoute, anchor = "property", detail = name),
                        title, queryRequired = true)
                })
            }
        }
        graph.scope.launch {
            combine(graph.profiles.state.map { it.profiles.map { profile -> profile.name } }.distinctUntilChanged(),
                graph.governorProfiles.state.map { it.profiles.keys }.distinctUntilChanged(), locale,
            ) { profiles, governors, _ -> profiles to governors }.collectLatest { (profiles, governors) ->
                val title = graph.app.getString(R.string.nav_profiles)
                val governorTitle = graph.app.getString(R.string.governor_profiles)
                publish("profiles", profiles.map {
                    SearchEntry(it, SearchCategory.PROFILES, SearchLanding(ProfileEditor(it)), title,
                        keywords = "per app profile")
                } + governors.map {
                    SearchEntry(it, SearchCategory.PROFILES, SearchLanding(GovernorProfilesRoute, anchor = it),
                        "$title / $governorTitle", keywords = "cpu governor profile")
                })
            }
        }
        graph.scope.launch {
            combine(graph.scripts.revision, locale) { revision, _ -> revision }.collectLatest {
                val scripts = withContext(Dispatchers.IO) { graph.scripts.list() }
                val title = graph.app.getString(R.string.nav_scripts)
                publish("scripts", scripts.map {
                    SearchEntry(it.name, SearchCategory.TOOLS, SearchLanding(ScriptEditor(it.name)), title,
                        keywords = "shell script")
                })
            }
        }
        graph.scope.launch {
            graph.activityVisible.filter { it }.first()
            combine(rootTier, graph.custom.state, graph.sections.searchGeneration, locale) { granted, custom, _, _ ->
                granted to custom.items
            }.collectLatest { (granted, items) ->
                if (granted == null) return@collectLatest
                val specs = onLane(Lane.DISCOVERY) {
                    val paths = items.map { it.path }.filter(::validCustomPath)
                    val canonical = graph.io.canonicalPaths(paths)
                    val readable = graph.io.scan(canonical.values.filter(::validCustomPath).distinct())
                        .filter { it.readable }.mapTo(HashSet()) { it.path }
                    items.mapNotNull { item ->
                        val node = canonical[item.path] ?: return@mapNotNull null
                        if (node !in readable || graph.io.guard.quarantined(node) || graph.io.guard.quarantined(item.path)) null
                        else graph.customSpec(item.path, item.label)
                    }
                }
                publish("custom", graph.kernelSearchEntries("custom", specs), granted)
            }
        }
        graph.scope.launch {
            graph.activityVisible.filter { it }.first()
            combine(rootTier, graph.sections.searchGeneration, locale) { granted, epoch, config ->
                Triple(granted, epoch, config)
            }.collectLatest { (granted, _, _) ->
                synchronized(partitions) {
                    val removed = partitions.entries.removeAll { (key, partition) ->
                        key.startsWith("kernel:") || key == "hardware" ||
                            key == "custom" && partition.rooted != granted
                    }
                    if (removed) publishSnapshot()
                }
                if (granted != null) indexKernel(granted)
            }
        }
    }

    private suspend fun indexKernel(rooted: Boolean) {
        val sections = graph.sections
        val identity = sections.identity()
        val cached = sections.searchableSnapshots(rooted, identity)
        val seen = HashMap<String, List<TunableSpec>>()
        fun replace(key: String, specs: List<TunableSpec>) {
            if (graph.priv.isRoot == rooted && seen.put(key, specs) != specs) {
                publish("kernel:$key", graph.kernelSearchEntries(key, specs), rooted)
            }
        }
        suspend fun refresh(key: String, useSnapshot: Boolean, forceDiscovery: Boolean = false) {
            val live = if (forceDiscovery) null else sections.searchableLive(key, rooted, identity)
            val specs = live ?: safelyDiscover {
                graph.io.batch {
                    val discovered = cached[key]?.takeIf { useSnapshot } ?: graph.kernelSectionSpecs(key)
                    if (key == "cpu") verifiedCpuSpecs(discovered) else discovered
                }
            }
            replace(key, specs.filterNot { graph.io.guard.quarantined(it.path) })
        }

        // Snapshot hits are useful before individual discovery jobs finish.
        for ((key, specs) in cached) {
            if (key != "cpu") replace(key, sections.searchableLive(key, rooted, identity)
                ?: specs.filterNot { graph.io.guard.quarantined(it.path) })
        }
        val changesAtStart = sections.searchChanges.value
        val topology = onLane(Lane.DISCOVERY) { graph.topology() }
        val blocks = onLane(Lane.DISCOVERY) { graph.io.list("/sys/block") }
        suspend fun publishHardware() {
            val entries = onLane(Lane.DISCOVERY) { graph.hardwareSearchEntries(rooted, topology, blocks.isNotEmpty()) }
            publish("hardware", entries, rooted)
        }
        publishHardware()
        val keys = kernelSearchSections + topology.clusters.map { "gov_${it.key}" } + blocks.map { "iotun_$it" }
        for (key in keys) {
            val invalidated = changesAtStart[key]?.invalidated == true
            onLane(Lane.DISCOVERY) { refresh(key, useSnapshot = !invalidated, forceDiscovery = invalidated) }
        }
        var previous = changesAtStart
        sections.searchChanges.collect { changes ->
            for ((key, change) in changes) {
                if (previous[key] == change) continue
                onLane(Lane.DISCOVERY) { refresh(key, useSnapshot = false, forceDiscovery = change.invalidated) }
                if (key == "mem" && change.invalidated) publishHardware()
            }
            previous = changes
        }
    }

    /** Topology describes policies. Individual control files can still be absent on a policy. */
    private suspend fun verifiedCpuSpecs(specs: List<TunableSpec>): List<TunableSpec> {
        val fields = specs.filter { it.id.startsWith("cpu.") }.map { it.path }
        val present = graph.io.scan(fields).filter { it.readable }.mapTo(HashSet()) { it.path }
        return specs.filter { !it.id.startsWith("cpu.") || it.path in present }
    }

    private suspend fun safelyDiscover(block: suspend () -> List<TunableSpec>): List<TunableSpec> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("KernelPilot", "Search discovery failed", e)
        emptyList()
    }
}
