package io.github.kernelpilot.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SearchOff
import io.github.kernelpilot.graph
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.kernelpilot.kernel.Availability
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.R
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.khz
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.SearchLazyColumn

/** Shows the model's snackbar messages in the shared host. */
@Composable
fun MessagesEffect(vm: TunablesViewModel) {
    val host = LocalSnackbar.current
    LaunchedEffect(vm) { vm.messages.collect { host.showSnackbar(it) } }
}

data class TunableGroupAction(val label: String, val after: (Tunable) -> Boolean, val open: () -> Unit)

data class TunableGroupCard(
    val remaining: List<Tunable>,
    val showSectionHeader: Boolean = false,
    val content: @Composable (firstInList: Boolean) -> Unit,
)

@Composable
fun TunableList(
    vm: TunablesViewModel,
    padding: PaddingValues,
    modifier: Modifier = Modifier,
    emptyText: String = stringResource(R.string.nothing_supported),
    header: LazyListScope.() -> Unit = {},
    footer: LazyListScope.() -> Unit = {},
    visible: List<Tunable>? = null,
    showEmpty: Boolean = true,
    title: String? = null,
    context: String? = null,
    groupAction: (String) -> TunableGroupAction? = { null },
    groupCard: ((String, List<Tunable>) -> TunableGroupCard?)? = null,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val boot by vm.boot.collectAsStateWithLifecycle()
    val zramTransition by vm.zramTransition.collectAsStateWithLifecycle()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val formatNames by graph.formatKernelTweakNames.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    MessagesEffect(vm)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                vm.refreshIfStale()
                delay(15_000)
            }
        }
    }
    val items = visible ?: state.items
    val groups = remember(items) { items.groupBy { it.spec.group } }
    val sharedPaths = remember(state.items, formatNames) {
        if (formatNames) emptySet()
        else state.items.groupingBy { it.spec.path }.eachCount().filterValues { it > 1 }.keys
    }
    val loading = state.loading || showEmpty && items.isEmpty() && !state.failed &&
        (root == RootState.UNKNOWN || root == RootState.CHECKING)
    Box(modifier.fillMaxSize()) {
        SearchLazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding() + Space.s, bottom = padding.calculateBottomPadding() + 24.dp)) {
            if (title != null) item("heading", contentType = "heading") { SubmenuHeading(title, context) }
            header()
            if (state.loading) return@SearchLazyColumn
            if (state.failed) item("load_error") {
                Segment(0, 1, stringResource(R.string.settings_load_failed), onClick = { vm.refresh() })
            }
            if (showEmpty && items.isEmpty() && !state.failed && !loading) item {
                if (root == RootState.GRANTED) EmptyState(Icons.Rounded.SearchOff, emptyText)
                else EmptyState(Icons.Rounded.Lock, stringResource(R.string.list_needs_root))
            }
            groups.entries.forEachIndexed { groupIndex, (group, groupItems) ->
                val card = groupCard?.invoke(group, groupItems)
                val rows = card?.remaining ?: groupItems
                if (group.isNotBlank() && (card == null || card.showSectionHeader)) section(group, "h_$group")
                if (card != null) {
                    item(key = "card_$group", contentType = "group_card") {
                        card.content(groupIndex == 0)
                    }
                }
                val action = groupAction(group)
                val actionIndex = if (action == null) -1 else rows.indexOfFirst(action.after).let { if (it < 0) rows.size else it + 1 }
                val count = rows.size + if (action != null) 1 else 0
                if (count > 0) {
                    fun itemIndex(position: Int): Int = if (actionIndex >= 0 && position > actionIndex) position - 1 else position
                    items(count, key = { if (it == actionIndex) "action_$group" else rows[itemIndex(it)].spec.id },
                        contentType = { if (it == actionIndex) "group_action" else "tunable" }) { i ->
                        if (i == actionIndex && action != null) {
                            Segment(i, count, action.label, onClick = action.open,
                                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
                        } else {
                            val t = rows[itemIndex(i)]
                            val transition = if (t.spec.id == "zram.enabled") zramTransition else null
                            val progress = transition?.let {
                                stringResource(if (it) R.string.zram_enabling else R.string.zram_disabling)
                            }
                            TunableSegment(i, count, t, boot = t.spec.id in boot, onBoot = { vm.setBoot(t, it) },
                                title = t.spec.kernelTweakName(formatNames, sharedPaths),
                                onClick = { if (t.availability != Availability.REFRESHING) editing = t.spec.id }, progress = progress,
                                enabled = zramTransition == null || !t.spec.id.startsWith("zram."),
                                onApply = { vm.apply(t, it) })
                        }
                    }
                }
            }
            footer()
        }
        if (loading) Loading(Modifier.fillMaxSize().padding(padding))
    }
    val t = editing?.let { id -> state.items.firstOrNull { it.spec.id == id } }
    if (t != null) {
        TunableEditorSheet(
            t = t, boot = t.spec.id in boot, onBoot = { vm.setBoot(t, it) },
            onApply = { v -> vm.apply(t, v) }, onDismiss = { editing = null },
            partnerKhz = partnerKhz(t, state.items),
            onRead = { vm.readDeferred(t) },
            title = t.spec.kernelTweakName(formatNames, sharedPaths),
        )
    }
}

internal fun TunableSpec.kernelTweakName(formatNames: Boolean, sharedPaths: Set<String>): String =
    if (formatNames || path in sharedPaths || !(path.startsWith("/sys/") || path.startsWith("/proc/"))) {
        label
    } else {
        path.substringAfterLast('/').ifEmpty { label }
    }

fun partnerKhz(t: Tunable, all: List<Tunable>): Long? =
    t.spec.pairId?.let { pid -> all.firstOrNull { it.spec.id == pid }?.let { p -> p.value?.toLongOrNull()?.let { p.spec.khz(it) } } }
