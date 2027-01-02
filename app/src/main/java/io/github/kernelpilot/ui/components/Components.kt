package io.github.kernelpilot.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.text.TextStyle
import io.github.kernelpilot.ui.search.searchCardColor

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate

/** Shell-provided navigation callbacks, so screens never know how navigation is implemented. */
class NavActions(val back: () -> Unit)

val LocalNav = compositionLocalOf { NavActions {} }
val LocalSnackbar = compositionLocalOf { SnackbarHostState() }

/**
 * Common insets and snackbar for screens. Primary destinations use the dock label and can
 * supply tabs. Submenus place their heading in the content using SubmenuHeading.
 */
@Composable
fun ScreenScaffold(
    modifier: Modifier = Modifier,
    floatingActionButton: @Composable () -> Unit = {},
    belowBar: (@Composable () -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Scaffold(
        containerColor = colors.surface,
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets(bottom = LocalToolbarClearance.current)),
        modifier = modifier,
        topBar = {
            if (belowBar != null) {
                Column(Modifier.background(colors.surfaceContainerLow).windowInsetsPadding(
                    ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )) { belowBar() }
            }
        },
        floatingActionButton = floatingActionButton,
        snackbarHost = {
            SnackbarHost(LocalSnackbar.current) { data ->
                Snackbar(data, shape = MaterialTheme.shapes.large,
                    containerColor = colors.surfaceContainerHighest, contentColor = colors.onSurface,
                    actionColor = colors.primary, dismissActionContentColor = colors.onSurfaceVariant)
            }
        },
        content = content,
    )
}

@Composable
fun IconAction(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    ActionTooltip(label) {
        IconButton(onClick = onClick, enabled = enabled, shapes = IconButtonDefaults.shapes()) { Icon(icon, contentDescription = label) }
    }
}

@Composable
internal fun ActionTooltip(label: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier, propagateMinConstraints = true) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(label) } },
            state = rememberTooltipState(),
            content = content,
        )
    }
}

/** Section label above a group of segmented items. */
fun LazyListScope.section(title: String, key: String = "h_$title", topPadding: Dp = Space.xl) {
    item(key = key, contentType = "section") { SectionHeader(title, topPadding = topPadding) }
}

fun LazyListScope.section(@StringRes title: Int, topPadding: Dp = Space.xl) {
    item(key = "h_res_$title", contentType = "section") { SectionHeader(stringResource(title), topPadding = topPadding) }
}

@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, topPadding: Dp = Space.xl) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmallEmphasized,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = Space.gutter + Space.xs, end = Space.gutter, top = topPadding, bottom = Space.s).semantics { heading() },
    )
}

@Composable
internal fun Modifier.fadeOnEntry(): Modifier {
    if (LocalReducedMotion.current) return this
    val opacity = remember { Animatable(0f) }
    val scheme = MaterialTheme.motionScheme
    LaunchedEffect(opacity, scheme) { opacity.animateTo(1f, scheme.defaultEffectsSpec()) }
    return graphicsLayer { alpha = opacity.value }
}

/** Keep the measured content in place and reveal it only on its initial resolution. */
@Composable
internal fun Modifier.revealInitialValue(waiting: Boolean): Modifier {
    val initiallyWaiting = remember { waiting }
    if (!initiallyWaiting) return this
    var revealed by remember { mutableStateOf(false) }
    if (revealed) return this
    val opacity = remember { Animatable(0f) }
    val scheme = MaterialTheme.motionScheme
    LaunchedEffect(waiting, scheme) {
        if (!waiting) {
            opacity.animateTo(1f, scheme.fastEffectsSpec())
            revealed = true
        }
    }
    return graphicsLayer { alpha = opacity.value.coerceIn(0f, 1f) }
}

@Composable
fun ResolvedText(text: String, waiting: Boolean, modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyMedium, color: Color = Color.Unspecified,
    placeholder: String = "",
) {
    val reveal = modifier.revealInitialValue(waiting)
    Text(if (waiting) placeholder else text, if (waiting) modifier else reveal, style = style, color = color)
}

/** One row of a segmented group: shape and spacing come from its position in the group. */
@Composable
fun Segment(
    index: Int,
    count: Int,
    headline: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    overline: String? = null,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    supportingMono: Boolean = false,
    verticalAlignment: Alignment.Vertical = ListItemDefaults.verticalAlignment(),
    horizontalPadding: Dp = Space.gutter,
    supportingContent: (@Composable () -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    headlineColor: Color = Color.Unspecified,
    headlineContent: (@Composable () -> Unit)? = null,
) {
    val shapes = ListItemDefaults.segmentedShapes(index, count)
    val sup: (@Composable () -> Unit)? = supportingContent ?: supporting?.let {
        { Text(it, style = if (supportingMono) AppTheme.ext.monoSmall else MaterialTheme.typography.bodyMedium, maxLines = 6, overflow = TextOverflow.Ellipsis) }
    }
    val over: (@Composable () -> Unit)? = overline?.let { { Text(it) } }
    val colors = ListItemDefaults.segmentedColors(containerColor = searchCardColor(containerColor))
    val m = modifier.padding(horizontal = horizontalPadding).padding(bottom = if (index < count - 1) Space.segment else 0.dp)
    if (onClick != null) {
        SegmentedListItem(onClick = onClick, shapes = shapes, modifier = m, enabled = enabled, leadingContent = leading, trailingContent = trailing,
            overlineContent = over, supportingContent = sup, onLongClick = onLongClick, colors = colors,
            verticalAlignment = verticalAlignment) { if (headlineContent == null) Text(headline, color = headlineColor) else headlineContent() }
    } else {
        SegmentedListItem(shapes = shapes, modifier = m, enabled = enabled, leadingContent = leading, trailingContent = trailing,
            overlineContent = over, supportingContent = sup, colors = colors, verticalAlignment = verticalAlignment) { if (headlineContent == null) Text(headline, color = headlineColor) else headlineContent() }
    }
}

@Composable
fun AppSwitch(
    checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val iconMotion = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val thumb = updateTransition(checked, label = "Switch thumb")
    Switch(
        checked = checked, onCheckedChange = onCheckedChange, enabled = enabled,
        modifier = modifier.motionFrameRate(thumb.isRunning || thumb.currentState != thumb.targetState),
        thumbContent = {
            thumb.Crossfade(animationSpec = iconMotion) { on ->
                Icon(if (on) Icons.Rounded.Check else Icons.Rounded.Close, contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize))
            }
        },
        colors = SwitchDefaults.colors(
            checkedTrackColor = colors.primary,
            checkedThumbColor = colors.onPrimary,
            checkedIconColor = colors.primary,
            uncheckedTrackColor = colors.surfaceContainerHighest,
            uncheckedThumbColor = colors.outline,
            uncheckedBorderColor = colors.outline,
            uncheckedIconColor = colors.surfaceContainerHighest,
            disabledCheckedTrackColor = colors.onSurface.copy(alpha = 0.14f),
            disabledCheckedThumbColor = colors.surface,
            disabledCheckedIconColor = colors.onSurface.copy(alpha = 0.38f),
            disabledUncheckedTrackColor = colors.surfaceContainerLow,
            disabledUncheckedThumbColor = colors.onSurface.copy(alpha = 0.34f),
            disabledUncheckedBorderColor = colors.onSurface.copy(alpha = 0.2f),
            disabledUncheckedIconColor = colors.surfaceContainerLow,
        ),
    )
}

@Composable
fun SwitchSegment(
    index: Int, count: Int, headline: String, checked: Boolean, onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier, supporting: String? = null, enabled: Boolean = true, horizontalPadding: Dp = Space.gutter,
) {
    // Keep the card and its explanation readable when unavailable; only disable the toggle action.
    Segment(
        index, count, headline, modifier = modifier, supporting = supporting,
        enabled = true, onClick = if (enabled) ({ onChange(!checked) }) else null,
        horizontalPadding = horizontalPadding,
        trailing = { AppSwitch(checked = checked, onCheckedChange = null, enabled = enabled) },
    )
}

/** Tunable row: value as supporting text, apply-on-boot as a shape-morphing toggle. */
@Composable
fun TunableSegment(
    index: Int, count: Int, t: Tunable, boot: Boolean, onBoot: (Boolean) -> Unit, onClick: () -> Unit,
    title: String = t.spec.label, progress: String? = null, enabled: Boolean = true,
    onApply: ((String) -> Unit)? = null,
) {
    val status = when (t.availability) {
        Availability.NEEDS_ROOT -> stringResource(R.string.needs_root)
        Availability.UNREADABLE -> stringResource(R.string.unavailable)
        Availability.READ_ONLY -> stringResource(R.string.read_only)
        Availability.WRITABLE -> null
        Availability.DEFERRED -> stringResource(R.string.not_read_automatically)
        Availability.REFRESHING -> null
    }
    val onChoice = t.spec.switchOnChoice
    val offChoice = if (onApply != null && onChoice != null && t.choices.size == 2 && onChoice in t.choices &&
        t.value in t.choices && t.availability == Availability.WRITABLE) {
        t.choices.single { it != onChoice }
    } else null
    val supporting = progress ?: listOfNotNull(t.display.takeIf {
        offChoice == null && !t.spec.writeOnly && t.availability != Availability.DEFERRED
    }, status, t.spec.note).joinToString(" · ")
    val pending = t.availability == Availability.REFRESHING
    Segment(
        index, count, title,
        supportingContent = {
            ResolvedText(
                supporting,
                pending && t.raw == null,
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            )
        },
        enabled = true,
        onClick = if (enabled) onClick else null,
        trailing = {
            when {
                progress != null -> androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                offChoice != null && onChoice != null && onApply != null -> AppSwitch(
                    checked = t.value == onChoice,
                    onCheckedChange = { checked -> onApply(if (checked) onChoice else offChoice) },
                    enabled = enabled,
                    modifier = Modifier.semantics { contentDescription = title },
                )
                t.showsBootControl(boot) -> BootToggle(boot, enabled, onBoot)
                pending && (!t.spec.readOnly && t.spec.allowBoot || t.spec.switchOnChoice != null) ->
                    Spacer(Modifier.size(48.dp))
                pending && t.spec.readOnly -> Spacer(Modifier.size(20.dp))
                t.availability == Availability.READ_ONLY || t.availability == Availability.NEEDS_ROOT ->
                    Icon(Icons.Rounded.Lock, contentDescription = status,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        },
    )
}

/** "Apply on boot" toggle shared by every persisted setting; morphs shape when checked. */
@Composable
fun BootToggle(checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val label = stringResource(R.string.apply_on_boot)
    val colors = MaterialTheme.colorScheme
    FilledTonalIconToggleButton(
        checked = checked,
        onCheckedChange = onChange,
        enabled = enabled,
        shapes = IconButtonDefaults.toggleableShapes(),
        colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
            containerColor = colors.surfaceContainerHigh,
            contentColor = colors.onSurfaceVariant,
            checkedContainerColor = colors.primaryContainer,
            checkedContentColor = colors.onPrimaryContainer,
        ),
        modifier = Modifier.semantics { contentDescription = label },
    ) { Icon(Icons.Rounded.RestartAlt, contentDescription = null) }
}

@Composable
fun KeyValue(label: String, value: String, modifier: Modifier = Modifier, valueMono: Boolean = false) {
    Row(modifier.fillMaxWidth().padding(vertical = Space.xs), verticalAlignment = Alignment.Top) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(132.dp))
        Text(value, style = if (valueMono) AppTheme.ext.monoSmall else MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

internal enum class PanelDensity(val padding: Dp, val iconPadding: Dp, val headerGap: Dp) {
    DEFAULT(Space.l, Space.s, Space.m),
    DASHBOARD(Space.m, 5.dp, Space.s),
    COMPACT(Space.s, Space.xs, Space.xs),
}

/** Grouped surface. Opt in to resizing when the panel has an intentional size transition. */
@Composable
internal fun Panel(title: String, icon: ImageVector, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null, density: PanelDensity = PanelDensity.DEFAULT, animateSize: Boolean = false,
    content: @Composable () -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    val resize = if (!animateSize || LocalReducedMotion.current) Modifier
        else Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
    val click = if (onClick == null) Modifier else Modifier.clip(shape).clickable(role = Role.Button, onClick = onClick)
    Surface(
        shape = shape, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth().then(resize).then(click),
    ) {
        Column(Modifier.padding(density.padding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(density.iconPadding).size(20.dp))
                }
                Spacer(Modifier.width(if (density == PanelDensity.DEFAULT) Space.m else Space.s))
                Text(title, modifier = Modifier.weight(1f).semantics { heading() },
                    style = if (density == PanelDensity.DEFAULT) MaterialTheme.typography.titleLargeEmphasized
                        else MaterialTheme.typography.titleMediumEmphasized)
                action?.invoke()
                if (onClick != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(density.headerGap))
            content()
        }
    }
}

/** Value + caption pair used in monitor stat strips. */
@Composable
fun RowScope.Stat(label: String, value: String, waiting: Boolean = false) {
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        ResolvedText(value, waiting, style = MaterialTheme.typography.titleMedium)
    }
}

/**
 * Modal bottom sheet that always animates out before it leaves composition. [content] receives
 * `close`, which slides the sheet away and then runs its argument; dismissing by gesture or
 * scrim calls [onDismiss] after the sheet's own exit animation.
 */
@Composable
fun AppSheet(
    onDismiss: () -> Unit,
    allowPartialExpansion: Boolean = false,
    properties: ModalBottomSheetProperties = ModalBottomSheetProperties(),
    onTargetOpenChange: ((Boolean) -> Unit)? = null,
    content: @Composable ColumnScope.(close: (after: () -> Unit) -> Unit) -> Unit,
) {
    val state = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = if (allowPartialExpansion) SheetValue.entries.toSet() else setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    if (onTargetOpenChange != null) {
        var opened by remember { mutableStateOf(false) }
        LaunchedEffect(state.targetValue) {
            if (state.targetValue != SheetValue.Hidden) {
                opened = true
                onTargetOpenChange(true)
            } else if (opened) {
                onTargetOpenChange(false)
            }
        }
    }
    val scope = rememberCoroutineScope()
    val close: (() -> Unit) -> Unit = { after ->
        onTargetOpenChange?.invoke(false)
        scope.launch {
            state.hide()
            if (!state.isVisible) {
                onDismiss()
                after()
            }
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, properties = properties,
        modifier = Modifier.motionFrameRate(state.isAnimationRunning || state.currentValue != state.targetValue),
    ) { content(close) }
}

@Composable
fun Loading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingIndicator(Modifier.size(64.dp)) }
}

/** Place the last (empty-state) item in the space left below the list's actions. */
object CenterEmptyListItem : Arrangement.Vertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        with(Arrangement.Top) { arrange(totalSize, sizes, outPositions) }
        if (sizes.isNotEmpty()) {
            outPositions[sizes.lastIndex] += (totalSize - sizes.sum()).coerceAtLeast(0) / 2
        }
    }
}

@Composable
fun EmptyState(
    icon: ImageVector, text: String, modifier: Modifier = Modifier, compact: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier.fillMaxWidth().padding(if (compact) Space.l else Space.xxl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Space.m, Alignment.CenterVertically),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(if (compact) 28.dp else 40.dp))
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action?.invoke()
    }
}

/** Inline notice (info/warning) used for paths, root requirements and caveats. */
@Composable
fun Notice(icon: ImageVector, text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.secondaryContainer, action: (@Composable () -> Unit)? = null) {
    Surface(color = color, shape = MaterialTheme.shapes.large, modifier = modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.xs)) {
        Row(Modifier.padding(Space.l), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(Space.m))
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            action?.invoke()
        }
    }
}
