package io.github.kernelpilot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.R
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.data.CustomTunable
import io.github.kernelpilot.data.validBackupValue
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.NodePolicy
import io.github.kernelpilot.kernel.Tunable
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val customKernelRoots = listOf("/sys", "/proc/sys", "/dev/cpuset", "/dev/stune", "/dev/cpuctl")

private fun inKernelRoots(path: String, directory: Boolean): Boolean =
    path.startsWith('/') && path.none(Char::isISOControl) &&
        path.split('/').none { it == "." || it == ".." } &&
        customKernelRoots.any { path.startsWith("$it/") || directory && path == it }

internal fun validCustomPath(path: String): Boolean {
    val trimmed = path.trim()
    return inKernelRoots(trimmed, directory = false) && !trimmed.endsWith('/') &&
        NodePolicy.access(trimmed) != NodePolicy.Access.NEVER
}

internal data class KernelFile(val name: String, val directory: Boolean)

/** Lists metadata only. Selecting a file returns its path to the active Add sheet. */
internal suspend fun listKernelFiles(directory: String): List<KernelFile> = onLane(Lane.INTERACTIVE) {
    val io = graph.io
    val canonical = io.canonicalPaths(listOf(directory))[directory]
    if (canonical == null || !inKernelRoots(canonical, directory = true)) return@onLane emptyList()
    withContext(Dispatchers.IO) {
        val result = graph.priv.run("""
            cd ${q(io.file(canonical).path)} && for f in *; do
                if [ -d "${'$'}f" ]; then printf 'd %s\n' "${'$'}f"
                elif [ -f "${'$'}f" ]; then printf 'f %s\n' "${'$'}f"; fi
            done
        """.trimIndent())
        if (result.ok) result.out.mapNotNull { line ->
            line.substringAfter(' ', "").takeIf { it.isNotEmpty() }?.let { KernelFile(it, line.startsWith("d ")) }
        } else io.list(canonical).mapNotNull { name ->
            val file = io.file("$canonical/$name")
            when {
                file.isDirectory -> KernelFile(name, true)
                file.isFile -> KernelFile(name, false)
                else -> null
            }
        }
    }
}

internal data class CustomNode(val canonicalPath: String, val tunable: Tunable)

internal sealed interface CustomPathCheck {
    data class Ready(val node: CustomNode) : CustomPathCheck
    data class Invalid(val message: Int) : CustomPathCheck
}

internal data class RemovedTunable(
    val item: CustomTunable,
    val index: Int,
    val bootValue: String?,
    val node: CustomNode?,
)
internal data class CustomTunableNotice(val message: String, val removed: RemovedTunable? = null)

internal class CustomTunablesViewModel : ViewModel() {
    // Keep previews across navigation entries, but never carry over an imported node's review.
    val previews = buildMap {
        val root = graph.priv.isRoot
        for (item in graph.custom.value.items) {
            if (!item.imported) recent[item.path]?.takeIf { it.first == root }?.let { put(item.path, it.second) }
        }
    }
    private val _nodes = MutableStateFlow<Map<String, CustomNode?>>(emptyMap())
    val nodes = _nodes.asStateFlow()
    private val _notices = Channel<CustomTunableNotice>(Channel.BUFFERED)
    val notices = _notices.receiveAsFlow()

    suspend fun refresh() = onLane(Lane.CUSTOM) {
        val registry = graph.custom.value.items
        val paths = registry.filterNot { it.imported }.map { it.path }.filter(::validCustomPath)
        recent.keys.retainAll(paths.toSet())
        for (chunk in paths.chunked(32)) {
            val resolved = graph.io.canonicalPaths(chunk)
            for (path in chunk) probes.withLock {
                if (graph.custom.value.items !== registry && graph.custom.value.items.none { it.path == path && !it.imported }) return@withLock
                val node = resolved[path]?.takeIf(::validCustomPath)?.let { inspect(path, it) }
                if (graph.custom.value.items === registry || graph.custom.value.items.any { it.path == path && !it.imported }) cache(path, node)
            }
        }
    }

    suspend fun review(path: String) = onLane(Lane.INTERACTIVE) {
        probes.withLock {
            if (graph.custom.value.items.none { it.path == path }) return@withLock
            val node = resolve(path)?.let { inspect(path, it) }
            if (graph.custom.value.items.any { it.path == path }) cache(path, node)
        }
    }

    suspend fun check(path: String): CustomPathCheck = onLane(Lane.INTERACTIVE) {
        if (!validCustomPath(path)) return@onLane CustomPathCheck.Invalid(R.string.custom_path_hint)
        val canonical = resolve(path) ?: return@onLane CustomPathCheck.Invalid(R.string.custom_unreadable)
        if (registered(path, canonical)) return@onLane CustomPathCheck.Invalid(R.string.custom_duplicate)
        val node = probes.withLock { inspect(path, canonical) }
        if (node != null) CustomPathCheck.Ready(node) else CustomPathCheck.Invalid(R.string.custom_unreadable)
    }

    /** A successful preview supplies the first card value without a second read of the node. */
    suspend fun register(path: String, node: CustomNode): Int? = mutations.withLock {
        try {
            if (registered(path, node.canonicalPath)) return@withLock R.string.custom_duplicate
            if (resolve(path) != node.canonicalPath) return@withLock R.string.custom_unreadable
            graph.originalValue(graph.customSpec(path, node.tunable.spec.label), node.tunable.value)
            val entries = graph.custom.value.items + CustomTunable(path)
            withContext(NonCancellable) {
                cache(path, node)
                try {
                    persist(entries)
                } catch (e: IOException) {
                    forget(path)
                    throw e
                }
            }
            null
        } catch (_: IOException) {
            R.string.custom_save_failed
        }
    }

    fun rename(path: String, label: String) = mutate {
        persist(graph.custom.value.items.map { if (it.path == path) it.copy(label = label) else it })
        null
    }

    fun remove(path: String) = mutate {
        val items = graph.custom.value.items
        val index = items.indexOfFirst { it.path == path }
        if (index < 0) return@mutate null
        val removed = RemovedTunable(items[index], index, graph.boot.value.values[bootId(path)], nodes.value[path])
        persist(items.filterIndexed { i, _ -> i != index }, bootId(path))
        forget(path)
        CustomTunableNotice(graph.app.getString(R.string.custom_removed, removed.item.label), removed)
    }

    fun undo(removed: RemovedTunable) = mutate {
        val path = removed.item.path
        val canonical = resolve(path)
        if (registered(path, canonical)) return@mutate notice(R.string.custom_duplicate)
        val items = graph.custom.value.items.toMutableList()
        items.add(removed.index.coerceAtMost(items.size), removed.item)
        // The restored card can render immediately, even if its kernel node has since vanished.
        val node = removed.node?.takeIf { it.canonicalPath == canonical }
            ?: probes.withLock { canonical?.let { inspect(path, it) } }
        cache(path, node)
        try {
            persist(items, bootId(path), removed.bootValue)
        } catch (e: IOException) {
            forget(path)
            throw e
        }
        null
    }

    fun setBoot(path: String, enabled: Boolean) = mutate {
        val items = graph.custom.value.items
        val item = items.firstOrNull { it.path == path } ?: return@mutate null
        val node = nodes.value[path]
        if (enabled && (node == null || !node.tunable.canApplyOnBoot || !NodePolicy.allowsBoot(path) ||
                resolve(path) != node.canonicalPath || !graph.io.writableFile(node.canonicalPath) ||
                node.tunable.value?.let(::validBackupValue) != true))
            return@mutate notice(R.string.custom_unreadable)
        val target = node?.takeIf { enabled }
        persist(items.map { if (it.path == path) it.copy(bootPath = target?.canonicalPath) else it },
            bootId(path), target?.tunable?.value)
        val message = if (enabled) R.string.boot_on_message else R.string.boot_off_message
        CustomTunableNotice(graph.app.getString(message, item.label))
    }

    fun apply(item: CustomTunable, value: String) = mutate {
        if (graph.custom.value.items.none { it.path == item.path }) return@mutate null
        val spec = graph.customSpec(item.path, item.label)
        val out = probes.withLock {
            val node = nodes.value[item.path]
            if (node == null || resolve(item.path) != node.canonicalPath) {
                cache(item.path, null)
                return@withLock WriteOutcome.Failed(graph.app.getString(R.string.custom_unreadable))
            }
            val outcome = graph.tunables.applyManual(node.tunable, value)
            val effective = when (outcome) {
                is WriteOutcome.Applied -> outcome.effective
                is WriteOutcome.Overridden -> outcome.effective
                else -> null
            }
            if (effective != null) {
                cache(item.path, node.copy(tunable = node.tunable.copy(raw = effective, value = effective)))
                if (validBackupValue(effective)) {
                    val updated = graph.custom.value.items.map {
                        if (it.path == item.path) it.copy(savedValue = effective, imported = false) else it
                    }
                    val id = bootId(item.path)
                    if (id in graph.boot.value.values && updated.any { it.path == item.path && it.bootPath == node.canonicalPath })
                        persist(updated, id, effective)
                    else persist(updated)
                }
            }
            outcome
        }
        CustomTunableNotice(outcomeMessage(graph.app, spec, out))
    }

    private fun mutate(action: suspend () -> CustomTunableNotice?) = viewModelScope.launch {
        val notice = try {
            mutations.withLock { action() }
        } catch (_: IOException) {
            notice(R.string.custom_save_failed)
        }
        if (notice != null) _notices.send(notice)
    }

    private fun notice(message: Int) = CustomTunableNotice(graph.app.getString(message))

    private fun cache(path: String, node: CustomNode?) {
        if (node == null) recent.remove(path)
        else recent[path] = graph.priv.isRoot to node
        if (!_nodes.value.containsKey(path) || _nodes.value[path] != node) _nodes.value += path to node
    }

    private fun forget(path: String) {
        recent.remove(path)
        _nodes.value -= path
    }

    private suspend fun resolve(path: String): String? {
        if (!validCustomPath(path)) return null
        return graph.io.canonicalPaths(listOf(path))[path]?.takeIf(::validCustomPath)
    }

    private suspend fun registered(path: String, canonical: String?): Boolean {
        val paths = graph.custom.value.items.map { it.path }
        if (path in paths) return true
        if (canonical == null || paths.isEmpty()) return false
        // Compare resolved aliases, but keep the exact registered path as the persistent ID.
        return canonical in graph.io.canonicalPaths(paths.filter(::validCustomPath)).values
    }

    private suspend fun inspect(path: String, canonical: String): CustomNode? {
        val io = graph.io
        if (io.guard.quarantined(path) || io.guard.quarantined(canonical)) return null
        val spec = graph.customSpec(canonical, path.substringAfterLast('/')).copy(allowBoot = NodePolicy.allowsBoot(path))
        val live = if (graph.priv.isRoot) {
            graph.tunables.loadManual(spec, requireWriteMode = true).first
        } else withContext(Dispatchers.IO) {
            if (!io.file(canonical).isFile) return@withContext null
            io.readMany(listOf(canonical), bounded = true, classified = true)[canonical]?.let { value ->
                Tunable(spec.copy(deferred = false), value, value, emptyList(), Availability.READ_ONLY)
            }
        }
        return live?.let { CustomNode(canonical, it) }
    }

    /** The existing stores remain independent on disk. Roll back both on a failed write. */
    private suspend fun persist(items: List<CustomTunable>, bootKey: String? = null, bootValue: String? = null) {
        val old = graph.custom.value
        val oldBoot = bootKey?.let { graph.boot.value.values[it] }
        suspend fun updateBoot(value: String?) {
            if (bootKey == null) return
            graph.boot.update { config ->
                config.withValue(bootKey, value)
            }
        }
        withContext(NonCancellable) {
            try {
                updateBoot(bootValue)
                graph.custom.update { it.copy(items = items) }
            } catch (e: IOException) {
                runCatching { graph.custom.update { old } }
                runCatching { updateBoot(oldBoot) }
                throw e
            }
        }
    }

    companion object {
        // Search and Kernel settings can both own a model for the same registry.
        private val recent = mutableMapOf<String, Pair<Boolean, CustomNode>>()
        private val mutations = Mutex()
        private val probes = Mutex()
    }
}

internal fun bootId(path: String) = "custom:$path"
