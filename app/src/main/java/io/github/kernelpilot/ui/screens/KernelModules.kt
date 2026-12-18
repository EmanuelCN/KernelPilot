package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Hardware
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.KernelModules
import io.github.kernelpilot.kernel.KernelModules.Presence
import io.github.kernelpilot.kernel.KernelModules.Sort
import io.github.kernelpilot.kernel.KernelModules.Status
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.FilterMenu
import io.github.kernelpilot.ui.components.ToolbarButton
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.KeyValue
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ResultTransition
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.searchAnchor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class KernelModulesModel : ViewModel() {
    private val repository = graph.kernelModules
    var inventory by mutableStateOf<KernelModules.Inventory?>(null)
        private set
    var progress by mutableStateOf<String?>(null)
        private set
    val pending get() = progress != null
    var message by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun refresh() = run()
    fun change(name: String, unload: Boolean) = run(name, unload)

    private fun run(name: String? = null, unload: Boolean = false) {
        if (pending) return
        progress = if (name == null) graph.app.getString(R.string.modules_refreshing)
            else graph.app.getString(if (unload) R.string.module_unloading else R.string.module_loading, name)
        message = null
        failed = false
        viewModelScope.launch {
            try {
                inventory = if (name == null) repository.scan() else repository.change(name, unload)
                if (name != null) {
                    message = graph.app.getString(if (unload) R.string.module_unloaded else R.string.module_loaded, name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                message = e.message ?: graph.app.getString(R.string.unavailable)
                if (name != null) inventory = try { repository.scan() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            } finally {
                if (name != null) {
                    graph.monitor.invalidate()
                    graph.sections.modulesChanged()
                }
                progress = null
            }
        }
    }
}

private data class ModuleResults(
    val status: Status?,
    val dependencies: Presence,
    val references: Presence,
    val unloadableOnly: Boolean,
    val sort: Sort,
)

@Composable
fun KernelModulesScreen() {
    val model: KernelModulesModel = viewModel()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val search = rememberTextFieldState()
    var status by rememberSaveable { mutableStateOf<Status?>(null) }
    var sort by rememberSaveable { mutableStateOf(Sort.NAME) }
    var dependencies by rememberSaveable { mutableStateOf(Presence.ANY) }
    var references by rememberSaveable { mutableStateOf(Presence.ANY) }
    var unloadableOnly by rememberSaveable { mutableStateOf(false) }
    val openFilters = LocalSearchLanding.current?.anchor == "module_filters"
    var filtersOpen by rememberSaveable { mutableStateOf(openFilters) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmationName by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmationUnload by rememberSaveable { mutableStateOf(false) }
    val inventory = model.inventory
    val motion = MaterialTheme.motionScheme
    val requestChange: (String, Boolean) -> Unit = { name, unload ->
        confirmationName = name
        confirmationUnload = unload
    }
    LaunchedEffect(root) { if (root == RootState.GRANTED) model.refresh() }

    ScreenScaffold { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            if (root != RootState.GRANTED) {
                if (root == RootState.UNKNOWN || root == RootState.CHECKING) Loading()
                else EmptyState(Icons.Rounded.Lock, stringResource(R.string.modules_need_root), Modifier.fillMaxSize())
                return@Column
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.s),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(search, Modifier.weight(1f).searchAnchor("module_search"),
                    placeholder = { Text(stringResource(R.string.modules_search)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    lineLimits = TextFieldLineLimits.SingleLine, shape = MaterialTheme.shapes.large)
                IconAction(Icons.Rounded.Refresh, stringResource(R.string.modules_refresh), model::refresh,
                    enabled = !model.pending)
            }
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                val statusLabel = when (val selectedStatus = status) {
                    Status.AVAILABLE -> stringResource(R.string.modules_unloaded_filter)
                    null -> stringResource(R.string.modules_all)
                    else -> selectedStatus.label()
                }
                FilterMenu(Icons.Rounded.FilterList, statusLabel, listOf(null) + Status.entries, status,
                    { it?.label() ?: stringResource(R.string.modules_all) }) { status = it }
                val sortLabel = when (sort) {
                    Sort.SIZE -> stringResource(R.string.module_size)
                    Sort.REFERENCES -> stringResource(R.string.module_references)
                    else -> sort.label()
                }
                FilterMenu(Icons.AutoMirrored.Rounded.Sort, sortLabel, Sort.entries, sort, { it.label() }) { sort = it }
                val count = listOf(dependencies != Presence.ANY, references != Presence.ANY, unloadableOnly).count { it }
                val active = stringResource(R.string.modules_filter_count, count).takeIf { count > 0 }
                val colors = MaterialTheme.colorScheme
                ToolbarButton(onClick = { filtersOpen = true },
                    modifier = Modifier.semantics { if (active != null) stateDescription = active },
                    colors = if (count > 0) ButtonDefaults.filledTonalButtonColors(colors.primaryContainer, colors.onPrimaryContainer)
                        else ButtonDefaults.filledTonalButtonColors()) {
                    Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.modules_filters), Modifier.padding(start = Space.xs))
                }
            }
            model.progress?.let {
                Text(it, Modifier.padding(horizontal = Space.gutter, vertical = Space.s), style = MaterialTheme.typography.labelMedium)
                LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Space.gutter))
            }
            model.message?.let { message ->
                Notice(if (model.failed) Icons.Rounded.Warning else Icons.Rounded.CheckCircle, message,
                    color = if (model.failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer)
            }
            if (inventory == null) return@Column
            if (!inventory.moduleListReadable || !inventory.writesAllowed) {
                Notice(Icons.Rounded.Lock, stringResource(
                    if (!inventory.moduleListReadable) R.string.modules_unreadable else R.string.modules_read_only))
            }
            val list = rememberLazyListState()
            ResultTransition(ModuleResults(status, dependencies, references, unloadableOnly, sort), Modifier.weight(1f)) { filters, current ->
                val query = search.text.toString()
                val modules = remember(inventory, query, filters) {
                    inventory.matching(query, filters.status, filters.dependencies, filters.references, filters.unloadableOnly, filters.sort)
                }
                LaunchedEffect(query, filters) { list.requestScrollToItem(0) }
                LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(top = Space.s, bottom = padding.calculateBottomPadding() + Space.l)) {
                    itemsIndexed(modules, key = { _, module -> module.name }) { index, module ->
                        val details = module.loaded?.let {
                            listOfNotNull(it.bytes?.let(Format::bytes), it.refs?.let { count -> pluralStringResource(R.plurals.module_refs, count, count) })
                                .joinToString(" · ")
                        }?.takeIf { it.isNotBlank() } ?: module.file?.substringBeforeLast('/')
                        val canUnload = inventory.canUnload(module)
                        val canLoad = remember(inventory, module) { inventory.loadPlan(module) != null }
                        Segment(index, modules.size, module.name, overline = module.status.label(), supporting = details,
                            modifier = Modifier.animateItem(motion.fastEffectsSpec(), motion.fastSpatialSpec(), motion.fastEffectsSpec()),
                            verticalAlignment = Alignment.CenterVertically,
                            leading = { Icon(module.status.icon(), null, tint = MaterialTheme.colorScheme.primary) },
                            onClick = { if (current) selected = module.name },
                            trailing = if (canLoad || canUnload) {
                                {
                                    ModuleActionButton(unload = canUnload, enabled = current && !model.pending, shortLabel = true) {
                                        requestChange(module.name, canUnload)
                                    }
                                }
                            } else null)
                    }
                }
                if (modules.isEmpty()) {
                    EmptyState(Icons.Rounded.Extension, stringResource(R.string.modules_empty), Modifier.fillMaxSize())
                }
            }
        }
    }

    if (filtersOpen && root == RootState.GRANTED) {
        AppSheet({ filtersOpen = false }) { close ->
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl, vertical = Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(stringResource(R.string.modules_filters), style = MaterialTheme.typography.headlineSmallEmphasized)
                PresenceFilter(R.string.module_dependencies, dependencies) { dependencies = it }
                PresenceFilter(R.string.module_active_references, references) { references = it }
                SwitchSegment(0, 1, stringResource(R.string.module_unload_eligible), unloadableOnly, { unloadableOnly = it },
                    horizontalPadding = 0.dp)
                Button(onClick = { close {} }) { Text(stringResource(R.string.done)) }
            }
        }
    }

    val module = inventory?.modules?.firstOrNull { it.name == selected }
    if (module != null && root == RootState.GRANTED) {
        AppSheet({ selected = null }) { close ->
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl, vertical = Space.l)) {
                Text(module.status.label(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text(module.name, style = MaterialTheme.typography.headlineSmallEmphasized, modifier = Modifier.padding(bottom = Space.m))
                module.file?.let { KeyValue(stringResource(R.string.module_file), it, valueMono = true) }
                module.loaded?.let {
                    it.bytes?.let { bytes -> KeyValue(stringResource(R.string.module_size), Format.bytes(bytes)) }
                    it.refs?.let { refs -> KeyValue(stringResource(R.string.module_references), refs.toString()) }
                    it.state?.let { state -> KeyValue(stringResource(R.string.module_state), state) }
                    if (it.holders.isNotEmpty()) KeyValue(stringResource(R.string.module_holders), it.holders.joinToString(", "))
                }
                val dependencyText = when {
                    module.dependencies.isNotEmpty() -> module.dependencies.joinToString(", ")
                    inventory.hasIndexedDependencies(module) -> stringResource(R.string.module_no_dependencies)
                    else -> stringResource(R.string.module_dependencies_unknown)
                }
                KeyValue(stringResource(R.string.module_dependencies), dependencyText)
                Column(Modifier.padding(top = Space.s)) {
                    val canUnload = inventory.canUnload(module)
                    when {
                        canUnload || inventory.loadPlan(module) != null ->
                            ModuleActionButton(unload = canUnload, enabled = !model.pending, modifier = Modifier.fillMaxWidth()) {
                                close { requestChange(module.name, canUnload) }
                            }
                        module.status != Status.BUILT_IN -> Text(stringResource(if (module.status == Status.LOADED)
                            R.string.module_unload_unavailable else R.string.module_load_unavailable),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    val target = inventory?.modules?.firstOrNull { it.name == confirmationName }
    if (target != null && root == RootState.GRANTED) {
        val unload = confirmationUnload
        val enabled = !model.pending && if (unload) inventory.canUnload(target) else inventory.loadPlan(target) != null
        AppDialog(onDismissRequest = { confirmationName = null },
            icon = { Icon(if (unload) Icons.Rounded.Warning else Icons.Rounded.Extension, null) },
            title = { Text(stringResource(if (unload) R.string.module_unload_q else R.string.module_load_q, target.name)) },
            text = { Text(stringResource(if (unload) R.string.module_unload_warning else R.string.module_load_confirmation)) },
            confirmButton = {
                ModuleActionButton(unload, enabled) {
                    confirmationName = null
                    model.change(target.name, unload)
                }
            },
            dismissButton = { TextButton(onClick = { confirmationName = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ModuleActionButton(
    unload: Boolean, enabled: Boolean, modifier: Modifier = Modifier, shortLabel: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val label = when {
        unload && shortLabel -> R.string.module_unload_action
        unload -> R.string.module_unload
        shortLabel -> R.string.module_load_action
        else -> R.string.module_load
    }
    FilledTonalButton(onClick = onClick, enabled = enabled, modifier = modifier,
        shapes = ButtonDefaults.shapes(shape = MaterialTheme.shapes.medium),
        colors = if (unload) ButtonDefaults.filledTonalButtonColors(colors.errorContainer, colors.onErrorContainer)
            else ButtonDefaults.filledTonalButtonColors()) {
        Text(stringResource(label))
    }
}

@Composable
private fun PresenceFilter(title: Int, selected: Presence, onSelect: (Presence) -> Unit) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Presence.entries.forEach { presence ->
            FilterChip(selected = selected == presence, onClick = { onSelect(presence) }, label = {
                Text(stringResource(when (presence) {
                    Presence.ANY -> R.string.module_filter_any
                    Presence.WITH -> R.string.module_filter_with
                    Presence.WITHOUT -> R.string.module_filter_without
                }))
            })
        }
    }
}

@Composable
private fun Sort.label() = stringResource(when (this) {
    Sort.NAME -> R.string.modules_sort_name
    Sort.SIZE -> R.string.modules_sort_size
    Sort.REFERENCES -> R.string.modules_sort_refs
    Sort.LOADED_FIRST -> R.string.modules_sort_loaded
})

@Composable
private fun Status.label() = stringResource(when (this) {
    Status.LOADED -> R.string.modules_loaded
    Status.AVAILABLE -> R.string.modules_available
    Status.BUILT_IN -> R.string.modules_builtin
})

private fun Status.icon() = when (this) {
    Status.LOADED -> Icons.Rounded.CheckCircle
    Status.AVAILABLE -> Icons.Rounded.Extension
    Status.BUILT_IN -> Icons.Rounded.Hardware
}
