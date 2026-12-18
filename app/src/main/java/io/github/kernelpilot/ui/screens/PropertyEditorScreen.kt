package io.github.kernelpilot.ui.screens

import android.content.ClipData
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.PropertyEditor
import io.github.kernelpilot.kernel.PropertyEntry
import io.github.kernelpilot.kernel.Props
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.FilledSearchField
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.coroutineContext

internal enum class PropertyFilter(val label: Int) {
    ALL(R.string.props_all), MODIFIED(R.string.props_modified), ON_BOOT(R.string.props_on_boot),
}

internal class PropertyBrowserState {
    val query = TextFieldState()
    private var publishedQuery = ""
    var filter by mutableStateOf(PropertyFilter.ALL)
        private set
    var descending by mutableStateOf(false)
        private set
    val listState = LazyListState()
    var resetScroll = false
        private set
    var shown by mutableStateOf<List<PropertyEntry>?>(null, referentialEqualityPolicy())
        private set

    fun select(next: PropertyFilter) {
        if (next == filter) return
        filter = next
        resetScroll = true
    }

    fun reverse() {
        descending = !descending
        resetScroll = true
    }

    fun publish(text: String, rows: List<PropertyEntry>) {
        if (resetScroll || text != publishedQuery) {
            publishedQuery = text
            listState.requestScrollToItem(0)
            resetScroll = false
        }
        shown = rows
    }
}

private data class PropertySheetTarget(val entry: PropertyEntry?)

@Composable
internal fun PropsScreen() {
    val editor = graph.propertyEditor
    val landing = LocalSearchLanding.current
    val browser = if (landing?.detail == null) graph.propertyBrowser else remember(landing) { PropertyBrowserState() }
    val snapshot by editor.snapshot.collectAsStateWithLifecycle()
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val app = graph.app
    var target by remember { mutableStateOf<PropertySheetTarget?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var openedLanding by rememberSaveable(landing) { mutableStateOf(false) }
    val filter = browser.filter
    val descending = browser.descending

    LaunchedEffect(editor) { loadFailed = !editor.refresh() }
    LaunchedEffect(landing, snapshot) {
        val name = landing?.detail ?: return@LaunchedEffect
        if (openedLanding || landing.anchor != "property") return@LaunchedEffect
        val entry = editor.find(name) ?: return@LaunchedEffect
        openedLanding = true
        target = PropertySheetTarget(entry)
    }
    LaunchedEffect(browser, snapshot, filter, descending) {
        val rows = snapshot ?: return@LaunchedEffect
        snapshotFlow { browser.query.text.toString() }.collectLatest { query ->
            val shown = withContext(Dispatchers.Default) {
                val ordered = if (descending) rows.asReversed() else rows
                val needle = query.trim().lowercase(Locale.ROOT)
                if (needle.isEmpty() && filter == PropertyFilter.ALL) ordered
                else ordered.filterIndexed { index, row ->
                    if (index % 32 == 0) coroutineContext.ensureActive()
                    val matchesFilter = when (filter) {
                        PropertyFilter.ALL -> true
                        PropertyFilter.MODIFIED -> row.modified
                        PropertyFilter.ON_BOOT -> row.onBoot
                    }
                    matchesFilter && (needle.isEmpty() || needle in row.searchName || needle in row.searchValue)
                }
            }
            if (editor.snapshot.value === rows && query.contentEquals(browser.query.text) &&
                filter == browser.filter && descending == browser.descending) browser.publish(query, shown)
        }
    }

    ScreenScaffold { padding ->
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(top = padding.calculateTopPadding() + Space.s).imePadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(bottom = Space.s),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.nav_props), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall)
                FilledTonalButton(
                    onClick = { focus.clearFocus(); target = PropertySheetTarget(null) },
                    shapes = ButtonDefaults.shapes(),
                    contentPadding = PaddingValues(horizontal = Space.m),
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.add), Modifier.padding(start = Space.xs))
                }
            }
            FilledSearchField(browser.query, stringResource(R.string.search_props))
            PropertyFilters(browser)
            PropertyList(
                browser, padding, loadFailed,
                retry = { scope.launch { loadFailed = !editor.refresh() } },
                edit = { entry -> focus.clearFocus(); target = PropertySheetTarget(entry) },
            )
        }
    }

    target?.let { active ->
        key(active) {
            PropertySheet(editor, active.entry, onDismiss = { target = null }) { name, deleted ->
                scope.launch {
                    snackbar.showSnackbar(app.getString(if (deleted) R.string.prop_deleted else R.string.prop_set, name))
                }
            }
        }
    }
}

@Composable
private fun PropertyFilters(browser: PropertyBrowserState) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            for (filter in PropertyFilter.entries) {
                val selected = browser.filter == filter
                FilterChip(
                    selected = selected, onClick = { browser.select(filter) },
                    label = { Text(stringResource(filter.label)) },
                    leadingIcon = if (selected) {
                        { Icon(Icons.Rounded.Check, null, Modifier.size(14.dp)) }
                    } else null,
                    shape = CircleShape,
                )
            }
        }
        val descending = browser.descending
        val rotation = animateFloatAsState(
            if (descending) 0f else 180f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "Property sort",
        )
        FilledTonalIconButton(
            onClick = browser::reverse,
            modifier = Modifier.minimumInteractiveComponentSize()
                .size(width = 52.dp, height = IconButtonDefaults.extraSmallContainerSize().height),
            shapes = IconButtonDefaults.shapes(),
        ) {
            Icon(
                Icons.AutoMirrored.Rounded.Sort,
                stringResource(if (descending) R.string.props_sort_desc else R.string.props_sort_asc),
                Modifier.size(20.dp).graphicsLayer { rotationX = rotation.value },
            )
        }
    }
}

@Composable
private fun PropertyList(
    browser: PropertyBrowserState, padding: PaddingValues, loadFailed: Boolean, retry: () -> Unit,
    edit: (PropertyEntry) -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val rows = browser.shown
    if (rows.isNullOrEmpty()) {
        Box(Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding()), contentAlignment = Alignment.Center) {
            if (loadFailed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.props_load_failed))
                    TextButton(onClick = retry) { Text(stringResource(R.string.retry)) }
                }
            } else if (rows != null) {
                Text(stringResource(R.string.props_no_matches), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    } else {
        LazyColumn(
            Modifier.fillMaxSize(), state = browser.listState,
            contentPadding = PaddingValues(bottom = padding.calculateBottomPadding() + Space.s),
        ) {
            itemsIndexed(rows, key = { _, row -> row.name }, contentType = { _, _ -> "property" }) { index, row ->
                PropertyRow(
                    index, rows.size, row,
                    Modifier.animateItem(fadeInSpec = null, placementSpec = motion.fastSpatialSpec(), fadeOutSpec = null),
                    onClick = { edit(row) },
                )
            }
        }
    }
}

@Composable
private fun PropertyRow(index: Int, count: Int, row: PropertyEntry, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Segment(
        index, count, row.name, modifier = modifier, onClick = onClick,
        containerColor = if (row.modified) colors.surfaceContainerHigh else colors.surfaceContainer,
        headlineContent = {
            Text(row.displayName, style = MaterialTheme.typography.titleMedium,
                color = if (row.modified) colors.primary else colors.onSurface)
        },
        supportingContent = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(propertyValue(row.value), Modifier.weight(1f), style = propertyValueStyle(),
                    color = colors.onSurfaceVariant)
                if (row.pending != null) Icon(Icons.Rounded.Info, stringResource(R.string.restore_review_required),
                    Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                if (row.onBoot) Icon(Icons.Rounded.PowerSettingsNew, stringResource(R.string.apply_on_boot),
                    Modifier.size(14.dp), tint = colors.onSurfaceVariant)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(16.dp), tint = colors.outline)
            }
        },
    )
}

@Composable
private fun propertyValueStyle() = AppTheme.ext.mono.copy(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium)

@Composable
private fun propertyValue(value: String?): String =
    value?.ifEmpty { "\"\"" } ?: stringResource(R.string.props_unset)

@Composable
private fun PropertySheet(
    editor: PropertyEditor, entry: PropertyEntry?, onDismiss: () -> Unit,
    onSuccess: (name: String, deleted: Boolean) -> Unit,
) {
    val adding = entry == null
    val nameLabel = stringResource(R.string.props_name)
    val focus = LocalFocusManager.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val nameField = rememberTextFieldState(entry?.name.orEmpty())
    val valueField = rememberTextFieldState(entry?.pending?.value ?: entry?.value.orEmpty())
    val name = nameField.text.toString()
    val value = valueField.text.toString()
    var onBoot by rememberSaveable { mutableStateOf(entry?.pending?.onBoot ?: (entry?.onBoot == true)) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember(name, value, onBoot) { mutableStateOf<String?>(null) }
    val nameValid = if (adding) Props.validNewName(name) else Props.validName(name)
    val duplicate = adding && nameValid && editor.find(name) != null
    val valueValid = Props.validValue(value)
    val changed = entry == null || entry.pending != null || value != entry.value.orEmpty() || onBoot != entry.onBoot

    AppSheet(onDismiss) { close ->
        fun submit(deleted: Boolean = false, change: suspend () -> Props.Result?) {
            if (busy) return
            focus.clearFocus()
            busy = true
            failure = null
            scope.launch {
                when (val result = change()) {
                    is Props.Result.Error -> {
                        failure = result.msg
                        busy = false
                    }
                    else -> {
                        onSuccess(name, deleted)
                        close {}
                    }
                }
            }
        }

        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
                .verticalScroll(rememberScrollState()).padding(start = Space.gutter, end = Space.gutter, bottom = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (adding) R.string.props_add else R.string.edit_property),
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                )
                IconAction(Icons.Rounded.Close, stringResource(R.string.cancel), onClick = { close {} })
            }
            if (entry == null) {
                OutlinedTextField(
                    nameField, Modifier.fillMaxWidth(),
                    label = { Text(nameLabel) }, lineLimits = TextFieldLineLimits.SingleLine, enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    isError = duplicate || name.isNotEmpty() && !nameValid,
                    supportingText = when {
                        duplicate -> { { Text(stringResource(R.string.props_duplicate)) } }
                        name.isNotEmpty() && !nameValid -> { { Text(stringResource(R.string.props_invalid_name)) } }
                        else -> null
                    },
                )
            } else {
                PropertyName(entry, nameLabel) {
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(nameLabel, entry.name))) }
                }
            }

            OutlinedTextField(
                valueField, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.value)) }, textStyle = propertyValueStyle(),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4), enabled = !busy, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                isError = !valueValid, supportingText = if (valueValid) null else {
                    { Text(stringResource(R.string.props_invalid_value)) }
                },
            )
            SwitchSegment(
                0, 1, stringResource(R.string.apply_on_boot), onBoot,
                onChange = { onBoot = it }, supporting = stringResource(R.string.props_boot_hint),
                horizontalPadding = 0.dp, enabled = !busy,
            )
            if (entry?.pending != null) {
                Text(stringResource(R.string.restore_property_review), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { submit { editor.discardImported(entry.name) } }, enabled = !busy) {
                    Text(stringResource(R.string.restore_discard_draft))
                }
            }
            if (entry?.bootValue != null && entry.bootValue != entry.value) {
                Text(stringResource(R.string.props_saved_boot_value, propertyValue(entry.bootValue)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                Icon(Icons.Rounded.Info, null, Modifier.size(14.dp), tint = color)
                Text(stringResource(R.string.props_note), style = MaterialTheme.typography.bodySmall, color = color)
            }
            if (entry != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (entry.original != null && (entry.value != entry.original || entry.onBoot)) {
                        TextButton(onClick = { submit { editor.restore(entry.name) } }, enabled = !busy,
                            shapes = ButtonDefaults.shapes()) {
                            Icon(Icons.Rounded.Restore, null, Modifier.size(16.dp))
                            Text(stringResource(R.string.props_restore), Modifier.padding(start = Space.xs))
                        }
                    } else Box(Modifier.weight(1f))
                    TextButton(onClick = { focus.clearFocus(); confirming = true }, enabled = !busy,
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.delete), Modifier.padding(start = Space.xs))
                    }
                }
            }
            failure?.let {
                Text(stringResource(R.string.prop_failed, it), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    submit {
                        if (entry != null && entry.pending == null && value == entry.value.orEmpty()) editor.setOnBoot(name, onBoot)
                        else editor.save(name, value, onBoot, adding)
                    }
                },
                modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes(),
                enabled = !busy && changed && nameValid && valueValid && !duplicate,
            ) { Text(stringResource(if (adding) R.string.props_add else R.string.props_apply)) }
        }

        if (confirming && entry != null) AppDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.props_delete_title)) },
            text = { Text(stringResource(R.string.props_delete_body, entry.name)) },
            confirmButton = {
                TextButton(onClick = { confirming = false; submit(deleted = true) { editor.delete(entry.name) } },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PropertyName(entry: PropertyEntry, label: String, copy: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Space.m).padding(bottom = Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                IconAction(Icons.Rounded.ContentCopy, stringResource(R.string.props_copy_name), onClick = copy)
            }
            SelectionContainer {
                Text(entry.name, style = propertyValueStyle().copy(lineBreak = LineBreak.Paragraph))
            }
            if (entry.original != null) {
                Text(stringResource(R.string.props_original, propertyValue(entry.original)),
                    Modifier.padding(top = Space.xs), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
