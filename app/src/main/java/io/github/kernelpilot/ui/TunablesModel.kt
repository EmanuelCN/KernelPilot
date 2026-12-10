package io.github.kernelpilot.ui

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.displayValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Turns a write outcome into the message the user sees. */
fun outcomeMessage(ctx: Context, spec: TunableSpec, out: WriteOutcome): String = when (out) {
    is WriteOutcome.Applied -> if (spec.writeOnly) ctx.getString(R.string.sent_tunable_request, spec.label)
        else ctx.getString(R.string.applied_value, spec.label, displayValue(spec, out.effective))
    is WriteOutcome.Requested -> if (out.readback == null)
        ctx.getString(R.string.eem_request_no_readback, out.requested)
    else ctx.getString(R.string.eem_request_readback, out.requested, out.readback)
    is WriteOutcome.Overridden -> ctx.getString(R.string.overridden_value, spec.label, displayValue(spec, out.effective))
    is WriteOutcome.Failed -> ctx.getString(R.string.failed_value, spec.label, out.reason)
    WriteOutcome.NoRoot -> ctx.getString(R.string.root_required_message)
}

data class TunablesState(val loading: Boolean = true, val items: List<Tunable> = emptyList(), val failed: Boolean = false)

/**
 * Shared model for every list of kernel settings. [source] discovers the specs and [deps] names
 * the nodes the spec list depends on. Values always come from the kernel, never local guesses.
 */
open class TunablesViewModel(
    private val key: String,
    private val deps: suspend () -> List<String> = { emptyList() },
    private val restoreAdapters: (suspend (List<TunableSpec>) -> List<TunableSpec>)? = null,
    private val source: suspend () -> List<TunableSpec>,
) : ViewModel() {
    private val initial = graph.sections[key]?.takeIf { it.rooted == graph.priv.isRoot }
    private val _state = MutableStateFlow(
        (initial?.items ?: graph.sections.prefetched(key, graph.priv.isRoot))
            ?.let { TunablesState(false, it) } ?: TunablesState(),
    )
    val state: StateFlow<TunablesState> = _state.asStateFlow()
    private val _zramTransition = MutableStateFlow<Boolean?>(null)
    val zramTransition = _zramTransition.asStateFlow()
    val boot: StateFlow<Map<String, String>> = graph.boot.state.map { it.values }.stateIn(viewModelScope, SharingStarted.Eagerly, graph.boot.value.values)
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var loadJob: Job? = null
    private val manual = HashMap<String, Tunable>()
    private var lastLoad = initial?.checkedAt ?: 0L
    /** Bumped by every write; a refresh that started before a write must not publish its older values. */
    private var writes = 0L

    init {
        val starting = graph.priv.state.value
        val pending = starting == RootState.UNKNOWN || starting == RootState.CHECKING
        if (!pending && (initial == null || SystemClock.elapsedRealtime() - lastLoad >= 2500)) refresh()
        viewModelScope.launch {
            var access: Boolean? = if (pending) null else starting == RootState.GRANTED
            graph.priv.state.collect { next ->
                if (next == RootState.UNKNOWN || next == RootState.CHECKING) return@collect
                val granted = next == RootState.GRANTED
                if (granted == access) return@collect
                val changed = access != null
                access = granted
                manual.clear()
                if (changed) _state.value = TunablesState()
                refresh(rediscover = changed)
            }
        }
    }

    /** Re-reads live values (and rediscovers when needed); latest call wins. */
    fun refresh(rediscover: Boolean = false) {
        loadJob?.cancel()
        val seq = writes
        loadJob = viewModelScope.launch {
            val root = graph.priv.isRoot
            val generation = graph.sections.generation
            val previewJob = if (_state.value.loading) launch {
                val preview = withContext(Dispatchers.Default) { graph.sections.preview(key, root) }
                if (preview.isNotEmpty() && graph.priv.isRoot == root && seq == writes &&
                    graph.sections.generation == generation && _state.value.loading) {
                    _state.value = TunablesState(false, preview)
                }
            } else null
            val items = try {
                graph.prefetch.foreground(key) {
                    withContext(Dispatchers.IO) {
                        onLane(Lane.DISCOVERY) { graph.sections.load(key) { load(rediscover, root, generation) } }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("KernelPilot", "Could not load $key", e)
                _state.value = _state.value.copy(loading = false, failed = true)
                return@launch
            } finally {
                previewJob?.cancel()
            }
            if (seq != writes || root != graph.priv.isRoot) return@launch
            if (generation != graph.sections.generation) {
                refresh(rediscover)
                return@launch
            }
            lastLoad = SystemClock.elapsedRealtime()
            val old = _state.value.items.associateBy { it.spec.id }
            _state.value = TunablesState(false, items.map { n ->
                val value = manual[n.spec.path]?.takeIf { n.spec.deferred && !graph.io.guard.quarantined(n.spec.path) } ?: n
                old[n.spec.id]?.takeIf { it == value } ?: value
            })
        }
    }

    /** Refresh on return to the screen, unless a load just finished (the first start follows init). */
    fun refreshIfStale() {
        val root = graph.priv.state.value
        if (root == RootState.UNKNOWN || root == RootState.CHECKING) return
        if (loadJob?.isActive != true && (graph.sections[key] == null ||
            SystemClock.elapsedRealtime() - lastLoad >= 2500)) refresh()
    }

    private suspend fun load(rediscover: Boolean, access: Boolean, generation: Long): List<Tunable> = graph.io.batch {
        val now = SystemClock.elapsedRealtime()
        val depPaths = deps()
        val identity = graph.sections.identity()
        val cached = graph.sections[key]?.takeIf { !rediscover && it.rooted == access && it.identity == identity &&
            now - it.at < SectionCache.MAX_AGE_MS }
        if (cached != null) {
            if (now - cached.checkedAt < 500) return@batch cached.items
            val items = graph.tunables.load(cached.specs, depPaths)
            val depNow = graph.io.readMany(depPaths)
            val previouslyReadable = cached.items.filter { it.raw != null }.mapTo(HashSet()) { it.spec.id }
            val vanished = items.any { it.raw == null && it.spec.id in previouslyReadable }
            if (depNow == cached.deps && !vanished && cached.specs.none { !it.deferred && graph.io.guard.quarantined(it.path) }) {
                if (graph.priv.isRoot == access) graph.sections.put(key, cached.copy(items = items, checkedAt = now), generation)
                return@batch items
            }
        }
        graph.io.fresh {
            val stored = if (cached == null && !rediscover)
                graph.sections.restore(key, access, identity, restoreAdapters != null, graph.io.readMany(depPaths)) else null
            var specs = stored?.let { restoreAdapters?.invoke(it) ?: it }.orEmpty()
            var items = if (stored == null) emptyList() else graph.tunables.load(specs)
            val discovered = stored == null || items.any { !it.spec.deferred && !it.spec.writeOnly && it.raw == null }
            if (discovered) {
                specs = source()
                items = graph.tunables.load(specs, depPaths)
            }
            if (graph.priv.isRoot == access) graph.sections.put(key, SectionCache.Entry(
                specs, graph.io.readMany(depPaths), items, now, rooted = access, identity = identity,
            ), generation, discovered = discovered)
            items
        }
    }

    fun apply(t: Tunable, value: String) = viewModelScope.launch {
        if (t.spec.id.startsWith("zram.") && _zramTransition.value != null) return@launch
        val changingZramState = t.spec.id == "zram.enabled"
        if (changingZramState) _zramTransition.value = value.trim() == "1"
        try {
            writes++
            loadJob?.cancel()
            val manualValue = manual.remove(t.spec.path)
            val out = if (manualValue != null) graph.tunables.applyManual(manualValue, value) else graph.tunables.apply(t.spec, value)
            val effective = when (out) {
                is WriteOutcome.Applied -> out.effective
                is WriteOutcome.Overridden -> out.effective
                else -> null
            }
            if (manualValue != null && effective != null && !graph.io.guard.quarantined(t.spec.path)) {
                manual[t.spec.path] = manualValue.copy(raw = effective, value = effective)
            }
            graph.sections.expire(key)
            when {
                key.startsWith("iotun_") && t.spec.id.endsWith(".scheduler") -> {
                    graph.sections.invalidate(Block.IO_MENU_SECTION)
                    graph.sections.invalidateSearch(key)
                }
                key == Block.IO_MENU_SECTION && t.spec.id.endsWith(".scheduler") ->
                    graph.sections.invalidateSearch("iotun_${t.spec.group}")
                key == "cpu" && t.spec.id.endsWith(".gov") ->
                    graph.sections.invalidateSearch("gov_${t.spec.id.removePrefix("cpu.").removeSuffix(".gov")}")
                changingZramState -> graph.sections.invalidateSearch("mem")
            }
            // Keep boot values in the node's units.
            val saved = when (out) {
                is WriteOutcome.Requested -> out.requested
                is WriteOutcome.Applied, is WriteOutcome.Overridden -> value.trim()
                else -> null
            }
            if (saved != null && t.spec.id in boot.value)
                graph.boot.update { it.withValue(t.spec.id, saved) }
            refresh(rediscover = out is WriteOutcome.Failed || t.spec.id.endsWith(":governor"))
            if (changingZramState) loadJob?.join()
            _messages.send(outcomeMessage(graph.app, t.spec, out))
        } finally {
            if (changingZramState) _zramTransition.value = null
        }
    }

    fun setBoot(t: Tunable, on: Boolean) = viewModelScope.launch {
        if (on && !t.canApplyOnBoot) return@launch
        val v = t.value
        graph.boot.update { b -> b.withValue(t.spec.id, v.takeIf { on }) }
        _messages.send(graph.app.getString(if (on) R.string.boot_on_message else R.string.boot_off_message, t.spec.label))
    }

    /** Reads a deferred vendor node the user asked for, then lists it with its value when it answered. */
    fun readDeferred(t: Tunable) = viewModelScope.launch {
        val (value, issue) = onLane(Lane.INTERACTIVE) { graph.tunables.loadManual(t.spec) }
        if (value == null) {
            _messages.send(graph.app.getString(if (issue == ReadIssue.STUCK) R.string.read_value_stuck else R.string.read_value_failed, t.spec.label))
            if (issue == ReadIssue.STUCK) refresh(rediscover = true)
        } else if (graph.priv.isRoot) {
            manual[t.spec.path] = value
            _state.value = _state.value.copy(items = _state.value.items.map { if (it.spec.id == value.spec.id) value else it })
        }
    }

    fun say(msg: String) = viewModelScope.launch { _messages.send(msg) }
}
