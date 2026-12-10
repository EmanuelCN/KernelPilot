package io.github.kernelpilot.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.flash.BootSlot
import io.github.kernelpilot.flash.BootSlotInfo
import io.github.kernelpilot.flash.BootSlotRestriction
import io.github.kernelpilot.flash.BootSlotVisibility
import io.github.kernelpilot.flash.BootSlotsState
import io.github.kernelpilot.flash.NextBootAvailability
import io.github.kernelpilot.flash.SlotFlag
import io.github.kernelpilot.flash.SlotImageDetails
import io.github.kernelpilot.flash.SlotImageInspector
import io.github.kernelpilot.flash.SwitchOutcome
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.IconAction
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BootSlotsSection(flashRunning: Boolean) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val state by graph.bootSlots.state.collectAsStateWithLifecycle()
    val rootState by graph.priv.state.collectAsStateWithLifecycle()

    var sheetInitialSlot by remember { mutableStateOf<BootSlot?>(null) }
    var sheetError by remember { mutableStateOf<String?>(null) }
    var rebootConfirmSlot by remember { mutableStateOf<BootSlot?>(null) }
    var slotImagesCache by remember { mutableStateOf<Map<BootSlot, List<SlotImageDetails>>>(emptyMap()) }
    var inspectingSlot by remember { mutableStateOf<BootSlot?>(null) }

    LifecycleResumeEffect(Unit) {
        scope.launch { graph.bootSlots.refresh() }
        onPauseOrDispose {}
    }

    var lastRoot by remember { mutableStateOf(rootState) }
    LaunchedEffect(rootState) {
        if (rootState != lastRoot) {
            lastRoot = rootState
            slotImagesCache = emptyMap()
            graph.bootSlots.refresh()
        }
    }

    var lastFlashRunning by remember { mutableStateOf(flashRunning) }
    LaunchedEffect(flashRunning) {
        if (flashRunning != lastFlashRunning) {
            lastFlashRunning = flashRunning
            if (!flashRunning) slotImagesCache = emptyMap()
            graph.bootSlots.refresh()
        }
    }

    if (state.visibility != BootSlotVisibility.VISIBLE) return

    val colors = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val runningTrailing = state.runningSlot?.let { stringResource(R.string.boot_slot_running_header, it.letter) }
    val nextKnown = state.nextBootAvailability == NextBootAvailability.KNOWN
    val switching = state.switchingTo != null
    val openSheet: (BootSlot) -> Unit = { slot ->
        if (!switching) {
            sheetError = null
            sheetInitialSlot = slot
        }
    }

    FlashSection(R.string.boot_slots, trailing = runningTrailing)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
    ) {
        val resize = if (reducedMotion) Modifier else Modifier.animateContentSize(motionScheme.defaultSpatialSpec())
        Column(
            modifier = Modifier.padding(Space.m).then(resize),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 275.dp || LocalDensity.current.fontScale > 1.4f
                if (stacked) {
                    Column(
                        Modifier.fillMaxWidth().selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        BootSlotCard(
                            slot = BootSlot.A,
                            info = state.info(BootSlot.A),
                            isRunning = state.runningSlot == BootSlot.A,
                            runningKnown = state.runningSlot != null,
                            isNextBoot = nextKnown && state.nextBootSlot == BootSlot.A,
                            restrictionPresent = state.restriction != null,
                            enabled = !switching,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { openSheet(BootSlot.A) },
                        )
                        BootSlotCard(
                            slot = BootSlot.B,
                            info = state.info(BootSlot.B),
                            isRunning = state.runningSlot == BootSlot.B,
                            runningKnown = state.runningSlot != null,
                            isNextBoot = nextKnown && state.nextBootSlot == BootSlot.B,
                            restrictionPresent = state.restriction != null,
                            enabled = !switching,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { openSheet(BootSlot.B) },
                        )
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Max).selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        BootSlotCard(
                            slot = BootSlot.A,
                            info = state.info(BootSlot.A),
                            isRunning = state.runningSlot == BootSlot.A,
                            runningKnown = state.runningSlot != null,
                            isNextBoot = nextKnown && state.nextBootSlot == BootSlot.A,
                            restrictionPresent = state.restriction != null,
                            enabled = !switching,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onClick = { openSheet(BootSlot.A) },
                        )
                        BootSlotCard(
                            slot = BootSlot.B,
                            info = state.info(BootSlot.B),
                            isRunning = state.runningSlot == BootSlot.B,
                            runningKnown = state.runningSlot != null,
                            isNextBoot = nextKnown && state.nextBootSlot == BootSlot.B,
                            restrictionPresent = state.restriction != null,
                            enabled = !switching,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            onClick = { openSheet(BootSlot.B) },
                        )
                    }
                }
            }

            if (switching || (state.loading && state.runningSlot == null && state.restriction == null)) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }

            state.restriction?.let { restriction ->
                RestrictionNotice(
                    restriction = restriction,
                    onGrantRoot = { scope.launch { graph.bootSlots.refresh(requestRoot = true) } },
                    onRetry = { scope.launch { graph.bootSlots.refresh() } },
                    enabled = !state.loading && !switching,
                )
            } ?: when (state.nextBootAvailability) {
                NextBootAvailability.KNOWN -> Unit
                NextBootAvailability.UNSUPPORTED -> InlineHint(Icons.Rounded.Info, stringResource(R.string.boot_slot_next_unsupported))
                NextBootAvailability.UNAVAILABLE -> InlineHint(Icons.Rounded.Info, stringResource(R.string.boot_slot_next_unavailable))
            }

            FilledTonalButton(
                onClick = { openSheet(state.defaultSelection()) },
                enabled = !switching,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(18.dp))
                Spacer(Modifier.width(Space.s))
                Text(stringResource(R.string.boot_slot_switch))
            }

            val pendingNext = state.nextBootSlot.takeIf { state.rebootPending }
            AnimatedVisibility(
                visible = pendingNext != null && !switching,
                enter = fadeIn(motionScheme.fastEffectsSpec()) + expandVertically(motionScheme.defaultSpatialSpec()),
                exit = fadeOut(motionScheme.fastEffectsSpec()) + shrinkVertically(motionScheme.defaultSpatialSpec()),
            ) {
                pendingNext?.let { slot ->
                    Button(
                        onClick = { rebootConfirmSlot = slot },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.RestartAlt, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.s))
                        Text(stringResource(R.string.boot_slot_reboot_to, slot.letter))
                    }
                }
            }
        }
    }

    sheetInitialSlot?.let { initialSlot ->
        BootSlotSwitchSheet(
            state = state,
            initialSlot = initialSlot,
            rootGranted = rootState == RootState.GRANTED,
            slotImagesCache = slotImagesCache,
            inspectingSlot = inspectingSlot,
            onInspectSlot = { slot, force ->
                if (rootState == RootState.GRANTED && inspectingSlot != slot && (force || slot !in slotImagesCache)) {
                    inspectingSlot = slot
                    scope.launch {
                        try {
                            val inspected = SlotImageInspector.inspectSlot(graph.priv, slot)
                            slotImagesCache = slotImagesCache + (slot to inspected)
                        } finally {
                            if (inspectingSlot == slot) inspectingSlot = null
                        }
                    }
                }
            },
            error = sheetError,
            onClearError = { sheetError = null },
            onDismiss = {
                if (state.switchingTo == null) {
                    sheetInitialSlot = null
                    sheetError = null
                }
            },
            onConfirm = { chosenSlot, allowUnbootable, close ->
                sheetError = null
                scope.launch {
                    when (val outcome = graph.bootSlots.switchSlot(chosenSlot, confirmUnbootable = allowUnbootable)) {
                        is SwitchOutcome.Verified -> close {
                            scope.launch {
                                snackbar.showSnackbar(resources.getString(R.string.boot_slot_switched_verified, outcome.slot.letter))
                            }
                        }
                        is SwitchOutcome.Unverified -> close {
                            scope.launch {
                                snackbar.showSnackbar(resources.getString(R.string.boot_slot_switched_unverified, outcome.slot.letter))
                            }
                        }
                        is SwitchOutcome.AlreadySelected -> close {
                            scope.launch {
                                snackbar.showSnackbar(resources.getString(R.string.boot_slot_already_next, outcome.slot.letter))
                            }
                        }
                        is SwitchOutcome.VerificationMismatch -> {
                            val observed = outcome.observed?.let { resources.getString(R.string.boot_slot_name, it.letter) }
                                ?: resources.getString(R.string.boot_slot_unknown)
                            sheetError = resources.getString(R.string.boot_slot_verify_mismatch, outcome.requested.letter, observed)
                        }
                        is SwitchOutcome.Blocked -> {
                            sheetError = null
                        }
                        is SwitchOutcome.ConfirmationRequired -> {
                            sheetError = resources.getString(R.string.boot_slot_unbootable_warning, outcome.slot.letter)
                        }
                        is SwitchOutcome.Failed -> {
                            sheetError = resources.getString(R.string.boot_slot_switch_failed, outcome.message)
                        }
                        SwitchOutcome.Busy -> Unit
                    }
                }
            },
        )
    }

    rebootConfirmSlot?.let { slot ->
        AppDialog(
            onDismissRequest = { rebootConfirmSlot = null },
            title = { Text(stringResource(R.string.boot_slot_reboot_title, slot.letter)) },
            text = { Text(stringResource(R.string.boot_slot_reboot_body, slot.letter)) },
            dismissButton = {
                TextButton(onClick = { rebootConfirmSlot = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                Button(onClick = {
                    rebootConfirmSlot = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { graph.flasher.reboot() }
                        if (result.isFailure) {
                            snackbar.showSnackbar(resources.getString(R.string.boot_slot_reboot_failed))
                        }
                    }
                }) {
                    Text(stringResource(R.string.reboot))
                }
            },
        )
    }
}

@Composable
private fun BootSlotCard(
    slot: BootSlot,
    info: BootSlotInfo,
    isRunning: Boolean,
    runningKnown: Boolean,
    isNextBoot: Boolean,
    restrictionPresent: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val container by animateColorAsState(
        targetValue = if (isNextBoot) colors.secondaryContainer else colors.surfaceContainerHigh,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Slot container",
    )
    val content by animateColorAsState(
        targetValue = if (isNextBoot) colors.onSecondaryContainer else colors.onSurface,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Slot content",
    )
    val borderColor by animateColorAsState(
        targetValue = if (isNextBoot) colors.primary.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.45f),
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Slot border",
    )
    val radius by animateDpAsState(
        targetValue = if (isNextBoot) 15.dp else 10.dp,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "Slot shape",
    )
    val secondaryColor = if (isNextBoot) colors.onSecondaryContainer.copy(alpha = 0.85f) else colors.onSurfaceVariant
    val bootabilityLine = slotBootabilitySummary(info, hideUnknown = restrictionPresent && info.bootable == SlotFlag.UNKNOWN)
    val bootabilityIsWarning = info.bootable == SlotFlag.FALSE

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(radius),
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.semantics { selected = isNextBoot },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s + Space.xs),
            verticalArrangement = Arrangement.spacedBy(Space.xxs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.boot_slot_name, slot.letter),
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    modifier = Modifier.weight(1f),
                )
                AnimatedVisibility(
                    visible = isNextBoot,
                    enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastSpatialSpec(), initialScale = 0.7f),
                    exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastSpatialSpec(), targetScale = 0.7f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = stringResource(R.string.boot_slot_next_boot),
                        tint = colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.height(Space.xxs))
            Text(
                text = when {
                    isRunning -> stringResource(R.string.boot_slot_running_now)
                    runningKnown -> stringResource(R.string.boot_slot_not_running)
                    else -> stringResource(R.string.boot_slot_status_unknown)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (isRunning) content else secondaryColor,
                fontWeight = if (isRunning) FontWeight.Medium else FontWeight.Normal,
            )
            if (isNextBoot) {
                Text(
                    text = stringResource(R.string.boot_slot_next_boot),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
            if (bootabilityLine != null && (!isNextBoot || !isRunning || bootabilityIsWarning || info.markedSuccessful == SlotFlag.FALSE)) {
                Text(
                    text = bootabilityLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (bootabilityIsWarning) colors.error else secondaryColor,
                )
            }
        }
    }
}

@Composable
private fun BootSlotSwitchSheet(
    state: BootSlotsState,
    initialSlot: BootSlot,
    rootGranted: Boolean,
    slotImagesCache: Map<BootSlot, List<SlotImageDetails>>,
    inspectingSlot: BootSlot?,
    onInspectSlot: (BootSlot, Boolean) -> Unit,
    error: String?,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (BootSlot, Boolean, close: (after: () -> Unit) -> Unit) -> Unit,
) {
    val switching = state.switchingTo != null
    var selectedSlot by remember(initialSlot) { mutableStateOf(initialSlot) }
    var confirmUnbootable by remember(selectedSlot) { mutableStateOf(false) }

    LaunchedEffect(selectedSlot, rootGranted) {
        if (rootGranted) onInspectSlot(selectedSlot, false)
    }

    val colors = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val nextKnown = state.nextBootAvailability == NextBootAvailability.KNOWN
    val selectedInfo = state.info(selectedSlot)
    val isAlreadyNext = nextKnown && state.nextBootSlot == selectedSlot
    val isUnbootable = selectedInfo.bootable == SlotFlag.FALSE
    val canConfirm = !switching &&
        state.restriction == null &&
        !isAlreadyNext &&
        (!isUnbootable || confirmUnbootable)

    AppSheet(
        onDismiss = onDismiss,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !switching),
    ) { close ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = Space.gutter, end = Space.gutter, bottom = Space.l),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            Text(
                text = stringResource(R.string.boot_slot_switch),
                style = MaterialTheme.typography.headlineSmall,
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = colors.surfaceContainer,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(Space.m),
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                        Text(
                            stringResource(R.string.boot_slot_running_now),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            state.runningSlot?.let { stringResource(R.string.boot_slot_name, it.letter) }
                                ?: stringResource(R.string.boot_slot_unknown),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                        Text(
                            stringResource(R.string.boot_slot_next_boot),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            when {
                                nextKnown && state.nextBootSlot != null ->
                                    stringResource(R.string.boot_slot_name, state.nextBootSlot.letter)
                                state.nextBootAvailability == NextBootAvailability.UNSUPPORTED ->
                                    stringResource(R.string.boot_slot_unavailable)
                                else -> stringResource(R.string.boot_slot_unknown)
                            },
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = if (state.rebootPending) colors.primary else colors.onSurface,
                        )
                    }
                }
            }

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 275.dp || LocalDensity.current.fontScale > 1.4f
                val onPick: (BootSlot) -> Unit = { slot ->
                    if (!switching && slot != selectedSlot) {
                        selectedSlot = slot
                        onClearError()
                    }
                }
                if (stacked) {
                    Column(
                        Modifier.fillMaxWidth().selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        SheetSlotChoice(BootSlot.A, state, selectedSlot == BootSlot.A, !switching, Modifier.fillMaxWidth()) { onPick(BootSlot.A) }
                        SheetSlotChoice(BootSlot.B, state, selectedSlot == BootSlot.B, !switching, Modifier.fillMaxWidth()) { onPick(BootSlot.B) }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Max).selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        SheetSlotChoice(BootSlot.A, state, selectedSlot == BootSlot.A, !switching, Modifier.weight(1f).fillMaxHeight()) { onPick(BootSlot.A) }
                        SheetSlotChoice(BootSlot.B, state, selectedSlot == BootSlot.B, !switching, Modifier.weight(1f).fillMaxHeight()) { onPick(BootSlot.B) }
                    }
                }
            }

            SlotImagesDetailsSection(
                slot = selectedSlot,
                rootGranted = rootGranted,
                images = slotImagesCache[selectedSlot],
                loading = inspectingSlot == selectedSlot,
                onRefresh = { onInspectSlot(selectedSlot, true) },
            )

            state.restriction?.let { restriction ->
                SheetBanner(
                    icon = if (restriction is BootSlotRestriction.RootRequired || restriction is BootSlotRestriction.RootDenied) {
                        Icons.Rounded.Lock
                    } else {
                        Icons.Rounded.Warning
                    },
                    text = restrictionMessage(restriction),
                    container = colors.errorContainer,
                    content = colors.onErrorContainer,
                )
            } ?: run {
                if (isAlreadyNext) {
                    InlineHint(Icons.Rounded.Info, stringResource(R.string.boot_slot_already_next, selectedSlot.letter))
                } else {
                    when {
                        isUnbootable -> {
                            SheetBanner(
                                icon = Icons.Rounded.Warning,
                                text = stringResource(R.string.boot_slot_unbootable_warning, selectedSlot.letter),
                                container = colors.errorContainer,
                                content = colors.onErrorContainer,
                            )
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = colors.surfaceContainer,
                                border = BorderStroke(1.dp, colors.error.copy(alpha = 0.4f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .clickable(enabled = !switching, role = Role.Checkbox) {
                                        confirmUnbootable = !confirmUnbootable
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = Space.s, vertical = Space.xs),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = confirmUnbootable,
                                        onCheckedChange = null,
                                        enabled = !switching,
                                    )
                                    Spacer(Modifier.width(Space.xs))
                                    Text(
                                        text = stringResource(R.string.boot_slot_unbootable_confirm, selectedSlot.letter),
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f).padding(vertical = Space.xs),
                                    )
                                }
                            }
                        }
                        selectedInfo.markedSuccessful == SlotFlag.FALSE -> {
                            SheetBanner(
                                icon = Icons.Rounded.Warning,
                                text = stringResource(R.string.boot_slot_unverified_warning, selectedSlot.letter),
                                container = colors.tertiaryContainer,
                                content = colors.onTertiaryContainer,
                            )
                        }
                        selectedInfo.bootable != SlotFlag.TRUE -> {
                            SheetBanner(
                                icon = Icons.Rounded.Info,
                                text = stringResource(R.string.boot_slot_bootability_unknown_warning, selectedSlot.letter),
                                container = colors.tertiaryContainer,
                                content = colors.onTertiaryContainer,
                            )
                        }
                    }
                }
            }

            InlineHint(Icons.Rounded.Security, stringResource(R.string.boot_slot_safety_note))

            AnimatedVisibility(
                visible = switching,
                enter = fadeIn(motionScheme.fastEffectsSpec()),
                exit = fadeOut(motionScheme.fastEffectsSpec()),
            ) {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }

            error?.let { message ->
                SheetBanner(
                    icon = Icons.Rounded.Warning,
                    text = message,
                    container = colors.errorContainer,
                    content = colors.onErrorContainer,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { close {} },
                    enabled = !switching,
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = { onConfirm(selectedSlot, confirmUnbootable, close) },
                    enabled = canConfirm,
                ) {
                    Text(stringResource(R.string.boot_slot_switch_to, selectedSlot.letter))
                }
            }
        }
    }
}

@Composable
private fun SheetSlotChoice(
    slot: BootSlot,
    state: BootSlotsState,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val info = state.info(slot)
    val isRunning = state.runningSlot == slot
    val isCurrentNext = state.nextBootAvailability == NextBootAvailability.KNOWN && state.nextBootSlot == slot
    val container by animateColorAsState(
        targetValue = if (selected) colors.secondaryContainer else colors.surfaceContainer,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Sheet slot container",
    )
    val content by animateColorAsState(
        targetValue = if (selected) colors.onSecondaryContainer else colors.onSurface,
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Sheet slot content",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) colors.primary.copy(alpha = 0.55f) else colors.outlineVariant.copy(alpha = 0.5f),
        animationSpec = motionScheme.fastEffectsSpec(),
        label = "Sheet slot border",
    )
    val radius by animateDpAsState(
        targetValue = if (selected) 15.dp else 10.dp,
        animationSpec = motionScheme.fastSpatialSpec(),
        label = "Sheet slot shape",
    )
    val secondaryColor = if (selected) colors.onSecondaryContainer.copy(alpha = 0.85f) else colors.onSurfaceVariant

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(radius),
        color = container,
        contentColor = content,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.semantics { this.selected = selected },
    ) {
        Column(
            modifier = Modifier.padding(Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.xxs),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.boot_slot_name, slot.letter),
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    modifier = Modifier.weight(1f),
                )
                AnimatedVisibility(
                    visible = selected,
                    enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastSpatialSpec(), initialScale = 0.7f),
                    exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastSpatialSpec(), targetScale = 0.7f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            val roleText = when {
                isRunning -> stringResource(R.string.boot_slot_running_now)
                state.runningSlot != null -> stringResource(R.string.boot_slot_not_running)
                else -> stringResource(R.string.boot_slot_status_unknown)
            }
            Text(roleText, style = MaterialTheme.typography.bodySmall, color = if (isRunning) content else secondaryColor)
            if (isCurrentNext) {
                Text(
                    stringResource(R.string.boot_slot_next_boot),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.primary,
                    fontWeight = FontWeight.Medium,
                )
            }
            slotBootabilitySummary(info, hideUnknown = false)?.let { bootLine ->
                Text(
                    bootLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (info.bootable == SlotFlag.FALSE) colors.error else secondaryColor,
                )
            }
        }
    }
}

@Composable
private fun slotBootabilitySummary(info: BootSlotInfo, hideUnknown: Boolean): String? = when (info.bootable) {
    SlotFlag.TRUE -> when (info.markedSuccessful) {
        SlotFlag.FALSE -> "${stringResource(R.string.boot_slot_bootable)} · ${stringResource(R.string.boot_slot_not_verified)}"
        else -> stringResource(R.string.boot_slot_bootable)
    }
    SlotFlag.FALSE -> stringResource(R.string.boot_slot_unbootable)
    SlotFlag.UNSUPPORTED, SlotFlag.UNKNOWN -> when {
        info.markedSuccessful == SlotFlag.FALSE -> stringResource(R.string.boot_slot_not_verified)
        info.markedSuccessful == SlotFlag.TRUE -> stringResource(R.string.boot_slot_verified)
        hideUnknown -> null
        else -> stringResource(R.string.boot_slot_status_unknown)
    }
}

@Composable
private fun RestrictionNotice(
    restriction: BootSlotRestriction,
    onGrantRoot: () -> Unit,
    onRetry: () -> Unit,
    enabled: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val isRootIssue = restriction is BootSlotRestriction.RootRequired || restriction is BootSlotRestriction.RootDenied
    val isTransientHal = restriction is BootSlotRestriction.HalUnavailable
    val icon = if (isRootIssue) Icons.Rounded.Lock else Icons.Rounded.Warning
    val tint = if (isRootIssue) colors.onSurfaceVariant else colors.error

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xxs),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = tint)
        Text(
            text = restrictionMessage(restriction),
            style = MaterialTheme.typography.bodySmall,
            color = tint,
            modifier = Modifier.weight(1f),
        )
        if (isRootIssue) {
            TextButton(onClick = onGrantRoot, enabled = enabled) {
                Text(stringResource(R.string.boot_slot_grant_root))
            }
        } else if (isTransientHal) {
            TextButton(onClick = onRetry, enabled = enabled) {
                Text(stringResource(R.string.retry))
            }
        }
    }
}

@Composable
private fun restrictionMessage(restriction: BootSlotRestriction): String = when (restriction) {
    BootSlotRestriction.RootRequired -> stringResource(R.string.boot_slot_block_root_required)
    BootSlotRestriction.RootDenied -> stringResource(R.string.boot_slot_block_root_denied)
    BootSlotRestriction.BootctlMissing -> stringResource(R.string.boot_slot_block_bootctl_missing)
    is BootSlotRestriction.HalUnavailable -> restriction.detail?.takeIf { it.isNotBlank() }
        ?.let { stringResource(R.string.boot_slot_block_hal_unavailable, it) }
        ?: stringResource(R.string.boot_slot_block_hal_unavailable_generic)
    BootSlotRestriction.FlashInProgress -> stringResource(R.string.boot_slot_block_flash_busy)
    BootSlotRestriction.SnapshotMerging -> stringResource(R.string.boot_slot_block_merging)
    BootSlotRestriction.SnapshotPending -> stringResource(R.string.boot_slot_block_snapshotted)
    BootSlotRestriction.VirtualAbStatusUnverifiable -> stringResource(R.string.boot_slot_block_vab_unverifiable)
    BootSlotRestriction.OtaInProgress -> stringResource(R.string.boot_slot_block_ota_progress)
    BootSlotRestriction.OtaPendingReboot -> stringResource(R.string.boot_slot_block_ota_pending)
}

@Composable
private fun SheetBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = container,
        contentColor = content,
    ) {
        Row(
            modifier = Modifier.padding(Space.m),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(icon, null, Modifier.size(18.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun InlineHint(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xs, vertical = Space.xxs),
        horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun SlotImagesDetailsSection(
    slot: BootSlot,
    rootGranted: Boolean,
    images: List<SlotImageDetails>?,
    loading: Boolean,
    onRefresh: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val copy = rememberFlashCopy()
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.slot_images_heading, slot.letter),
                style = MaterialTheme.typography.titleSmallEmphasized,
                color = colors.primary,
                modifier = Modifier.weight(1f),
            )
            if (rootGranted) {
                IconAction(Icons.Rounded.Refresh, stringResource(R.string.slot_images_refresh), onRefresh, enabled = !loading)
            }
        }
        when {
            !rootGranted -> InlineHint(Icons.Rounded.Lock, stringResource(R.string.slot_images_needs_root))
            loading -> {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.slot_images_loading, slot.letter),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            images == null -> Unit
            images.isEmpty() -> InlineHint(Icons.Rounded.Info, stringResource(R.string.slot_images_unavailable, slot.letter))
            else -> images.forEach { image ->
                SlotImageCard(image, copy)
            }
        }
    }
}

@Composable
private fun SlotImageCard(image: SlotImageDetails, onCopy: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = image.fullName,
                    style = MaterialTheme.typography.titleSmallEmphasized,
                    modifier = Modifier.weight(1f),
                )
                image.headerVersion?.let { ver ->
                    Text(
                        text = stringResource(R.string.slot_image_header_short, ver),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            if (image.error != null) {
                Text(image.error, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            } else {
                image.kernel?.let { kernel ->
                    Text(
                        text = stringResource(R.string.slot_section_kernel),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.primary,
                    )
                    SlotDetailField(
                        label = stringResource(R.string.slot_kernel_build_date),
                        value = kernel.buildTimestamp ?: stringResource(R.string.slot_value_unavailable),
                        emphasized = kernel.buildTimestamp != null,
                    )
                    SlotDetailField(
                        label = stringResource(R.string.slot_kernel_version),
                        value = kernel.versionString ?: stringResource(R.string.slot_value_unavailable),
                        mono = kernel.versionString != null,
                        copyValue = kernel.versionString,
                        onCopy = onCopy,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            SlotDetailField(
                                label = stringResource(R.string.slot_kernel_compression),
                                value = kernel.compression.label,
                                mono = true,
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            SlotDetailField(
                                label = stringResource(R.string.size),
                                value = Format.bytes(kernel.size),
                            )
                        }
                    }
                    SlotDetailField(
                        label = stringResource(R.string.slot_kernel_sha256),
                        value = kernel.sha256,
                        mono = true,
                        copyValue = kernel.sha256,
                        onCopy = onCopy,
                    )
                }
                image.ramdisk?.let { ramdisk ->
                    Text(
                        text = stringResource(R.string.slot_section_ramdisk),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.primary,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            SlotDetailField(
                                label = stringResource(R.string.slot_ramdisk_format),
                                value = ramdisk.compression.label,
                                mono = true,
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            SlotDetailField(
                                label = stringResource(R.string.slot_ramdisk_size),
                                value = "${Format.bytes(ramdisk.size)} (${ramdisk.size} B)",
                            )
                        }
                    }
                    SlotDetailField(
                        label = stringResource(R.string.slot_ramdisk_sha256),
                        value = ramdisk.sha256,
                        mono = true,
                        copyValue = ramdisk.sha256,
                        onCopy = onCopy,
                    )
                }
                val cmdline = image.cmdline?.takeIf { it.isNotBlank() }
                SlotDetailField(
                    label = stringResource(R.string.slot_cmdline),
                    value = cmdline ?: stringResource(R.string.slot_cmdline_empty),
                    mono = cmdline != null,
                    copyValue = cmdline,
                    onCopy = onCopy,
                )
            }
        }
    }
}

@Composable
private fun SlotDetailField(
    label: String,
    value: String,
    mono: Boolean = false,
    emphasized: Boolean = false,
    copyValue: String? = null,
    onCopy: ((String) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (copyValue != null && onCopy != null) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(
                            onClickLabel = stringResource(R.string.copy),
                            role = Role.Button,
                            onClick = { onCopy(copyValue) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = stringResource(R.string.copy),
                        modifier = Modifier.size(15.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        }
        SelectionContainer {
            Text(
                text = value,
                style = when {
                    mono -> AppTheme.ext.monoSmall
                    emphasized -> MaterialTheme.typography.bodyMedium
                    else -> MaterialTheme.typography.bodySmall
                },
                fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal,
                color = colors.onSurface,
            )
        }
    }
}
