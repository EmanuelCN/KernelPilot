package io.github.kernelpilot.ui.screens

import android.os.Build
import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Grid
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.PowerOff
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.DisplayRates
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.data.matchesDisplayRate
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.kernel.migrateSaved
import io.github.kernelpilot.profiles.ProfileControls
import io.github.kernelpilot.profiles.SpecialSettings
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.keepFirstCharacters
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.ResolvedText
import io.github.kernelpilot.ui.components.SectionHeader
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.SearchLazyColumn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.NumberFormat

internal data class ProfileHardware(val groups: Map<ProfileControls, List<Tunable>>, val cpus: List<Int>) {
    val ids = groups.values.flatten().mapTo(HashSet()) { it.spec.id }
}

internal class ProfileEditorModel(val original: String?) : ViewModel() {
    private val saved = graph.profiles.value.profiles.firstOrNull { it.name == original }
    val reviewRequired = saved?.reviewRequired == true
    val imported = saved?.imported == true
    val name = TextFieldState(saved?.name.orEmpty())
    val kernel = MutableStateFlow(saved?.kernel.orEmpty())
    val special = MutableStateFlow(saved?.special ?: SpecialParams())
    val current = MutableStateFlow<SpecialParams?>(null)
    val display = MutableStateFlow<DisplayRates?>(null)
    val loadingDevice = MutableStateFlow(true)
    val hardware = MutableStateFlow(cached())

    private fun cached(): ProfileHardware? {
        val rooted = graph.priv.isRoot
        val groups = buildMap {
            for (group in ProfileControls.entries) group.cached(graph, rooted)?.let { put(group, it) }
        }
        return if (groups.isEmpty()) null else ProfileHardware(groups, graph.cachedTopology()?.possible.orEmpty())
    }

    init {
        viewModelScope.launch {
            graph.priv.ensure()
            graph.priv.state.map { it == RootState.GRANTED }.distinctUntilChanged().collectLatest { rooted ->
                if (!rooted) current.value = null
                hardware.value = cached()
                coroutineScope {
                    // Show each group when ready. A slow vendor probe need not hold up CPU controls.
                    for (group in ProfileControls.entries) launch {
                        val controls = group.load(graph, rooted)
                        if (graph.priv.isRoot == rooted) hardware.update { previous ->
                            ProfileHardware(previous?.groups.orEmpty() + (group to controls),
                                graph.cachedTopology()?.possible.orEmpty())
                        }
                    }
                    launch { display.value = graph.displayRates.profileDisplay() }
                    launch {
                        loadingDevice.value = rooted && current.value == null
                        if (rooted) current.value = SpecialSettings.read(graph.priv)
                        loadingDevice.value = false
                    }
                }
            }
        }
    }

    fun select(id: String, value: String?) {
        kernel.update { if (value == null) it - id else it + (id to value) }
    }

    suspend fun save(): Boolean {
        val profile = AppProfile(name.text.toString().trim(), kernel.value, special.value, imported = saved?.imported == true)
        var accepted = false
        graph.profiles.update { before ->
            before.saveProfile(profile, original).also { accepted = it !== before }
        }
        if (!accepted) return false
        if (original == null) {
            name.clearText()
            kernel.value = emptyMap()
            special.value = SpecialParams()
        }
        return true
    }
}

@Composable
internal fun ProfileConfigurator(
    model: ProfileEditorModel, listState: LazyListState = rememberLazyListState(), onSaved: () -> Unit,
) {
    val kernel by model.kernel.collectAsStateWithLifecycle()
    val special by model.special.collectAsStateWithLifecycle()
    val current by model.current.collectAsStateWithLifecycle()
    val display by model.display.collectAsStateWithLifecycle()
    val loadingDevice by model.loadingDevice.collectAsStateWithLifecycle()
    val hardware by model.hardware.collectAsStateWithLifecycle()
    val cfg by graph.profiles.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val snackbar = LocalSnackbar.current
    var saving by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<ProfilePicker?>(null) }
    var expanded by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    val profiles = cfg.profiles
    val conflict by remember(model, profiles) {
        derivedStateOf {
            val name = model.name.text.toString().trim()
            profiles.any { it.name == name && it.name != model.original }
        }
    }
    val hasName by remember(model) { computedStateOf { model.name.text.isNotBlank() } }
    val overrides = kernel.size + SpecialSettings.fields(special).size
    val settings = deviceSettings(special, current, display)
    val hw = hardware
    val unavailable = remember(hw, kernel, model.imported) {
        if (hw == null || hw.groups.size != ProfileControls.entries.size) emptyList()
        else if (!model.imported) (kernel.keys - hw.ids).sorted()
        else {
            val available = hw.groups.values.flatten().associateBy { it.spec.id }
            kernel.filter { (id, value) ->
                available[id]?.let { graph.tunables.validatePortable(it, value) != Validation.Ok } ?: true
            }.keys.sorted()
        }
    }
    val main = hw?.groups?.get(ProfileControls.CPU).orEmpty()
    val gpu = hw?.groups?.get(ProfileControls.GPU).orEmpty()
    val kernelReady = hw != null && ProfileControls.CPU in hw.groups && ProfileControls.GPU in hw.groups
    val clusters = remember(main) {
        main.filterNot { it.isCore }.groupBy { it.spec.id.substringBeforeLast('.') }
    }
    val cores = remember(main) { main.filter { it.isCore }.associateBy { it.spec.id.substringAfter("cpu.").substringBefore('.').toInt() } }
    val bottom = LocalToolbarClearance.current
    val colors = MaterialTheme.colorScheme
    fun pick(t: Tunable) {
        picker = ProfilePicker.Kernel(t)
    }
    Box(Modifier.fillMaxSize().imePadding()) {
        SearchLazyColumn(Modifier.fillMaxSize(), state = listState,
            contentPadding = PaddingValues(top = Space.s, bottom = bottom + 88.dp)) {
            item("heading") {
                SubmenuHeading(
                    if (model.original == null) stringResource(R.string.profile_new_title) else stringResource(R.string.profile_edit_title),
                    overrideLabel(overrides),
                )
            }
            item("name") {
                TextField(model.name, Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    inputTransformation = remember { keepFirstCharacters(PROFILE_NAME_LIMIT) },
                    label = { Text(stringResource(R.string.profile_name)) }, isError = conflict,
                    supportingText = if (conflict) ({ Text(stringResource(R.string.profile_name_taken)) }) else null,
                    shape = MaterialTheme.shapes.large,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = colors.surfaceContainerHigh, unfocusedContainerColor = colors.surfaceContainer,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    ))
            }
            if (model.reviewRequired) item("review") { ProfileMessage(stringResource(R.string.restore_profile_review)) }
            item("device") { ProfileSection(R.string.profile_device_settings, SpecialSettings.fields(special).size) }
            itemsIndexed(settings, key = { _, setting -> setting.label }, contentType = { _, _ -> "setting" }) { index, setting ->
                ProfileValueRow(index, settings.size, stringResource(setting.label), setting.currentLabel,
                    setting.selectedLabel, waiting = loadingDevice && setting.currentLabel == null, icon = setting.icon) {
                    picker = ProfilePicker.Device(setting)
                }
            }
            item("kernel", contentType = "heading") {
                ProfileSection(R.string.profile_kernel,
                    main.count { !it.isCore && it.spec.id in kernel } + gpu.count { it.spec.id in kernel })
            }
            if (kernelReady && clusters.isEmpty() && gpu.isEmpty()) item("no-kernel", contentType = "message") {
                ProfileMessage(stringResource(R.string.profile_no_controls))
            }
            clusters.forEach { (key, controls) ->
                item(key, contentType = "cluster") {
                    HardwarePanel(controls.first().spec.group, controls, kernel, key in expanded, {
                        expanded = ArrayList(if (key in expanded) expanded - key else expanded + key)
                    }, ::pick)
                }
            }
            if (gpu.isNotEmpty()) item("gpu", contentType = "cluster") {
                HardwarePanel(stringResource(R.string.gpu), gpu, kernel, "gpu" in expanded, {
                    expanded = ArrayList(if ("gpu" in expanded) expanded - "gpu" else expanded + "gpu")
                }, ::pick)
            }
            if (!kernelReady) item("loading", contentType = "message") {
                ProfileMessage(stringResource(R.string.profile_loading_controls))
            }
            if (cores.isNotEmpty() && hw != null) {
                item("cores-heading") { ProfileSection(R.string.cpu_cores, cores.values.count { it.spec.id in kernel }) }
                item("cores") {
                    CoreGrid(hw.cpus.ifEmpty { cores.keys.toList() }, cores, kernel) { id, target -> model.select(id, target) }
                }
            }
            for ((group, label) in profileSections) {
                val controls = hw?.groups?.get(group).orEmpty()
                if (controls.isEmpty()) continue
                item(group.name) { ProfileSection(label, controls.count { it.spec.id in kernel }) }
                itemsIndexed(controls, key = { _, t -> t.spec.id }, contentType = { _, _ -> "setting" }) { index, t ->
                    val title = if (group == ProfileControls.IO) t.spec.group else t.spec.label
                    val selected = kernel[t.spec.id]?.let { t.displayChoice(t.spec.migrateSaved(it)) }
                    ProfileValueRow(index, controls.size, title, t.display, selected) { pick(t) }
                }
            }
            if (unavailable.isNotEmpty()) {
                item("unavailable") { ProfileSection(R.string.profile_unavailable_overrides, unavailable.size) }
                itemsIndexed(unavailable, key = { _, id -> "unavailable:$id" }) { index, id ->
                    Segment(index, unavailable.size, id, supporting = kernel[id], trailing = {
                        TextButton(onClick = { model.select(id, null) }) { Text(stringResource(R.string.unchanged)) }
                    })
                }
            }
        }
        val save = stringResource(R.string.profile_save)
        if (hasName && !conflict) {
            ExtendedFloatingActionButton(onClick = {
                if (!saving) {
                    saving = true
                    scope.launch {
                        try {
                            if (model.save()) onSaved()
                            else snackbar.showSnackbar(resources.getString(R.string.save_failed))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            snackbar.showSnackbar(resources.getString(R.string.save_failed))
                        } finally {
                            saving = false
                        }
                    }
                }
            }, icon = { Icon(Icons.Rounded.Save, null) }, text = { Text(save) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = bottom + Space.s, end = Space.gutter))
        }
    }
    when (val selection = picker) {
        is ProfilePicker.Kernel -> KernelProfilePicker(selection.tunable, kernel[selection.tunable.spec.id], onPick = {
            model.select(selection.tunable.spec.id, it)
        }, onDismiss = { picker = null })
        is ProfilePicker.Device -> {
            val setting = selection.setting
            if (setting.label == R.string.display_rate_title) {
                ProfileRefreshRatePicker(setting, special.forceRefreshRate, onPick = { rate, force ->
                    model.special.update { setting.update(it, rate).copy(forceRefreshRate = force) }
                }, onDismiss = { picker = null })
            } else {
                val inherit = inheritLabel(setting.currentLabel)
                ChoiceSheet(stringResource(setting.label), listOf(null) + setting.options, setting.selected,
                    { it?.label ?: inherit }, { option -> model.special.update { setting.update(it, option?.value) } },
                    { picker = null })
            }
        }
        null -> Unit
    }
}

private val profileSections = listOf(
    ProfileControls.BUS to R.string.profile_bus,
    ProfileControls.THERMAL to R.string.profile_thermal,
    ProfileControls.IO to R.string.tab_io,
)

private val Tunable.isCore get() = spec.id.startsWith("cpu.") && spec.id.endsWith(".online")

@Composable
private fun ProfileSection(label: Int, overrides: Int) {
    Row(Modifier.fillMaxWidth().padding(end = Space.gutter, top = Space.m), verticalAlignment = Alignment.CenterVertically) {
        SectionHeader(stringResource(label), Modifier.weight(1f), topPadding = Space.xs)
        if (overrides > 0) Text(overrideLabel(overrides), Modifier.padding(bottom = Space.s),
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ProfileValueRow(
    index: Int, count: Int, label: String, inherited: String?, selected: String?,
    waiting: Boolean = false, icon: ImageVector? = null, insidePanel: Boolean = false, onPick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val overridden = selected != null
    val scheme = MaterialTheme.motionScheme
    val container by animateColorAsState(
        if (overridden) colors.secondaryContainer else colors.surfaceContainer,
        scheme.fastEffectsSpec(), label = "Profile setting color",
    )
    val valueColor = if (overridden) colors.onSecondaryContainer else colors.onSurfaceVariant
    val state = stringResource(if (overridden) R.string.profile_overridden else R.string.profile_inherited)
    Segment(index, count, label, onClick = onPick,
        horizontalPadding = if (insidePanel) 0.dp else Space.gutter,
        containerColor = container, headlineColor = if (overridden) colors.onSecondaryContainer else colors.onSurface,
        leading = icon?.let { { Icon(it, null, Modifier.size(19.dp), tint = valueColor) } },
        trailing = {
            Row(Modifier.widthIn(max = 144.dp), horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalAlignment = Alignment.CenterVertically) {
                ResolvedText(selected ?: inherited ?: stringResource(R.string.unavailable), waiting && !overridden,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodySmall, color = valueColor, placeholder = "—")
                Icon(if (overridden) Icons.Rounded.CheckCircle else Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                    Modifier.size(16.dp), tint = valueColor)
            }
        },
        modifier = Modifier.semantics { stateDescription = state },
    )
}

@Composable
internal fun ProfileExpandable(
    title: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier,
    context: String? = null, icon: ImageVector? = null,
    summary: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val reduced = LocalReducedMotion.current
    val angle = animateFloatAsState(if (expanded) 180f else 0f, if (reduced) snap() else motion.fastSpatialSpec(),
        label = "Profile expansion arrow")
    val state = stringResource(if (expanded) R.string.profile_expanded else R.string.profile_collapsed)
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth().padding(horizontal = Space.gutter)) {
        Column {
            Column(
                Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).semantics { stateDescription = state }
                    .padding(horizontal = Space.m, vertical = Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Row(Modifier.heightIn(min = if (summary == null) 32.dp else 24.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    if (context != null) Text(context, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Icon(Icons.Rounded.ExpandMore, null, Modifier.size(19.dp).graphicsLayer { rotationZ = angle.value }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!expanded) summary?.invoke()
            }
            CapturedAnimatedVisibility(expanded,
                enter = expandVertically(animationSpec = motion.defaultSpatialSpec()),
                exit = shrinkVertically(animationSpec = motion.defaultSpatialSpec())) {
                Column(content = content)
            }
        }
    }
}

@Composable
private fun HardwarePanel(
    title: String, controls: List<Tunable>, kernel: Map<String, String>, expanded: Boolean,
    onToggle: () -> Unit, onPick: (Tunable) -> Unit,
) {
    val min = controls.firstOrNull { it.spec.id.endsWith(".min") }
        ?: controls.firstOrNull { it.spec.id == "mtk.ged.floor" }
    val max = controls.firstOrNull { it.spec.id.endsWith(".max") }
        ?: controls.firstOrNull { it.spec.id == "mtk.ged.cap" }
    val governor = controls.firstOrNull { it.spec.id.endsWith(".gov") }
    val detail = controls.filter { it != min && it != max }
    val count = controls.count { it.spec.id in kernel }
    fun selected(t: Tunable) = kernel[t.spec.id]?.let { t.displayChoice(t.spec.migrateSaved(it)) }
    fun shown(t: Tunable) = selected(t) ?: t.display
    val frequencies = listOfNotNull(min?.let(::shown), max?.let(::shown)).joinToString(" – ")
    ProfileExpandable(title, expanded, onToggle, modifier = Modifier.padding(bottom = Space.s),
        context = if (count > 0) overrideLabel(count) else null,
        summary = if (frequencies.isEmpty() && governor == null) null else ({
            val colors = MaterialTheme.colorScheme
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
                Text(frequencies, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = if (min?.spec?.id in kernel || max?.spec?.id in kernel) colors.primary else colors.onSurfaceVariant)
                governor?.let {
                    Text(shown(it), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        color = if (it.spec.id in kernel) colors.primary else colors.onSurfaceVariant, textAlign = TextAlign.End)
                }
            }
        })) {
        Column(Modifier.padding(start = Space.s, end = Space.s, bottom = Space.s)) {
            if (min != null || max != null) Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                min?.let { FrequencyTile(Modifier.weight(1f), stringResource(R.string.profile_min_frequency), it, selected(it)) { onPick(it) } }
                max?.let { FrequencyTile(Modifier.weight(1f), stringResource(R.string.profile_max_frequency), it, selected(it)) { onPick(it) } }
            }
            detail.forEachIndexed { index, t ->
                ProfileValueRow(index, detail.size, if (t == governor) stringResource(R.string.governor) else t.spec.label,
                    t.display, selected(t), insidePanel = true) { onPick(t) }
            }
        }
    }
}

@Composable
private fun FrequencyTile(modifier: Modifier, title: String, t: Tunable, value: String?, onPick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val animation = MaterialTheme.motionScheme
    val container by animateColorAsState(
        if (value == null) colors.surfaceContainerHigh else colors.secondaryContainer,
        animation.fastEffectsSpec(), label = "Frequency selection",
    )
    val foreground = if (value == null) colors.onSurface else colors.onSecondaryContainer
    Surface(onClick = onPick, modifier = modifier, shape = MaterialTheme.shapes.medium, color = container, contentColor = foreground) {
        Column(Modifier.padding(Space.s), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(title, style = MaterialTheme.typography.labelSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(value ?: t.display, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (value != null) Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp))
            }
            Text(if (value == null) stringResource(R.string.unchanged) else stringResource(R.string.profile_system_value, t.display),
                style = MaterialTheme.typography.bodySmall, color = if (value == null) colors.onSurfaceVariant else foreground)
        }
    }
}

private enum class CoreState(val value: String?, val label: Int, val icon: ImageVector) {
    DEFAULT(null, R.string.profile_core_default, Icons.Rounded.Remove),
    OFFLINE("0", R.string.offline, Icons.Rounded.PowerOff),
    ONLINE("1", R.string.online, Icons.Rounded.PowerSettingsNew);

    val next get() = entries[(ordinal + 1) % entries.size]
}

@Composable
private fun CoreGrid(cpus: List<Int>, controls: Map<Int, Tunable>, overrides: Map<String, String>, onPick: (String, String?) -> Unit) {
    Grid(
        config = {
            val cell = 74.dp * fontScale.coerceAtLeast(1f)
            val columns = ((constraints.maxWidth.toDp() + Space.xs) / (cell + Space.xs)).toInt().coerceIn(1, 4)
            repeat(columns) { column(1.fr) }
            gap(Space.xs)
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
    ) {
        for (cpu in cpus) {
            val control = controls[cpu]
            val state = when (control?.spec?.id?.let(overrides::get)) {
                "0", "N" -> CoreState.OFFLINE
                "1", "Y" -> CoreState.ONLINE
                else -> CoreState.DEFAULT
            }
            CoreTile(cpu, state, control != null, Modifier.fillMaxWidth()) {
                if (control != null) onPick(control.spec.id, state.next.value)
            }
        }
    }
}

@Composable
private fun CoreTile(cpu: Int, state: CoreState, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val corner by animateDpAsState(when (state) {
        CoreState.DEFAULT -> 8.dp
        CoreState.OFFLINE -> 16.dp
        CoreState.ONLINE -> 24.dp
    }, motion.fastSpatialSpec(), label = "CPU core shape")
    val background by animateColorAsState(when (state) {
        CoreState.DEFAULT -> colors.surfaceContainer
        CoreState.OFFLINE -> colors.secondaryContainer
        CoreState.ONLINE -> colors.primaryContainer
    }, motion.fastEffectsSpec(), label = "CPU core color")
    val foreground = when (state) {
        CoreState.DEFAULT -> colors.onSurfaceVariant
        CoreState.OFFLINE -> colors.onSecondaryContainer
        CoreState.ONLINE -> colors.onPrimaryContainer
    }
    Surface(onClick = onClick, enabled = enabled, modifier = modifier, shape = RoundedCornerShape(corner),
        color = background, contentColor = foreground) {
        Column(Modifier.heightIn(min = 70.dp).padding(Space.xs), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.xs, Alignment.CenterVertically)) {
            Icon(state.icon, null, Modifier.size(16.dp))
            Text(stringResource(R.string.profile_cpu_number, cpu), style = MaterialTheme.typography.labelLarge)
            Text(stringResource(state.label), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
        }
    }
}

private sealed interface ProfilePicker {
    data class Kernel(val tunable: Tunable) : ProfilePicker
    data class Device(val setting: DeviceSetting) : ProfilePicker
}

@Composable
private fun inheritLabel(current: String?): String =
    if (current == null) stringResource(R.string.unchanged) else stringResource(R.string.profile_use_system, current)

@Composable
private fun KernelProfilePicker(t: Tunable, saved: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    val current = saved?.let(t.spec::migrateSaved)
    val inherit = inheritLabel(t.display)
    val title = when {
        t.spec.id.endsWith(".min") -> stringResource(R.string.profile_min_frequency)
        t.spec.id.endsWith(".max") -> stringResource(R.string.profile_max_frequency)
        t.spec.id.endsWith(".gov") -> stringResource(R.string.governor)
        else -> t.spec.label
    }
    val choices = if (t.spec.kind == ValueKind.BOOL) listOf("0", "1") else t.choices
    if (choices.isNotEmpty() || t.spec.kind in listOf(ValueKind.CHOICE, ValueKind.BRACKET)) {
        ChoiceSheet(title, listOf(null) + choices, current, { it?.let(t::displayChoice) ?: inherit }, onPick, onDismiss)
    } else {
        val field = rememberSaveable(t.spec.id, saver = TextFieldState.Saver) {
            TextFieldState(current ?: t.value.orEmpty())
        }
        val input = field.text.toString()
        val valid = graph.tunables.validate(t, input) == Validation.Ok
        val numeric = t.spec.kind in listOf(ValueKind.FREQ, ValueKind.INT, ValueKind.KIB, ValueKind.BYTES, ValueKind.MS, ValueKind.NS)
        AppDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
            Column {
                OutlinedTextField(field, lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text),
                    supportingText = { Text(t.spec.note ?: stringResource(R.string.profile_system_value, t.display)) })
                if (saved != null) TextButton(onClick = { onPick(null); onDismiss() }) { Text(inherit) }
            }
        }, confirmButton = {
            TextButton(enabled = valid, onClick = { onPick(input.trim()); onDismiss() }) { Text(stringResource(R.string.save)) }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
    }
}

private data class DeviceOption(val value: String, val label: String)

private data class DeviceSetting(
    val label: Int, val icon: ImageVector, val currentLabel: String?, val selected: DeviceOption?,
    val options: List<DeviceOption>, val update: (SpecialParams, String?) -> SpecialParams,
) {
    val selectedLabel get() = selected?.label
}

@Composable
private fun ProfileRefreshRatePicker(
    setting: DeviceSetting,
    forceSelectedRate: Boolean,
    onPick: (String?, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var rate by rememberSaveable { mutableStateOf(setting.selected?.value) }
    var force by rememberSaveable { mutableStateOf(forceSelectedRate) }
    val inherit = inheritLabel(setting.currentLabel)
    val options = listOf(null) + setting.options
    val count = options.size + 1
    AppSheet(onDismiss) { close ->
        LazyColumn(Modifier.navigationBarsPadding().padding(bottom = Space.l)) {
            item("title") {
                Text(stringResource(setting.label), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = Space.xl, vertical = Space.s))
            }
            itemsIndexed(options, key = { _, option -> option?.value ?: "unchanged" }) { index, option ->
                Segment(index, count, option?.label ?: inherit, onClick = { rate = option?.value },
                    leading = { RadioButton(selected = option?.value == rate, onClick = null) })
            }
            item("force") {
                val rateSelected = rate != null
                SwitchSegment(options.size, count, stringResource(R.string.display_rate_force),
                    checked = rateSelected && force, onChange = { force = it },
                    supporting = stringResource(R.string.display_rate_force_summary), enabled = rateSelected)
            }
            item("done") {
                Button(onClick = { close { onPick(rate, force) } }, shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.s)) {
                    Text(stringResource(R.string.done))
                }
            }
        }
    }
}

@Composable
private fun deviceSettings(saved: SpecialParams, system: SpecialParams?, display: DisplayRates?): List<DeviceSetting> {
    val enabled = stringResource(R.string.enabled)
    val disabled = stringResource(R.string.disabled)
    val native = stringResource(R.string.native_value)
    val modernLocation = Build.VERSION.SDK_INT >= 30
    val off = stringResource(R.string.location_off)
    val location = if (modernLocation) mapOf(0 to off, 3 to stringResource(R.string.location_on)) else mapOf(
        0 to off, 1 to stringResource(R.string.location_sensors), 2 to stringResource(R.string.location_battery),
        3 to stringResource(R.string.location_high),
    )
    val rotations = listOf(stringResource(R.string.portrait), stringResource(R.string.landscape),
        stringResource(R.string.reverse_portrait), stringResource(R.string.reverse_landscape))
    val resources = LocalResources.current
    val locale = resources.configuration.locales[0]
    val number = remember(locale) {
        NumberFormat.getNumberInstance(locale).apply {
            maximumFractionDigits = 2
            isGroupingUsed = false
        }
    }
    fun booleanLabel(value: String) = if (value == "true") enabled else disabled
    fun locationValue(value: Int?) = value?.let { if (modernLocation && it != 0) "3" else it.toString() }
    fun locationLabel(value: String) = location[value.toIntOrNull()] ?: value
    fun orientationLabel(value: String) = value.toIntOrNull()?.let(rotations::getOrNull) ?: value
    fun resolutionLabel(value: String) = if (value == "reset") native else value.replace("x", " × ")
    fun densityLabel(value: String) = if (value == "0") native else resources.getString(R.string.profile_density_value, value)
    fun brightnessLabel(value: String) = resources.getString(R.string.profile_brightness_value, value)
    fun rateLabel(value: Float) = resources.getString(R.string.refresh_rate_hz, number.format(value))
    fun setting(
        label: Int, icon: ImageVector, value: String?, inherited: String?, options: List<String>,
        display: (String) -> String, update: (SpecialParams, String?) -> SpecialParams,
    ): DeviceSetting {
        fun option(raw: String) = DeviceOption(raw, display(raw))
        return DeviceSetting(label, icon, inherited?.let(display), value?.let(::option),
            (options + listOfNotNull(inherited, value)).distinct().map(::option), update)
    }
    val boolean = listOf("true", "false")
    val settings = listOf(
        setting(R.string.wifi_status, Icons.Rounded.Wifi, saved.wifi?.toString(), system?.wifi?.toString(), boolean, ::booleanLabel) { p, v ->
            p.copy(wifi = v?.toBooleanStrictOrNull())
        },
        setting(R.string.battery_saver, Icons.Rounded.BatterySaver, saved.batterySaver?.toString(), system?.batterySaver?.toString(),
            boolean, ::booleanLabel) { p, v -> p.copy(batterySaver = v?.toBooleanStrictOrNull()) },
        setting(R.string.location_mode, Icons.Rounded.LocationOn, locationValue(saved.locationMode), locationValue(system?.locationMode),
            location.keys.map(Int::toString), ::locationLabel) { p, v -> p.copy(locationMode = v?.toIntOrNull()) },
        setting(R.string.display_resolution, Icons.Rounded.Smartphone, saved.resolution, system?.resolution,
            listOf("reset") + resolutionsFor(system?.resolution), ::resolutionLabel) { p, v -> p.copy(resolution = v) },
        setting(R.string.display_density, Icons.Rounded.CropFree, saved.density?.toString(), system?.density?.toString(),
            listOf(0, 320, 360, 400, 420, 440, 480, 520, 560).map(Int::toString), ::densityLabel) { p, v -> p.copy(density = v?.toIntOrNull()) },
        setting(R.string.display_orientation, Icons.Rounded.ScreenRotation, saved.orientation?.toString(), system?.orientation?.toString(),
            rotations.indices.map(Int::toString), ::orientationLabel) { p, v -> p.copy(orientation = v?.toIntOrNull()) },
        setting(R.string.display_brightness, Icons.Rounded.BrightnessMedium, saved.brightnessPercent?.toString(), system?.brightnessPercent?.toString(),
            listOf(10, 25, 40, 50, 60, 75, 90, 100).map(Int::toString), ::brightnessLabel) { p, v -> p.copy(brightnessPercent = v?.toIntOrNull()) },
    )
    val rates = display?.modes.orEmpty().map { it.rate }
    if (rates.size < 2 && saved.refreshRateHz == null) return settings
    fun rateOption(rate: Float) = DeviceOption(rate.toString(), rateLabel(rate))
    val selected = saved.refreshRateHz?.let { rate ->
        val supported = rates.firstOrNull { rate.matchesDisplayRate(it) }
        if (supported != null) rateOption(supported)
        else DeviceOption(rate.toString(), resources.getString(R.string.profile_rate_unavailable, rateLabel(rate)))
    }
    return settings + DeviceSetting(
        R.string.display_rate_title, Icons.Rounded.Speed,
        display?.reportedRate?.takeIf { it.isFinite() && it > 0f }?.let(::rateLabel),
        selected, rates.map(::rateOption),
    ) { p, value -> p.copy(refreshRateHz = value?.toFloatOrNull()) }
}

private fun resolutionsFor(native: String?): List<String> {
    val dimensions = native?.split('x')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 } ?: return emptyList()
    val (width, height) = dimensions
    return listOf(0.75, 0.66, 0.5).map { ratio -> "${(width * ratio).toInt() / 2 * 2}x${(height * ratio).toInt() / 2 * 2}" }
}
