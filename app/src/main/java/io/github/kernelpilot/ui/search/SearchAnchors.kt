package io.github.kernelpilot.ui.search

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import kotlinx.coroutines.delay
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.lerp

/** Locate an item by its existing lazy layout key, including any conditional items ahead of it. */
private class AnchorIndex(private val anchor: String) {
    var position = -1
        private set
    private var count = 0

    fun items(size: Int, key: ((Int) -> Any)?) {
        if (position < 0 && key != null) {
            for (i in 0 until size) {
                if (key(i).toString() == anchor) {
                    position = count + i
                    break
                }
            }
        }
        count += size
    }
}

@Composable
internal fun SearchLazyColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    anchor: String? = LocalSearchLanding.current?.anchor,
    content: LazyListScope.() -> Unit,
) {
    val adapted = if (anchor == null) content else {
        // The DSL pass enumerates keys without composing or measuring any item.
        val index by remember(anchor, content) { derivedStateOf { ListAnchors(anchor).apply(content).position } }
        RevealSearchPosition(index) { state.scrollToItem(it) }
        if (LocalSearchLanding.current?.detail == null) {
            remember(anchor, content) { { content(ListAnchors(anchor, this)) } }
        } else content
    }
    LazyColumn(modifier, state, contentPadding, verticalArrangement = verticalArrangement,
        horizontalAlignment = horizontalAlignment, content = adapted)
}

@Composable
internal fun RevealSearchPosition(index: Int, scrollTo: suspend (Int) -> Unit) {
    var done by rememberSaveable { mutableStateOf(false) }
    if (!done && index >= 0) LaunchedEffect(index) {
        scrollTo(index)
        done = true
    }
}

private class ListAnchors(private val anchor: String, private val delegate: LazyListScope? = null) : LazyListScope {
    private val index = AnchorIndex(anchor)
    val position get() = index.position

    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        if (delegate == null) index.items(1, key?.let { { _ -> it } })
        else delegate.item(key, contentType) { HighlightItem(key, this@ListAnchors.anchor) { content() } }
    }

    override fun items(count: Int, key: ((Int) -> Any)?, contentType: (Int) -> Any?,
        itemContent: @Composable LazyItemScope.(Int) -> Unit,
    ) {
        if (delegate == null) index.items(count, key)
        else delegate.items(count, key, contentType) { i -> HighlightItem(key?.invoke(i), this@ListAnchors.anchor) { itemContent(i) } }
    }

    override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(Int) -> Unit) {
        if (delegate == null) index.items(1, key?.let { { _ -> it } })
        else delegate.stickyHeader(key, contentType) { i -> HighlightItem(key, this@ListAnchors.anchor) { content(i) } }
    }
}

private val LocalSearchCardTint = staticCompositionLocalOf<State<Float>?> { null }

@Composable
internal fun searchCardColor(container: Color): Color {
    val tint = LocalSearchCardTint.current ?: return container
    return lerp(container, MaterialTheme.colorScheme.primary, tint.value)
}

@Composable
internal fun SearchAnchoredCard(key: String?, content: @Composable () -> Unit) {
    if (key != null && LocalSearchLanding.current?.anchor == key) HighlightItem(key, key, content)
    else content()
}

@Composable
private fun HighlightItem(key: Any?, anchor: String, content: @Composable () -> Unit) {
    if (key?.toString() != anchor) {
        content()
        return
    }
    val tint = rememberSearchTint(anchor)
    Box(tint?.visibility ?: Modifier) {
        CompositionLocalProvider(LocalSearchCardTint provides tint?.amount, content = content)
    }
}

@Composable
internal fun Modifier.searchAnchor(key: Int): Modifier = searchAnchor(key.toString())

@Composable
internal fun Modifier.searchAnchor(key: String): Modifier {
    if (LocalSearchLanding.current?.anchor != key) return this
    return revealAnchor(key)
}

@Composable
internal fun Modifier.searchDetail(key: Int): Modifier {
    if (LocalSearchLanding.current?.detail != key.toString()) return this
    return revealAnchor(key.toString())
}

@Composable
private fun Modifier.revealAnchor(key: String): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var revealed by rememberSaveable(key) { mutableStateOf(false) }
    if (!revealed) {
        LaunchedEffect(key) {
            // The requester needs its parent scroll container to finish placement.
            withFrameNanos { }
            requester.bringIntoView()
            revealed = true
        }
    }
    return bringIntoViewRequester(requester).searchHighlight(key)
}

@Composable
private fun Modifier.searchHighlight(key: String): Modifier {
    val tint = rememberSearchTint(key) ?: return this
    val color = MaterialTheme.colorScheme.primary
    val shape = MaterialTheme.shapes.medium
    return then(tint.visibility).drawWithCache {
        val surface = shape.createOutline(size, layoutDirection, this)
        onDrawWithContent {
            drawContent()
            drawOutline(surface, color, alpha = tint.amount.value)
        }
    }
}

private data class SearchTint(val visibility: Modifier, val amount: State<Float>)

@Composable
private fun rememberSearchTint(key: String): SearchTint? {
    var shown by rememberSaveable(key) { mutableStateOf(false) }
    if (shown) return null
    var visible by remember { mutableStateOf(false) }
    val amount = remember { Animatable(0f) }
    val motion = MaterialTheme.motionScheme
    if (visible) LaunchedEffect(key) {
        amount.snapTo(0.20f)
        delay(1000)
        amount.animateTo(0f, motion.defaultEffectsSpec())
        shown = true
    }
    return SearchTint(Modifier.onVisibilityChanged(minFractionVisible = 0.3f) { visible = it }, amount.asState())
}
