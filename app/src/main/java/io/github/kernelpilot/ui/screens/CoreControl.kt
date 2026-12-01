package io.github.kernelpilot.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.ui.TunablesViewModel
import io.github.kernelpilot.ui.components.BootToggle
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.TunableList
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val HotplugGroup = "Core control"

private fun Tunable?.online() = when (this?.value) {
    "1" -> true
    "0" -> false
    else -> null
}

private data class CoreStates(
    val online: Map<Int, Boolean> = emptyMap(),
    val pending: Map<Int, Boolean> = emptyMap(),
) {
    fun displayed(cpu: Int, control: Tunable?) = pending[cpu] ?: online[cpu] ?: control.online()
}

private class CoreControlViewModel : TunablesViewModel(
    "corectl",
    deps = { graph.topology().possible.map(Cpu::onlinePath) },
    source = {
        val topology = graph.topology()
        Cpu.hotplugSpecs(graph.io, topology) + Cpu.coreCtlSpecs(graph.io, topology)
    },
) {
    private val reads = Mutex()
    private val _cores = MutableStateFlow(CoreStates())
    val cores = _cores.asStateFlow()

    suspend fun refreshOnline(cpus: List<Int>, completedCpu: Int? = null) = reads.withLock {
        val online = Cpu.onlineStates(graph.io, cpus)
        _cores.update {
            it.copy(online = online, pending = if (completedCpu == null) it.pending else it.pending - completedCpu)
        }
    }

    fun toggle(cpus: List<Int>, cpu: Int, control: Tunable) {
        val current = _cores.value
        if (!graph.priv.isRoot || control.availability != Availability.WRITABLE || cpu in current.pending) return
        val desired = current.displayed(cpu, control)?.not() ?: return
        _cores.update { it.copy(pending = it.pending + (cpu to desired)) }
        val write = apply(control, if (desired) "1" else "0")
        viewModelScope.launch {
            write.join()
            refreshOnline(cpus, completedCpu = cpu)
        }
    }

    fun setCoreBoot(cpu: Int, control: Tunable, enabled: Boolean) {
        val current = _cores.value
        if (cpu in current.pending) return
        val value = current.displayed(cpu, control)?.let { if (it) "1" else "0" } ?: control.value
        setBoot(control.copy(value = value), enabled)
    }
}

@Composable
fun CoreControlScreen() {
    val vm = viewModel(key = "corectl") { CoreControlViewModel() }
    val state by vm.state.collectAsStateWithLifecycle()
    val cores by vm.cores.collectAsStateWithLifecycle()
    val boot by vm.boot.collectAsStateWithLifecycle()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val layout by produceState<Pair<CpuTopology, List<Int>>?>(null) {
        val topology = graph.topology()
        val present = Parse.cpuList(graph.io.read("${Cpu.BASE}/present")).ifEmpty { topology.possible }
        value = topology to present
    }
    val topology = layout?.first
    val present = layout?.second
    val cpus = present.orEmpty()
    val (hotplug, advanced) = remember(state.items) {
        val (hotplug, advanced) = state.items.partition { it.spec.group == HotplugGroup }
        hotplug.associateBy { it.spec.path } to advanced
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle, cpus) {
        if (cpus.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            graph.settings.flow(Settings.refreshMs).collectLatest { interval ->
                while (true) {
                    vm.refreshOnline(cpus)
                    delay(interval.coerceAtLeast(500))
                }
            }
        }
    }
    val statuses = CoreStatusLabels(
        stringResource(R.string.online),
        stringResource(R.string.offline),
        stringResource(R.string.unavailable),
    )
    val statusStyle = MaterialTheme.typography.bodyMedium
    val measurer = rememberTextMeasurer()
    val statusWidth = with(LocalDensity.current) {
        remember(measurer, statusStyle, statuses) {
            listOf(statuses.online, statuses.offline, "—").maxOf { measurer.measure(it, statusStyle).size.width }
        }.toDp()
    }
    val onlineCount = remember(cpus, cores, hotplug) {
        val states = cpus.map { cores.displayed(it, hotplug[Cpu.onlinePath(it)]) }
        states.count { it == true }.takeIf { states.isNotEmpty() && states.none { it == null } }
    }
    SubmenuScaffold { pad ->
        TunableList(
            vm, pad,
            title = stringResource(R.string.core_control),
            context = onlineCount?.let { stringResource(R.string.core_online_count, it, cpus.size) },
            visible = advanced,
            showEmpty = present?.isEmpty() == true,
            emptyText = stringResource(R.string.no_hotplug),
            header = {
                item("hotplug_notice") { Notice(Icons.Rounded.Info, stringResource(R.string.hotplug_note)) }
                itemsIndexed(cpus, key = { _, cpu -> "cpu_${cpu}" }, contentType = { _, _ -> "core" }) { index, cpu ->
                    val control = hotplug[Cpu.onlinePath(cpu)]
                    val online = cores.displayed(cpu, control)
                    val writable = control?.takeIf {
                        it.availability == Availability.WRITABLE && root == RootState.GRANTED && online != null
                    }
                    val armed = control != null && control.spec.id in boot
                    val bootEnabled = control?.showsBootControl(armed) == true && cpu !in cores.pending
                    CoreRow(
                        index, cpus.size, cpu, topology?.clusterOf(cpu)?.name, online, statuses, statusWidth,
                        locked = writable == null,
                        armed = armed,
                        bootEnabled = bootEnabled,
                        onToggle = writable?.let { { vm.toggle(cpus, cpu, it) } },
                        onBoot = { if (control != null) vm.setCoreBoot(cpu, control, it) },
                    )
                }
            },
        )
    }
}

private data class CoreStatusLabels(val online: String, val offline: String, val unavailable: String) {
    fun description(state: Boolean?) = when (state) {
        true -> online
        false -> offline
        null -> unavailable
    }
}

@Composable
private fun CoreRow(
    index: Int,
    count: Int,
    cpu: Int,
    cluster: String?,
    online: Boolean?,
    statuses: CoreStatusLabels,
    statusWidth: Dp,
    locked: Boolean,
    armed: Boolean,
    bootEnabled: Boolean,
    onToggle: (() -> Unit)?,
    onBoot: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val transition = updateTransition(online to locked, label = "Core row")
    val container by transition.animateColor({ motion.defaultEffectsSpec() }, label = "Core tonal background") { (active, _) ->
        if (active == true) lerp(colors.surfaceContainer, colors.primary, 0.09f) else colors.surfaceContainer
    }
    val headline by transition.animateColor({ motion.fastEffectsSpec() }, label = "Core label tone") { (active, unavailable) ->
        if (active == true && !unavailable) colors.onSurface else colors.onSurfaceVariant
    }
    Segment(
        index, count, "CPU ${cpu}",
        modifier = Modifier.padding(top = if (index == 0) Space.m else 0.dp)
            .motionFrameRate(transition.isRunning || transition.currentState != transition.targetState)
            .semantics { stateDescription = statuses.description(online) },
        onClick = onToggle,
        containerColor = container,
        headlineColor = headline,
        supportingContent = cluster?.let { name ->
            { Text(name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) }
        },
        trailing = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoreStatus(online, locked, statuses, statusWidth, transition)
                BootToggle(armed, bootEnabled, onBoot)
            }
        },
    )
}

@Composable
private fun CoreStatus(
    online: Boolean?, locked: Boolean, statuses: CoreStatusLabels, textWidth: Dp,
    transition: Transition<Pair<Boolean?, Boolean>>,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val tone by transition.animateColor({ motion.fastEffectsSpec() }, label = "Core status tone") { (active, unavailable) ->
        if (active == true && !unavailable) colors.primary else colors.onSurfaceVariant
    }
    val indicator by transition.animateColor({ motion.fastEffectsSpec() }, label = "Core indicator tone") { (active, _) ->
        if (active == true) colors.primary else colors.outline
    }
    val dotScale by transition.animateFloat({ motion.fastSpatialSpec() }, label = "Core indicator scale") { (active, _) ->
        if (active == true) 1f else 0.8f
    }
    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
            if (locked) {
                Icon(Icons.Rounded.Lock, stringResource(R.string.core_control_locked), tint = colors.onSurfaceVariant)
            } else {
                Box(
                    Modifier.size(7.dp)
                        .graphicsLayer {
                            scaleX = dotScale
                            scaleY = dotScale
                        }
                        .drawBehind { drawCircle(indicator) },
                )
            }
        }
        AnimatedContent(
            targetState = online,
            modifier = Modifier.width(textWidth).clearAndSetSemantics {},
            transitionSpec = {
                ContentTransform(fadeIn(motion.fastEffectsSpec()), fadeOut(motion.fastEffectsSpec()), sizeTransform = null)
            },
            contentAlignment = Alignment.CenterStart,
            label = "Core status text",
        ) { state ->
            BasicText(
                if (state == null) "—" else statuses.description(state),
                color = ColorProducer { tone },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
