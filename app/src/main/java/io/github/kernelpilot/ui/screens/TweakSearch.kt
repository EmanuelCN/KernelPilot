package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideogameAsset
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.FilledSearchField
import io.github.kernelpilot.ui.components.keepFirstCharacters
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.nav.*
import io.github.kernelpilot.ui.search.SearchCategory
import io.github.kernelpilot.ui.search.SearchEntry
import io.github.kernelpilot.ui.search.SearchSnapshot
import io.github.kernelpilot.ui.search.kernelLanding
import io.github.kernelpilot.ui.search.searchEntries
import io.github.kernelpilot.ui.search.searchNormalize
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private data class SearchRequest(val query: String, val category: SearchCategory?, val index: SearchSnapshot)

private data class SearchResults(val request: SearchRequest, val words: List<String>, val entries: List<SearchEntry>)

private class SearchModel : ViewModel() {
    var lastResults: SearchResults? = null
    var resetScroll = false
}

@Composable
internal fun TweakSearchScreen(onResult: (SearchLanding) -> Unit) {
    val focus = LocalFocusManager.current
    val transitions = motion
    val propertyEditor = graph.propertyEditor
    LaunchedEffect(propertyEditor) { propertyEditor.refresh(onlyIfEmpty = true) }
    val index by graph.search.index.collectAsStateWithLifecycle()
    val query = rememberTextFieldState()
    var selected by rememberSaveable { mutableStateOf<SearchCategory?>(null) }
    val hasQuery by remember(query) { computedStateOf { query.text.isNotBlank() } }
    val searching = hasQuery || selected != null
    val resultsList = rememberLazyListState()
    val browseList = rememberLazyListState()
    val model = viewModel { SearchModel() }
    val results by produceState(model.lastResults, query, model, resultsList) {
        snapshotFlow { SearchRequest(query.text.toString(), selected, index) }.collectLatest { request ->
            val text = request.query
            if (text.isBlank() && request.category == null) {
                model.resetScroll = true
                return@collectLatest
            }
            val previous = model.lastResults
            val current = previous?.takeIf { it.request == request } ?: withContext(Dispatchers.Default) {
                SearchResults(request, searchNormalize(text).split(' ').filter(String::isNotEmpty).distinct(),
                    searchEntries(request.index.entries, text, request.category))
            }
            if (!text.contentEquals(query.text) || request.category != selected || request.index !== index) return@collectLatest
            if (model.resetScroll || previous != null && previous.request.query != text) {
                // Reset against the new list so stable keys cannot anchor it to an older result.
                resultsList.requestScrollToItem(0)
                model.resetScroll = false
            }
            model.lastResults = current
            value = current
        }
    }

    fun select(category: SearchCategory?) {
        if (category == selected) return
        if (!searching) focus.clearFocus()
        model.resetScroll = true
        selected = category
    }

    ScreenScaffold { padding ->
        Column(Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(top = padding.calculateTopPadding() + Space.s).imePadding()) {
            SubmenuHeading(stringResource(R.string.search_title))
            FilledSearchField(query, stringResource(R.string.search_hint), remember { keepFirstCharacters(160) })
            AnimatedContent(searching, Modifier.weight(1f), transitionSpec = { transitions.fadeThrough() },
                label = "Search results") { showResults ->
                if (showResults) {
                    SearchResultList(results, SearchCategory.entries, selected, resultsList, padding.calculateBottomPadding(),
                        onCategory = ::select, onClick = { entry ->
                            if (graph.search.isCurrent(entry)) {
                                focus.clearFocus()
                                onResult(entry.destination)
                            }
                        })
                } else {
                    SearchCategories(SearchCategory.entries, browseList, padding.calculateBottomPadding(), ::select)
                }
            }
        }
    }
}

@Composable
private fun SearchCategories(
    categories: List<SearchCategory>, state: LazyListState, bottom: Dp,
    onCategory: (SearchCategory) -> Unit,
) {
    val rows = remember(categories) { categories.chunked(2) }
    LazyColumn(
        Modifier.fillMaxSize(), state = state,
        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.m, bottom = bottom + Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.segment),
    ) {
        item("browse", contentType = "heading") {
            Text(stringResource(R.string.search_browse), Modifier.padding(bottom = Space.s),
                style = MaterialTheme.typography.titleSmallEmphasized)
        }
        itemsIndexed(rows, key = { _, row -> row.first().name }, contentType = { _, _ -> "category_row" }) { index, row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.segment)) {
                row.forEachIndexed { column, category ->
                    SearchCategoryCard(category, index == 0, index == rows.lastIndex, column == 0,
                        Modifier.weight(1f).fillMaxHeight()) { onCategory(category) }
                }
                if (row.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun SearchCategoryCard(
    category: SearchCategory, first: Boolean, last: Boolean, leading: Boolean,
    modifier: Modifier, onClick: () -> Unit,
) {
    val outer = 20.dp
    val inner = 4.dp
    val shape = RoundedCornerShape(
        topStart = if (first && leading) outer else inner,
        topEnd = if (first && !leading) outer else inner,
        bottomEnd = if (last && !leading) outer else inner,
        bottomStart = if (last && leading) outer else inner,
    )
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onClick, modifier = modifier, shape = shape, color = colors.surfaceContainer) {
        Column(Modifier.heightIn(min = 88.dp).padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Icon(category.icon, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Text(stringResource(category.title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(category.description), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal val SearchCategory.icon get() = when (this) {
    SearchCategory.CPU -> Icons.Rounded.DeveloperBoard
    SearchCategory.GPU -> Icons.Rounded.VideogameAsset
    SearchCategory.MEMORY -> Icons.Rounded.Memory
    SearchCategory.BUS -> Icons.Rounded.Layers
    SearchCategory.SCHEDULER -> Icons.Rounded.Schedule
    SearchCategory.MISC -> Icons.Rounded.Tune
    SearchCategory.IO -> Icons.Rounded.Storage
    SearchCategory.CUSTOM -> Icons.Rounded.Terminal
    SearchCategory.LIVE -> Icons.Rounded.Monitor
    SearchCategory.BATTERY -> Icons.Rounded.BatteryStd
    SearchCategory.PROFILES, SearchCategory.TOOLS -> Icons.Rounded.Widgets
    SearchCategory.SETTINGS -> Icons.Rounded.Settings
    SearchCategory.OVERVIEW -> Icons.Rounded.Dashboard
}

@Composable
private fun SearchResultList(
    results: SearchResults?, categories: List<SearchCategory>, selected: SearchCategory?, state: LazyListState,
    bottom: Dp, onCategory: (SearchCategory?) -> Unit, onClick: (SearchEntry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        LazyRow(contentPadding = PaddingValues(horizontal = Space.gutter),
            horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            item("all", contentType = "filter") {
                FilterChip(selected == null, { onCategory(null) }, label = { Text(stringResource(R.string.search_all)) })
            }
            items(categories, key = { it.name }, contentType = { "filter" }) { category ->
                FilterChip(category == selected, { onCategory(category) }, label = { Text(stringResource(category.title)) })
            }
        }
        if (results == null) return@Column
        val entries = results.entries
        if (entries.isEmpty()) {
            EmptyState(Icons.Rounded.SearchOff, stringResource(R.string.search_empty), Modifier.weight(1f))
        } else {
            Text(pluralStringResource(R.plurals.search_count, entries.size, entries.size),
                Modifier.padding(start = Space.gutter, bottom = Space.s),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            LazyColumn(state = state, contentPadding = PaddingValues(bottom = bottom + Space.l)) {
                itemsIndexed(entries, key = { _, entry -> entry.key }, contentType = { _, _ -> "result" }) { index, entry ->
                    Segment(index, entries.size, entry.title, onClick = { onClick(entry) },
                        trailing = { Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(16.dp), colors.onSurfaceVariant) },
                        headlineContent = { Text(highlightMatches(entry.title, results.words, colors.primary)) },
                        supportingContent = {
                            Column {
                                Text(highlightMatches(entry.hierarchy, results.words, colors.primary),
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                                entry.path?.let { path ->
                                    Text(highlightMatches(path, results.words, colors.primary), style = AppTheme.ext.monoSmall,
                                        color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        })
                }
            }
        }
    }
}

private fun highlightMatches(text: String, words: List<String>, color: Color): AnnotatedString = buildAnnotatedString {
    append(text)
    val matched = SpanStyle(color = color, fontWeight = FontWeight.SemiBold)
    for (word in words) {
        var index = text.indexOf(word, ignoreCase = true)
        while (index >= 0) {
            addStyle(matched, index, index + word.length)
            index = text.indexOf(word, startIndex = index + word.length, ignoreCase = true)
        }
    }
}

@Composable
fun TweakTargetScreen(target: TweakTarget) {
    val landing = kernelLanding(target.section, target.id, target.group) ?: return
    CompositionLocalProvider(LocalSearchLanding provides landing) {
        when (val route = landing.route) {
            is KernelSection -> KernelSettingsScreen(initialTab = route.tab)
            is GovernorParams -> GovernorParamsScreen(route.clusterKey)
            is IoTunables -> IoTunablesScreen(route.device)
            is SchedulerTunables -> SchedulerTunablesScreen(route.group)
            BusControl -> BusControlScreen()
            EemTunables -> EemTunablesScreen()
            PpmTunables -> PpmTunablesScreen()
            CoreControl -> CoreControlScreen()
            CgroupsRoute -> CgroupsScreen()
            else -> Unit
        }
    }
}
