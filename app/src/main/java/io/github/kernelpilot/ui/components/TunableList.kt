package io.github.kernelpilot.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import io.github.kernelpilot.kernel.khz
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.theme.Space

/** Shows the model's snackbar messages in the shared host. */
@Composable
fun MessagesEffect(vm: TunablesViewModel) {
    val host = LocalSnackbar.current
    LaunchedEffect(vm) { vm.messages.collect { host.showSnackbar(it) } }
}

/**
 * A grouped, editable list of kernel settings. Groups follow discovery order; empty
 * results show why nothing is listed instead of an empty screen.
 */
val LocalTunableTarget = staticCompositionLocalOf<String?> { null }

data class TunableGroupAction(val label: String, val after: (Tunable) -> Boolean, val open: () -> Unit)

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
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val boot by vm.boot.collectAsStateWithLifecycle()
    val zramTransition by vm.zramTransition.collectAsStateWithLifecycle()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val target = LocalTunableTarget.current
    var openedTarget by rememberSaveable(target) { mutableStateOf(false) }
    val targetReady = target != null && (visible ?: state.items).any {
        it.spec.id == target && it.availability != Availability.REFRESHING
    }
    LaunchedEffect(targetReady) {
        if (targetReady && !openedTarget) {
            editing = target
            openedTarget = true
        }
    }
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
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding() + Space.s, bottom = padding.calculateBottomPadding() + 24.dp)) {
        if (title != null) item("heading", contentType = "heading") { SubmenuHeading(title, context) }
        header()
        if (state.loading) {
            item("loading", contentType = "loading") {
                LinearProgressIndicator(Modifier.padding(horizontal = Space.gutter, vertical = Space.m).width(80.dp))
            }
            return@LazyColumn
        }
        if (state.failed) item("load_error") {
            Segment(0, 1, stringResource(R.string.settings_load_failed), onClick = { vm.refresh() })
        }
        if (showEmpty && items.isEmpty() && !state.failed) item {
            if (root == RootState.UNKNOWN || root == RootState.CHECKING) Loading(Modifier.fillMaxWidth())
            else if (root == RootState.GRANTED) EmptyState(Icons.Rounded.SearchOff, emptyText)
            else EmptyState(Icons.Rounded.Lock, stringResource(R.string.list_needs_root))
        }
        groups.forEach { (group, items) ->
            if (group.isNotBlank()) section(group, "h_$group")
            val action = groupAction(group)
            val actionIndex = if (action == null) -1 else items.indexOfFirst(action.after).let { if (it < 0) items.size else it + 1 }
            val count = items.size + if (action != null) 1 else 0
            fun itemIndex(position: Int): Int = if (actionIndex >= 0 && position > actionIndex) position - 1 else position
            items(count, key = { if (it == actionIndex) "action_$group" else items[itemIndex(it)].spec.id },
                contentType = { if (it == actionIndex) "group_action" else "tunable" }) { i ->
                if (i == actionIndex && action != null) {
                    Segment(i, count, action.label, onClick = action.open,
                        trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) })
                } else {
                    val t = items[itemIndex(i)]
                    val transition = if (t.spec.id == "zram.enabled") zramTransition else null
                    val progress = transition?.let {
                        stringResource(if (it) R.string.zram_enabling else R.string.zram_disabling)
                    }
                    TunableSegment(i, count, t, boot = t.spec.id in boot, onBoot = { vm.setBoot(t, it) },
                        onClick = { if (t.availability != Availability.REFRESHING) editing = t.spec.id }, progress = progress,
                        enabled = zramTransition == null || !t.spec.id.startsWith("zram."),
                        onApply = { vm.apply(t, it) })
                }
            }
        }
        footer()
    }
    val t = editing?.let { id -> state.items.firstOrNull { it.spec.id == id } }
    if (t != null) {
        TunableEditorSheet(
            t = t, boot = t.spec.id in boot, onBoot = { vm.setBoot(t, it) },
            onApply = { v -> vm.apply(t, v) }, onDismiss = { editing = null },
            partnerKhz = partnerKhz(t, state.items),
            onRead = { vm.readDeferred(t) },
        )
    }
}

fun partnerKhz(t: Tunable, all: List<Tunable>): Long? =
    t.spec.pairId?.let { pid -> all.firstOrNull { it.spec.id == pid }?.let { p -> p.value?.toLongOrNull()?.let { p.spec.khz(it) } } }
