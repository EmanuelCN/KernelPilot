package io.github.kernelpilot.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.KernelLogStream
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class KernelLogSession(
    val list: LazyListState,
    private val pausedState: MutableState<Boolean>,
    private val followingState: MutableState<Boolean>,
) {
    val records = mutableStateListOf<Parse.KmsgRecord>()
    val selection = SelectionState()
    var paused: Boolean
        get() = pausedState.value
        set(value) { pausedState.value = value }
    var following: Boolean
        get() = followingState.value
        set(value) { followingState.value = value }
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
    private var bytes = 0

    fun publish(batch: KernelLogStream.Batch) {
        if ((!loaded || batch.records.isNotEmpty()) && following && !list.isScrollInProgress &&
            selection.selectedTexts.isEmpty()) {
            list.requestScrollToItem(0)
        }
        Snapshot.withMutableSnapshot {
            if (batch.records.isNotEmpty()) {
                bytes += batch.bytes
                records.addAll(batch.records)
                var expired = 0
                while (bytes > KernelLogStream.HISTORY_BYTES && expired < records.size) {
                    bytes -= KernelLogStream.recordSize(records[expired++])
                }
                if (expired > 0) records.removeRange(0, expired)
            }
            if (batch.initial) loaded = true
        }
    }
}

@Composable
internal fun rememberKernelLogSession(warm: Boolean): KernelLogSession {
    val list = rememberLazyListState()
    val paused = rememberSaveable { mutableStateOf(false) }
    val following = rememberSaveable { mutableStateOf(true) }
    val session = remember(list, paused, following) { KernelLogSession(list, paused, following) }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(warm, session.paused, root, lifecycle) {
        if (!warm || session.paused || root != RootState.GRANTED) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.failed = false
            KernelLogStream.batches(session.records.lastOrNull()?.seq)
                .catch { session.failed = true }
                .collect(session::publish)
        }
    }
    return session
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun KernelLogTab(session: KernelLogSession, active: Boolean) {
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    val list = session.list
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val activeState = rememberUpdatedState(active)
    DisposableEffect(session, active) {
        if (!active) session.selection.clear()
        onDispose { session.selection.clear() }
    }
    val ctx = LocalContext.current
    val snackbar = LocalSnackbar.current
    val saveError = stringResource(R.string.kernel_log_save_failed)
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val snapshot = session.records.toList()
        scope.launch(Dispatchers.IO) {
            val saved = runCatching {
                val stream = ctx.contentResolver.openOutputStream(uri) ?: error("Log destination unavailable")
                stream.bufferedWriter().use { writer ->
                    snapshot.forEach { row -> writer.appendLine(logText(row)) }
                }
            }.isSuccess
            if (!saved) withContext(Dispatchers.Main) { snackbar.showSnackbar(saveError) }
        }
    }
    if (root != RootState.GRANTED || session.failed) {
        val text = when (root) {
            RootState.DENIED, RootState.UNAVAILABLE -> R.string.kernel_log_needs_root
            RootState.GRANTED -> R.string.kernel_log_unavailable
            else -> R.string.metric_waiting
        }
        EmptyState(Icons.Rounded.Lock, stringResource(text))
        return
    }
    val shown by remember(session, query) {
        derivedStateOf {
            val records = session.records.toList().asReversed()
            if (query.isBlank()) records else records.filter { it.message.contains(query, ignoreCase = true) }
        }
    }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (searching) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(Space.s), singleLine = true,
                    placeholder = { Text(stringResource(R.string.search_log)) }, leadingIcon = { Icon(Icons.Rounded.Search, null) })
            }
            if (session.loaded) {
                val suppressMenu = remember(session) { mutableStateOf(false) }
                SelectionContainer(
                    state = session.selection,
                    modifier = Modifier.weight(1f)
                        .filterTextContextMenuComponents { activeState.value && !suppressMenu.value }
                        .pointerInput(session) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                suppressMenu.value = false
                                if (down.type != PointerType.Touch || session.selection.selectedTexts.isEmpty()) {
                                    return@awaitEachGesture
                                }
                                val tap = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                    waitForUpOrCancellation(PointerEventPass.Initial)
                                }
                                if (tap != null) {
                                    // Dismiss before Compose refreshes the native menu at the tap
                                    // location. A long press or a selection drag keeps its actions.
                                    suppressMenu.value = true
                                    session.selection.clear()
                                }
                            }
                        },
                ) {
                    LazyColumn(state = list, reverseLayout = true, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + 76.dp)) {
                        items(shown, key = { it.seq }) { record -> KernelLogRow(record) }
                    }
                }
            } else if (!session.paused) {
                Loading(Modifier.weight(1f).fillMaxWidth())
            }
        }
        LaunchedEffect(list) {
            list.interactionSource.interactions.collect {
                if (it is DragInteraction.Start) session.following = false
            }
        }
        LaunchedEffect(query) {
            if (session.following) list.requestScrollToItem(0)
        }
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.align(Alignment.BottomCenter).offset(y = -FloatingToolbarDefaults.ScreenOffset)
                .padding(bottom = LocalToolbarClearance.current).height(54.dp),
            colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            shape = MaterialTheme.shapes.extraLarge,
            contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xxs),
        ) {
            val action = Modifier.size(width = 52.dp, height = 48.dp)
            val shapes = MaterialTheme.shapes
            val actionShapes = IconButtonDefaults.shapes(shape = shapes.large, pressedShape = shapes.medium)
            IconButton(onClick = { focus.clearFocus(); searching = !searching; if (!searching) query = "" }, modifier = action, shapes = actionShapes) {
                Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search, stringResource(R.string.search_log))
            }
            IconButton(onClick = { focus.clearFocus();
                session.paused = !session.paused
                if (!session.paused) {
                    session.following = true
                    list.requestScrollToItem(0)
                }
            }, modifier = action, shapes = actionShapes) {
                Icon(if (session.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    stringResource(if (session.paused) R.string.resume else R.string.pause))
            }
            IconButton(onClick = { focus.clearFocus();
                session.following = false
                if (shown.isNotEmpty()) list.requestScrollToItem(shown.lastIndex)
            }, modifier = action, shapes = actionShapes) {
                Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.scroll_top))
            }
            IconButton(onClick = { focus.clearFocus();
                session.following = true
                list.requestScrollToItem(0)
            }, modifier = action, shapes = actionShapes) {
                Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.scroll_bottom))
            }
            IconButton(onClick = { focus.clearFocus(); saver.launch("kernel-log.txt") }, modifier = action, shapes = actionShapes) {
                Icon(Icons.Rounded.Save, stringResource(R.string.save))
            }
        }
    }
}

@Composable
private fun KernelLogRow(record: Parse.KmsgRecord) {
    Row(Modifier.padding(horizontal = Space.s, vertical = 3.dp)) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraSmall) {
            Text(record.seq.toString(), style = AppTheme.ext.monoSmall, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Spacer(Modifier.width(Space.s))
        Text(remember(record) { logText(record) }, style = AppTheme.ext.monoSmall,
            color = if (record.priority <= 3) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    }
}

private fun logText(row: Parse.KmsgRecord): String {
    val fraction = (row.timeUs % 1_000_000).toString().padStart(6, '0')
    return "[${row.timeUs / 1_000_000}.$fraction] ${row.message}"
}
