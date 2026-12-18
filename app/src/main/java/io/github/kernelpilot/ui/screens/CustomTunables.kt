package io.github.kernelpilot.ui.screens

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.CustomTunable
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.ui.CustomPathCheck
import io.github.kernelpilot.ui.CustomTunablesViewModel
import io.github.kernelpilot.ui.KernelFile
import io.github.kernelpilot.ui.bootId
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.BootToggle
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.fadeOnEntry
import io.github.kernelpilot.ui.components.revealInitialValue
import io.github.kernelpilot.ui.components.TunableEditorContent
import io.github.kernelpilot.ui.customKernelRoots
import io.github.kernelpilot.ui.listKernelFiles
import io.github.kernelpilot.ui.nav.HideFloatingNavigation
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.SearchLazyColumn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class TunablePage { EDIT, RENAME, REMOVE }

@Composable
internal fun CustomTab(padding: PaddingValues, selected: Boolean) {
    val vm = viewModel<CustomTunablesViewModel>(key = "custom")
    val registry by graph.custom.state.collectAsStateWithLifecycle()
    val nodes by vm.nodes.collectAsStateWithLifecycle()
    val boot by graph.boot.state.collectAsStateWithLifecycle()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    var adding by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val registered = registry.items

    LaunchedEffect(vm, root, selected, lifecycle) {
        if (selected && root != RootState.UNKNOWN && root != RootState.CHECKING) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { vm.refresh() }
        }
    }
    val undoLabel = stringResource(R.string.custom_undo)
    LaunchedEffect(vm, snackbar, undoLabel) {
        vm.notices.collect { notice ->
            val removed = notice.removed
            val result = snackbar.showSnackbar(
                notice.message,
                actionLabel = undoLabel.takeIf { removed != null },
                withDismissAction = removed != null,
                duration = if (removed == null) SnackbarDuration.Short else SnackbarDuration.Long,
            )
            if (removed != null && result == SnackbarResult.ActionPerformed) vm.undo(removed)
        }
    }

    val motion = MaterialTheme.motionScheme
    SearchLazyColumn(
        Modifier.fillMaxSize().fadeOnEntry(),
        contentPadding = PaddingValues(
            top = padding.calculateTopPadding() + Space.s,
            bottom = padding.calculateBottomPadding() + Space.l,
        ),
    ) {
        item("tunables_header", contentType = "heading") {
            TunablesHeader(registered.size, onAdd = { adding = true })
        }
        itemsIndexed(registered, key = { _, item -> item.path }, contentType = { _, _ -> "tunable" }) { index, item ->
            val checked = item.path in nodes
            val node = (if (checked || item.imported) nodes[item.path] else vm.previews[item.path])?.tunable
            CustomTunableCard(
                index = index,
                count = registered.size,
                item = item,
                value = node?.value,
                boot = bootId(item.path) in boot.values,
                modifier = Modifier.animateItem(
                    fadeInSpec = motion.defaultEffectsSpec(),
                    placementSpec = motion.defaultSpatialSpec(),
                    fadeOutSpec = motion.fastEffectsSpec(),
                ),
                onEdit = {
                    editing = item.path
                    if (item.imported) scope.launch { vm.review(item.path) }
                },
                canBoot = node?.canApplyOnBoot == true,
                checked = checked,
                onBoot = { vm.setBoot(item.path, it) },
            )
        }
        item("tunables_empty", contentType = "empty") {
            AnimatedVisibility(
                visible = registered.isEmpty(),
                enter = fadeIn(motion.defaultEffectsSpec()) +
                    expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top),
                exit = fadeOut(motion.fastEffectsSpec()) +
                    shrinkVertically(motion.fastSpatialSpec(), shrinkTowards = Alignment.Top),
            ) {
                CustomTunablesEmpty(onAdd = { adding = true })
            }
        }
    }

    if (adding) AddTunableSheet(vm, root, registered, onDismiss = { adding = false })
    registered.firstOrNull { it.path == editing && it.path in nodes }?.let { item ->
        val live = nodes[item.path]?.tunable
        val spec = graph.customSpec(item.path, item.label).copy(
            deferred = false,
            allowBoot = live?.spec?.allowBoot == true,
            note = if (live?.availability == Availability.WRITABLE) accessLabel(live.availability) else null,
        )
        val node = live?.copy(spec = spec)
            ?: Tunable(spec, null, null, emptyList(), Availability.UNREADABLE)
        var page by rememberSaveable(item.path) { mutableStateOf(TunablePage.EDIT) }
        val inEditor = page == TunablePage.EDIT
        val editorState = rememberSaveableStateHolder()
        AppSheet(
            onDismiss = { editing = null },
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = inEditor),
        ) { close ->
            BackHandler(enabled = !inEditor) { page = TunablePage.EDIT }
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using
                        SizeTransform { _, _ -> motion.defaultSpatialSpec() }
                },
                label = "Custom tunable page",
            ) { target ->
                if (target != TunablePage.EDIT) {
                    TunableAction(
                        item, removing = target == TunablePage.REMOVE,
                        onCancel = { page = TunablePage.EDIT },
                        onRename = { label ->
                            vm.rename(item.path, label)
                            page = TunablePage.EDIT
                        },
                        onRemove = { close { vm.remove(item.path) } },
                    )
                } else editorState.SaveableStateProvider(item.path) {
                    TunableEditorContent(
                        t = node,
                        boot = spec.id in boot.values,
                        onBoot = { vm.setBoot(item.path, it) },
                        onApply = { vm.apply(item, it) },
                        initialText = item.savedValue.takeIf { item.imported },
                        close = close,
                    ) {
                        Column(Modifier.fillMaxWidth().padding(top = Space.m)) {
                            val surface = MaterialTheme.colorScheme.surfaceContainerHigh
                            Segment(
                                0, 3, stringResource(R.string.custom_rename),
                                leading = { Icon(Icons.Rounded.TextFields, null) },
                                onClick = { page = TunablePage.RENAME },
                                horizontalPadding = Space.xl, containerColor = surface,
                            )
                            Segment(
                                1, 3, stringResource(R.string.custom_copy_path),
                                leading = { Icon(Icons.Rounded.ContentCopy, null) },
                                onClick = {
                                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(item.label, item.path))) }
                                },
                                horizontalPadding = Space.xl, containerColor = surface,
                            )
                            val error = MaterialTheme.colorScheme.error
                            Segment(
                                2, 3, stringResource(R.string.custom_remove),
                                leading = { Icon(Icons.Rounded.DeleteOutline, null, tint = error) },
                                onClick = { page = TunablePage.REMOVE },
                                horizontalPadding = Space.xl, containerColor = surface, headlineColor = error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TunablesHeader(count: Int, onAdd: () -> Unit) {
    val motion = MaterialTheme.motionScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = Space.s)) {
            Text(
                stringResource(R.string.tunables),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                pluralStringResource(R.plurals.custom_registered_nodes, count, count),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AnimatedVisibility(
            visible = count > 0,
            enter = fadeIn(motion.fastEffectsSpec()) + expandHorizontally(motion.fastSpatialSpec(), expandFrom = Alignment.End),
            exit = fadeOut(motion.fastEffectsSpec()) + shrinkHorizontally(motion.fastSpatialSpec(), shrinkTowards = Alignment.End),
        ) {
            AddTunableButton(R.string.add, onAdd)
        }
    }
}

@Composable
private fun AddTunableButton(label: Int, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, shapes = ButtonDefaults.shapes()) {
        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
        Text(stringResource(label), Modifier.padding(start = Space.xs))
    }
}

@Composable
private fun CustomTunableCard(
    index: Int,
    count: Int,
    item: CustomTunable,
    value: String?,
    boot: Boolean,
    modifier: Modifier,
    onEdit: () -> Unit,
    canBoot: Boolean,
    checked: Boolean,
    onBoot: (Boolean) -> Unit,
) {
    val waiting = !checked && value == null && !item.imported
    Segment(
        index, count, item.label,
        modifier = modifier,
        onClick = onEdit,
        verticalAlignment = Alignment.CenterVertically,
        headlineContent = {
            Row(
                Modifier.fillMaxWidth().padding(end = Space.s),
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(item.label, Modifier.weight(3f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    value?.ifEmpty { "—" } ?: "—", Modifier.weight(2f).revealInitialValue(waiting),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        },
        supporting = if (item.imported && !checked) stringResource(R.string.restore_review_required) else null,
        trailing = {
            if (boot || canBoot) BootToggle(checked = boot, enabled = boot || checked, onChange = onBoot)
        },
    )
}

@Composable
private fun CustomTunablesEmpty(onAdd: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            Modifier.padding(horizontal = Space.l, vertical = Space.m),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                Icon(Icons.Rounded.Tune, null, Modifier.padding(Space.s).size(24.dp))
            }
            Text(stringResource(R.string.no_custom_tunables), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.custom_empty_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            AddTunableButton(R.string.add_tunable, onAdd)
        }
    }
}

@Composable
private fun AddTunableSheet(
    vm: CustomTunablesViewModel,
    root: RootState,
    registered: List<CustomTunable>,
    onDismiss: () -> Unit,
) {
    HideFloatingNavigation()
    // This state belongs to the sheet. Dismissal discards it, while browsing keeps it alive.
    val input = rememberTextFieldState()
    var browse by rememberSaveable { mutableStateOf(false) }
    var directory by rememberSaveable { mutableStateOf("/sys") }
    val path = input.text.toString().trim()
    val scope = rememberCoroutineScope()
    val motion = MaterialTheme.motionScheme
    var check by remember(path, root, registered) { mutableStateOf<CustomPathCheck?>(null) }
    var submitError by remember(path) { mutableStateOf<Int?>(null) }
    var submitting by remember { mutableStateOf(false) }
    LaunchedEffect(path, root, registered) {
        if (path.isEmpty()) return@LaunchedEffect
        delay(300)
        check = vm.check(path)
    }
    AppSheet(onDismiss, properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !browse)) { close ->
        BackHandler(enabled = browse) { browse = false }
        AnimatedContent(
            targetState = browse,
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            transitionSpec = {
                fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) using
                    SizeTransform { _, _ -> motion.defaultSpatialSpec() }
            },
            label = "Add tunable page",
        ) { browsing ->
            if (browsing) {
                KernelFilePicker(
                    directory = directory,
                    onBrowse = { directory = it },
                    onBack = { browse = false },
                    onPicked = { input.setTextAndPlaceCursorAtEnd(it); browse = false },
                )
            } else {
                val focus = LocalFocusManager.current
                val ready = (check as? CustomPathCheck.Ready)?.node
                val error = submitError ?: (check as? CustomPathCheck.Invalid)?.message
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(
                        start = Space.gutter, end = Space.gutter, bottom = Space.l,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Space.s),
                ) {
                    Text(stringResource(R.string.add_tunable), style = MaterialTheme.typography.headlineSmall)
                    TextField(
                        state = input,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.custom_kernel_path)) },
                        textStyle = AppTheme.ext.mono,
                        shape = MaterialTheme.shapes.medium,
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
                        enabled = !submitting,
                        isError = error != null,
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                            errorIndicatorColor = Color.Transparent,
                        ),
                        supportingText = error?.let { { Text(stringResource(it)) } },
                    )
                    Segment(
                        0, 1, stringResource(R.string.browse_kernel_files),
                        horizontalPadding = 0.dp,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        enabled = !submitting,
                        leading = { Icon(Icons.Rounded.Folder, null) },
                        trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) },
                        onClick = {
                            focus.clearFocus()
                            directory = customKernelRoots.firstOrNull { path.startsWith("$it/") } ?: "/sys"
                            browse = true
                        },
                    )
                    AnimatedVisibility(
                        visible = ready != null,
                        enter = fadeIn(motion.fastEffectsSpec()) + expandVertically(motion.fastSpatialSpec()),
                        exit = fadeOut(motion.fastEffectsSpec()) + shrinkVertically(motion.fastSpatialSpec()),
                    ) {
                        // Keep the last preview through the exit animation.
                        var preview by remember { mutableStateOf(ready) }
                        LaunchedEffect(ready) { if (ready != null) preview = ready }
                        preview?.tunable?.let { TunablePreview(it) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        FilledTonalButton(onClick = { close {} }, shapes = ButtonDefaults.shapes(), enabled = !submitting) {
                            Text(stringResource(R.string.cancel))
                        }
                        Button(
                            modifier = Modifier.weight(1f),
                            enabled = ready != null && !submitting,
                            shapes = ButtonDefaults.shapes(),
                            onClick = {
                                val node = ready ?: return@Button
                                submitting = true
                                focus.clearFocus()
                                scope.launch {
                                    submitError = vm.register(path, node)
                                    if (submitError == null) close {} else submitting = false
                                }
                            },
                        ) { Text(stringResource(R.string.add_tunable)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TunablePreview(tunable: Tunable) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.custom_current_value), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    tunable.value?.ifEmpty { "—" } ?: "—", style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(accessLabel(tunable.availability), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun accessLabel(availability: Availability): String = stringResource(
    when (availability) {
        Availability.WRITABLE -> R.string.custom_writable
        Availability.READ_ONLY -> R.string.read_only
        else -> R.string.unavailable
    },
)

@Composable
private fun KernelFilePicker(
    directory: String,
    onBrowse: (String) -> Unit,
    onBack: () -> Unit,
    onPicked: (String) -> Unit,
) {
    val root = customKernelRoots.firstOrNull { directory == it || directory.startsWith("$it/") }
    val listing by produceState<Pair<String, List<KernelFile>>?>(null, directory) {
        if (root != null) value = directory to listKernelFiles(directory)
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(bottom = Space.s)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, shapes = IconButtonDefaults.shapes()) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back))
            }
            Text(stringResource(R.string.browse_kernel_files), style = MaterialTheme.typography.titleMedium)
        }
        if (root != null) {
            Text(
                directory, Modifier.padding(start = Space.gutter, end = Space.gutter, bottom = Space.s),
                style = AppTheme.ext.monoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Segment(
                0, 1, "..",
                leading = { Icon(Icons.Rounded.Folder, null) },
                onClick = { onBrowse(if (directory == root) "" else directory.substringBeforeLast('/')) },
            )
        }
        val files = if (root == null) customKernelRoots.map { KernelFile(it, true) }
            else listing?.takeIf { it.first == directory }?.second.orEmpty()
        LazyColumn(contentPadding = PaddingValues(top = Space.xs, bottom = Space.s)) {
            itemsIndexed(files, key = { _, file -> "$directory/${file.name}" }, contentType = { _, file -> file.directory }) { index, file ->
                Segment(
                    index, files.size, file.name,
                    leading = { Icon(if (file.directory) Icons.Rounded.Folder else Icons.Rounded.Description, null) },
                    onClick = {
                        val selected = if (root == null) file.name else "$directory/${file.name}"
                        if (file.directory) onBrowse(selected) else onPicked(selected)
                    },
                )
            }
        }
    }
}

@Composable
private fun TunableAction(
    item: CustomTunable,
    removing: Boolean,
    onCancel: () -> Unit,
    onRename: (String) -> Unit,
    onRemove: () -> Unit,
) {
    val input = rememberSaveable(item.path, saver = TextFieldState.Saver) { TextFieldState(item.label) }
    val name = input.text.toString().trim()
    val focus = remember { FocusRequester() }
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().imePadding().verticalScroll(rememberScrollState())
            .padding(start = Space.xl, end = Space.xl, bottom = Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Text(
            stringResource(if (removing) R.string.custom_remove else R.string.custom_rename),
            style = MaterialTheme.typography.headlineSmall,
        )
        if (removing) {
            Text(stringResource(R.string.custom_remove_prompt, item.label), style = MaterialTheme.typography.bodyLarge)
            Text(item.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            OutlinedTextField(
                input, lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(R.string.custom_display_name)) },
            )
            LaunchedEffect(focus) { focus.requestFocus() }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            FilledTonalButton(onClick = onCancel, modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
            Button(
                onClick = { if (removing) onRemove() else onRename(name) },
                enabled = removing || (name.isNotEmpty() && name.none(Char::isISOControl)),
                modifier = Modifier.weight(1f), shapes = ButtonDefaults.shapes(),
                colors = if (removing) ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ) else ButtonDefaults.buttonColors(),
            ) { Text(stringResource(if (removing) R.string.flash_remove else R.string.save)) }
        }
    }
}
