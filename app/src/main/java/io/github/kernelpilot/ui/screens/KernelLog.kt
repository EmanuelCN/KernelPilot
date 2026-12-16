package io.github.kernelpilot.ui.screens

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FilterAltOff
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.KernelLogStream
import io.github.kernelpilot.ui.components.ActionTooltip
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal class KernelLogSession(
    val list: LazyListState,
    val logcat: Boolean,
    private val pausedState: MutableState<Boolean>,
    private val followingState: MutableState<Boolean>,
    errorsOnlyState: MutableState<Boolean>,
) {
    private var history by mutableStateOf(KernelLogHistory())
    val records get() = history.rows(errorsOnly = false)
    val visible get() = history.rows(errorsOnly)
    var errorsOnly by errorsOnlyState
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

    suspend fun publish(batch: KernelLogStream.Batch) {
        val previous = history
        val next = withContext(Dispatchers.Default) { previous.append(batch) }
        if ((!loaded || previous.rows(errorsOnly) !== next.rows(errorsOnly)) &&
            following && !list.isScrollInProgress && selection.selectedTexts.isEmpty()) {
            list.requestScrollToItem(0)
        }
        history = next
        if (batch.initial) loaded = true
    }
}

@Composable
internal fun rememberKernelLogSession(warm: Boolean, logcat: Boolean = false): KernelLogSession {
    val list = rememberLazyListState()
    val paused = rememberSaveable { mutableStateOf(false) }
    val following = rememberSaveable { mutableStateOf(true) }
    val errorsOnly = rememberSaveable { mutableStateOf(false) }
    val session = remember(list, logcat, paused, following, errorsOnly) {
        KernelLogSession(list, logcat, paused, following, errorsOnly)
    }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(warm, session.paused, root, lifecycle) {
        if (!warm || session.paused || root != RootState.GRANTED) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.failed = false
            val stream = if (logcat) KernelLogStream.logcatBatches(session.records)
                else KernelLogStream.batches(session.records.lastOrNull()?.seq)
            stream.catch { session.failed = true }
                .collect(session::publish)
        }
    }
    return session
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun KernelLogTab(session: KernelLogSession, active: Boolean) {
    val query = rememberTextFieldState()
    var searching by rememberSaveable { mutableStateOf(false) }
    val list = session.list
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val activeState = rememberUpdatedState(active)
    DisposableEffect(session, active) {
        if (!active) session.selection.clear()
        onDispose { session.selection.clear() }
    }
    val resolver = LocalContext.current.contentResolver
    val resources = LocalResources.current
    val app = graph
    val snackbar = LocalSnackbar.current
    val logcat = session.logcat
    val errorsOnly = session.errorsOnly
    val saveError = stringResource(if (logcat) R.string.logcat_save_failed else R.string.kernel_log_save_failed)
    val saveSuccess = stringResource(if (logcat) R.string.logcat_saved else R.string.kernel_log_saved)
    val saveErrorsSuccess = stringResource(if (logcat) R.string.logcat_errors_saved else R.string.kernel_log_errors_saved)
    val noErrorsMessage = stringResource(if (logcat) R.string.logcat_no_errors else R.string.kernel_log_no_errors)
    val folderError = stringResource(R.string.kernel_log_folder_unavailable)
    val root by app.priv.state.collectAsStateWithLifecycle()
    val exportModel = viewModel<LogExportModel>(key = "log-export-$logcat")
    var saving by remember { mutableStateOf(false) }
    var folderIssue by rememberSaveable { mutableStateOf<LogSaveResult?>(null) }

    fun message(result: LogSaveResult, export: LogExport) = when (result) {
        LogSaveResult.SAVED -> if (export.errorsOnly) saveErrorsSuccess else saveSuccess
        LogSaveResult.DENIED -> resources.getString(R.string.log_permission_denied)
        LogSaveResult.CREATE_FAILED -> resources.getString(R.string.log_create_failed)
        LogSaveResult.WRITE_FAILED -> resources.getString(R.string.log_write_failed)
        else -> folderError
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val export = exportModel.pending
        exportModel.pending = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            if (export == null) {
                snackbar.showSnackbar(saveError)
                return@launch
            }
            saving = true
            val result = try {
                withContext(Dispatchers.IO) { export.write(resolver, uri) }
            } finally {
                saving = false
            }
            snackbar.showSnackbar(message(result, export))
        }
    }

    fun chooseFile(export: LogExport) {
        exportModel.pending = export
        try {
            saver.launch(export.name)
        } catch (_: ActivityNotFoundException) {
            exportModel.pending = null
            scope.launch { snackbar.showSnackbar(resources.getString(R.string.log_picker_unavailable)) }
        }
    }

    fun finishFolderSave(export: LogExport, result: LogSaveResult, allowRepair: Boolean) {
        if (allowRepair && result in setOf(LogSaveResult.MISSING, LogSaveResult.DENIED, LogSaveResult.UNAVAILABLE)) {
            exportModel.pending = export
            folderIssue = result
            return
        }
        if (result != LogSaveResult.SAVED) chooseFile(export)
        scope.launch { snackbar.showSnackbar(message(result, export)) }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val export = exportModel.pending
        exportModel.pending = null
        if (tree == null) return@rememberLauncherForActivityResult
        if (export == null) {
            scope.launch { snackbar.showSnackbar(saveError) }
            return@rememberLauncherForActivityResult
        }
        saving = true
        scope.launch {
            try {
                val result = if (app.settings.selectLogFolder(resolver, tree, enable = true)) {
                    withContext(Dispatchers.IO) { export.saveInFolder(resolver, tree) }
                } else LogSaveResult.UNAVAILABLE
                finishFolderSave(export, result, allowRepair = false)
            } finally {
                saving = false
            }
        }
    }

    val pending = exportModel.pending
    if (folderIssue != null && pending != null) {
        AppDialog(
            onDismissRequest = {
                folderIssue = null
                exportModel.pending = null
            },
            title = { Text(folderError) },
            text = {
                Text(stringResource(when (folderIssue) {
                    LogSaveResult.MISSING -> R.string.log_folder_missing
                    LogSaveResult.DENIED -> R.string.log_folder_denied
                    else -> R.string.log_folder_retry
                }))
            },
            confirmButton = {
                TextButton(onClick = {
                    folderIssue = null
                    try {
                        folderPicker.launch(null)
                    } catch (_: ActivityNotFoundException) {
                        chooseFile(pending)
                    }
                }) { Text(stringResource(R.string.kernel_log_choose_folder)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    folderIssue = null
                    chooseFile(pending)
                }) { Text(stringResource(R.string.log_save_once)) }
            },
        )
    }

    fun save() {
        val snapshot = session.visible
        if (errorsOnly && snapshot.isEmpty()) return
        val export = LogExport(snapshot, errorsOnly, kernelLogFilename(errorsOnly = errorsOnly, logcat = logcat))
        saving = true
        scope.launch {
            try {
                val folder = app.settings.observe { prefs ->
                    prefs[Settings.kernelLogFolder.key]?.takeIf {
                        it.isNotBlank() && prefs[Settings.kernelLogUseFolder.key] == true
                    }
                }.first()
                if (folder == null) {
                    chooseFile(export)
                } else {
                    val result = withContext(Dispatchers.IO) { export.saveInFolder(resolver, folder.toUri()) }
                    finishFolderSave(export, result, allowRepair = true)
                }
            } catch (_: IOException) {
                chooseFile(export)
                snackbar.showSnackbar(folderError)
            } finally {
                saving = false
            }
        }
    }
    if (root != RootState.GRANTED || session.failed) {
        val text = when (root) {
            RootState.DENIED, RootState.UNAVAILABLE -> if (logcat) R.string.logcat_needs_root else R.string.kernel_log_needs_root
            RootState.GRANTED -> if (logcat) R.string.logcat_unavailable else R.string.kernel_log_unavailable
            else -> R.string.metric_waiting
        }
        EmptyState(Icons.Rounded.Lock, stringResource(text))
        return
    }
    val term = query.text.toString().takeIf { it.isNotBlank() }.orEmpty()
    var selected by rememberSaveable(term, errorsOnly) { mutableStateOf<Long?>(null) }
    var matches by remember(term, errorsOnly) { mutableStateOf<List<Long>?>(null) }

    fun jump(sequence: Long) {
        val index = logListIndex(session.visible, sequence)
        if (index < 0) return
        session.following = false
        session.selection.clear()
        selected = sequence
        // Reverse layout puts the anchor near the bottom. Leave room for both neighbors.
        list.requestScrollToItem(index, -list.layoutInfo.viewportSize.height / 3)
    }

    LaunchedEffect(session, term, searching, active, session.loaded, errorsOnly) {
        if (term.isEmpty() || !searching || !active || !session.loaded) return@LaunchedEffect
        if (selected == null) session.following = false
        var previous: KernelLogMatches? = null
        snapshotFlow { session.visible }.collectLatest { records ->
            val found = withContext(Dispatchers.Default) { findKernelLogMatches(records, term, previous) }
            previous = found
            matches = found.sequences
            if (selected == null) found.sequences.lastOrNull()?.let(::jump)
        }
    }

    val sequences = matches.orEmpty()
    val matchIndex = selected?.let(sequences::binarySearch) ?: -1
    fun stepMatch(older: Boolean) {
        if (sequences.isEmpty()) return
        val index = if (matchIndex < 0) {
            if (older) sequences.lastIndex else 0
        } else {
            val step = if (older) -1 else 1
            (matchIndex + step + sequences.size) % sequences.size
        }
        focus.clearFocus()
        jump(sequences[index])
    }
    Box(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxSize()) {
            val motion = motion
            AnimatedVisibility(searching, enter = motion.enterExpand(Alignment.Top), exit = motion.exitCollapse(Alignment.Top)) {
                val searchFocus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(searching) {
                    if (searching && active && searchFocus.requestFocus()) keyboard?.show()
                }
                KernelLogSearchBox(
                    query = query,
                    current = matchIndex.coerceAtLeast(-1) + 1,
                    total = matches?.size,
                    onPrevious = { stepMatch(older = true) },
                    onNext = { stepMatch(older = false) },
                    focusRequester = searchFocus,
                )
            }
            if (session.loaded && errorsOnly && session.visible.isEmpty()) {
                EmptyState(Icons.Rounded.ErrorOutline, noErrorsMessage, Modifier.weight(1f))
            } else if (session.loaded) {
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
                        items(session.visible.asReversed(), key = { it.seq }, contentType = { "log" }) { record ->
                            KernelLogRow(record, if (searching) term else "", searching && selected == record.seq)
                        }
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
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.align(Alignment.BottomCenter).offset(y = -FloatingToolbarDefaults.ScreenOffset)
                .padding(bottom = LocalToolbarClearance.current).height(54.dp),
            colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            shape = MaterialTheme.shapes.extraLarge,
            contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xxs),
        ) {
            val action = Modifier.size(width = 46.dp, height = 48.dp)
            val shapes = MaterialTheme.shapes
            val actionShapes = IconButtonDefaults.shapes(shape = shapes.large, pressedShape = shapes.medium)
            IconButton(onClick = {
                focus.clearFocus()
                if (!searching) query.clearText()
                searching = !searching
            }, modifier = action, shapes = actionShapes) {
                Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search, stringResource(R.string.search_log))
            }
            IconButton(onClick = { focus.clearFocus();
                session.paused = !session.paused
                if (!session.paused && (!searching || term.isEmpty())) {
                    session.following = true
                    list.requestScrollToItem(0)
                }
            }, modifier = action, shapes = actionShapes) {
                Icon(if (session.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    stringResource(if (session.paused) R.string.resume else R.string.pause))
            }
            IconButton(onClick = { focus.clearFocus();
                session.following = false
                if (session.visible.isNotEmpty()) list.requestScrollToItem(session.visible.lastIndex)
            }, modifier = action, shapes = actionShapes) {
                Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.scroll_top))
            }
            IconButton(onClick = { focus.clearFocus();
                session.following = true
                list.requestScrollToItem(0)
            }, modifier = action, shapes = actionShapes) {
                Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.scroll_bottom))
            }
            val saveLabel = stringResource(if (errorsOnly) R.string.kernel_log_save_errors else R.string.save)
            ActionTooltip(saveLabel) {
                IconButton(onClick = { focus.clearFocus(); save() },
                    enabled = session.loaded && !saving && (!errorsOnly || session.visible.isNotEmpty()),
                    modifier = action, shapes = actionShapes) {
                    Icon(Icons.Rounded.Save, saveLabel)
                }
            }
            val filterLabel = stringResource(if (errorsOnly) R.string.log_show_all else R.string.log_show_errors)
            ActionTooltip(filterLabel) {
                IconButton(onClick = {
                    focus.clearFocus()
                    session.selection.clear()
                    session.errorsOnly = !errorsOnly
                    session.following = true
                    list.requestScrollToItem(0)
                }, modifier = action.semantics { this.selected = errorsOnly }, shapes = actionShapes) {
                    Icon(if (errorsOnly) Icons.Rounded.FilterAltOff else Icons.Rounded.ErrorOutline,
                        filterLabel, tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

internal fun kernelLogFilename(time: Date = Date(), errorsOnly: Boolean = false, logcat: Boolean = false): String {
    val prefix = if (logcat) "LOGCAT" else "DMESG"
    val suffix = if (errorsOnly) "-ERRORS" else ""
    return SimpleDateFormat("'$prefix$suffix-'dd-EEE-HH:mm'.txt'", Locale.US).format(time)
}

@Composable
private fun KernelLogSearchBox(
    query: TextFieldState,
    current: Int,
    total: Int?,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    focusRequester: FocusRequester,
) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.search_log)
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.s, bottom = Space.xs),
        color = colors.surfaceContainerHigh, shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.height(44.dp).padding(start = Space.s), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Search, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            BasicTextField(
                state = query, lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.focusRequester(focusRequester).weight(1f).padding(horizontal = Space.s)
                    .semantics { contentDescription = description },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorator = { field ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.text.isEmpty()) Text(description, color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        field()
                    }
                },
            )
            if (query.text.isNotEmpty()) {
                SearchBoxAction(Icons.Rounded.Close, stringResource(R.string.kernel_log_clear_search), true) { query.clearText() }
            }
            if (total != null) {
                val countLabel = if (total > 0) pluralStringResource(R.plurals.kernel_log_match_position, total, current, total)
                    else stringResource(R.string.kernel_log_no_matches)
                Text(stringResource(R.string.kernel_log_match_count, current, total),
                    modifier = Modifier.clearAndSetSemantics { contentDescription = countLabel },
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val hasMatches = total != null && total > 0
            SearchBoxAction(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.kernel_log_previous_match), hasMatches, onPrevious)
            SearchBoxAction(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.kernel_log_next_match), hasMatches, onNext)
        }
    }
}

@Composable
private fun SearchBoxAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    ActionTooltip(label) {
        IconButton(onClick = onClick, modifier = Modifier.size(40.dp), enabled = enabled, shapes = IconButtonDefaults.shapes()) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
        }
    }
}

internal data class KernelLogMatches(val through: Long?, val sequences: List<Long>)

internal suspend fun findKernelLogMatches(
    records: List<Parse.KmsgRecord>, term: String, previous: KernelLogMatches? = null,
): KernelLogMatches {
    val first = records.firstOrNull()?.seq
    val last = records.lastOrNull()?.seq
    if (first == null || last == null || term.isBlank()) return KernelLogMatches(last, emptyList())

    val through = previous?.through?.takeIf { it <= last }
    val start = if (through == null) 0 else {
        val index = records.binarySearchBy(through) { it.seq }
        if (index >= 0) index + 1 else -index - 1
    }
    val kept = if (through == null) emptyList() else previous.sequences.dropWhile { it < first }
    val added = buildList {
        for (index in start until records.size) {
            coroutineContext.ensureActive()
            val record = records[index]
            if (record.message.contains(term, ignoreCase = true)) add(record.seq)
        }
    }
    return KernelLogMatches(last, if (added.isEmpty()) kept else kept + added)
}

internal fun logListIndex(records: List<Parse.KmsgRecord>, sequence: Long): Int {
    val index = records.binarySearchBy(sequence) { it.seq }
    return if (index < 0) -1 else records.lastIndex - index
}

internal fun logMatchRanges(message: String, term: String): List<IntRange> {
    if (term.isBlank()) return emptyList()
    return buildList {
        var offset = 0
        while (offset <= message.length - term.length) {
            val start = message.indexOf(term, offset, ignoreCase = true)
            if (start < 0) break
            offset = start + term.length
            add(start until offset)
        }
    }
}

@Composable
private fun KernelLogRow(record: Parse.KmsgRecord, term: String, selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val highlight = if (selected) SpanStyle(color = colors.onPrimary, background = colors.primary)
        else SpanStyle(color = colors.onSecondaryContainer, background = colors.secondaryContainer)
    val text = remember(record, term, highlight) {
        val line = logText(record)
        val messageStart = line.length - record.message.length
        buildAnnotatedString {
            append(line)
            for (range in logMatchRanges(record.message, term)) {
                addStyle(highlight, messageStart + range.first, messageStart + range.last + 1)
            }
        }
    }
    Row(Modifier.padding(horizontal = Space.s, vertical = 3.dp)) {
        Surface(color = if (selected) colors.primary else colors.primaryContainer, shape = MaterialTheme.shapes.extraSmall) {
            Text(record.seq.toString(), style = AppTheme.ext.monoSmall, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Spacer(Modifier.width(Space.s))
        Text(text, style = AppTheme.ext.monoSmall,
            color = if (isKernelLogError(record)) colors.error else colors.onSurface)
    }
}

internal fun logText(row: Parse.KmsgRecord): String {
    if (row.timeUs < 0) return row.message // Logcat includes its wall-clock timestamp.
    val fraction = (row.timeUs % 1_000_000).toString().padStart(6, '0')
    return "[${row.timeUs / 1_000_000}.$fraction] ${row.message}"
}
