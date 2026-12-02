package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.PropConfig
import io.github.kernelpilot.data.PropEdit
import io.github.kernelpilot.data.SavedProp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal data class PropertyEntry(
    val name: String,
    val value: String?,
    val original: String?,
    val bootValue: String?,
    val modified: Boolean,
    val pending: SavedProp? = null,
) {
    val searchName = name.lowercase(Locale.ROOT)
    val searchValue = value.orEmpty().lowercase(Locale.ROOT)
    val displayName = name.replace(".", ".\u200B").replace("_", "_\u200B").replace("-", "-\u200B")
    val onBoot get() = bootValue != null
}

private val nameOrder = compareBy(PropertyEntry::searchName, PropertyEntry::name)

/** Refreshes, interactive writes and boot replay share the same ordering and readback. */
internal class PropertyEditor(
    private val io: KernelIo,
    private val store: JsonStore<PropConfig>,
    private val session: () -> String,
) {
    private val mutex = Mutex()
    private val _snapshot = MutableStateFlow<List<PropertyEntry>?>(null)
    val snapshot = _snapshot.asStateFlow()

    fun find(name: String): PropertyEntry? {
        val rows = snapshot.value ?: return null
        return rows.getOrNull(rows.positionOf(name))
    }

    suspend fun refresh(onlyIfEmpty: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (onlyIfEmpty && _snapshot.value != null) return@withLock true
            val runtime = try {
                Props.list()
            } catch (_: IOException) {
                return@withLock false
            }
            val config = store.value
            val edits = config.currentEdits()
            val old = _snapshot.value.orEmpty().associateBy { it.name }
            val names = runtime.keys + config.props.filterValues { it.onBoot }.keys + config.pending.keys
            _snapshot.value = names.mapNotNull { name ->
                entry(name, runtime[name], config.props[name], edits[name], config.pending[name], old[name])
            }.sortedWith(nameOrder)
            true
        }
    }

    suspend fun save(name: String, value: String, onBoot: Boolean, adding: Boolean) =
        change(name) { current, saved, _ ->
            when {
                adding && !Props.validNewName(name) -> return@change Props.Result.Error("Invalid property name")
                adding && (current != null || saved?.onBoot == true) ->
                    return@change Props.Result.Error("This property already exists. Open it to edit its value.")
                !Props.validValue(value) -> return@change Props.Result.Error("Value must be a single line")
            }
            update(value, if (onBoot) SavedProp(value, true) else null)
        }

    suspend fun setOnBoot(name: String, enabled: Boolean) = change(name) { current, _, _ ->
        if (enabled && current == null) return@change Props.Result.Error("Property is no longer set")
        update(current, if (enabled) SavedProp(checkNotNull(current), true) else null)
    }

    suspend fun restore(name: String) = change(name) { _, _, edit ->
        val original = edit?.original ?: return@change Props.Result.Error("No original value was recorded")
        update(original, null)
    }

    suspend fun delete(name: String) = change(name) { _, _, _ -> update(null, null) }

    /** Read the latest override under the same lock as editor changes after the boot countdown. */
    suspend fun applyOnBoot(name: String) = change(name) { _, saved, _ ->
        if (saved?.onBoot != true) return@change null
        if (!Props.validValue(saved.value)) return@change Props.Result.Error("Value must be a single line")
        update(saved.value, saved, bootReplay = true)
    }

    fun exportConfiguration(): Map<String, SavedProp> {
        val config = store.value
        val runtime = config.edits.mapNotNull { (name, edit) ->
            edit.value?.let { name to SavedProp(it, false) }
        }.toMap()
        return runtime + config.props + config.pending
    }

    // Imported values are drafts. Android has no read-only check that verifies a property write.
    suspend fun importConfiguration(saved: Map<String, SavedProp>, replace: Boolean) {
        mutex.withLock {
            store.restore { config ->
                val alreadyActive = config.props.filter { (name, value) -> saved[name] == value }
                val drafts = saved - alreadyActive.keys
                config.copy(
                    props = if (replace) alreadyActive else config.props - drafts.keys,
                    pending = if (replace) drafts else (config.pending - alreadyActive.keys) + drafts,
                )
            }
            _snapshot.value = null
        }
    }

    suspend fun clearBootOverrides() = mutex.withLock {
        store.restore { it.copy(props = it.props.filterValues { value -> !value.onBoot }) }
        _snapshot.value = null
    }

    suspend fun discardImported(name: String): Props.Result = mutex.withLock {
        try {
            store.restore { it.copy(pending = it.pending - name) }
            patch(name, find(name)?.value)
            Props.Result.Ok
        } catch (_: IOException) {
            Props.Result.Error("Could not save property settings")
        }
    }

    private fun PropConfig.currentEdits() = edits.takeIf { editSession == session() }.orEmpty()

    private suspend fun change(
        name: String,
        operation: suspend Change.(String?, SavedProp?, PropEdit?) -> Props.Result?,
    ): Props.Result? = onLane(Lane.INTERACTIVE) {
        withContext(Dispatchers.IO) {
            if (!Props.validName(name)) return@withContext Props.Result.Error("Invalid property name")
            mutex.withLock {
                // Once a write starts, complete readback and persistence even if the screen closes.
                withContext(NonCancellable) {
                    try {
                        val config = store.value
                        val saved = config.props[name]
                        val edit = config.currentEdits()[name]
                        val current = Props.read(name)
                        val change = Change(name, current, saved, edit)
                        val result = change.operation(current, saved, edit)
                        patch(name, change.runtime)
                        result
                    } catch (e: IOException) {
                        Props.Result.Error(e.message ?: "Could not read system properties")
                    }
                }
            }
        }
    }

    private inner class Change(
        private val name: String,
        private val before: String?,
        private val savedBefore: SavedProp?,
        private val editBefore: PropEdit?,
    ) {
        var runtime = before
            private set

        suspend fun update(value: String?, saved: SavedProp?, bootReplay: Boolean = false): Props.Result {
            // Legacy overrides have no baseline. At boot we can observe one before a write,
            // provided the override is not already active.
            val original = if (editBefore != null) editBefore.original else
                before.takeIf { savedBefore == null || bootReplay && before != value }

            val write = if (before == value) Props.Result.Ok else verifiedWrite(value)
            val edit = when {
                runtime != before -> PropEdit(runtime, original)
                editBefore != null -> editBefore
                savedBefore?.onBoot == true && saved == null -> PropEdit(null, null)
                saved != null && original != null -> PropEdit(runtime, original)
                else -> null
            }
            try {
                persist(if (write == Props.Result.Ok) saved else savedBefore, edit, clearPending = write == Props.Result.Ok)
            } catch (e: IOException) {
                val rollback = if (runtime != before) verifiedWrite(before) else Props.Result.Ok
                store.update(persist = false) { it.withProperty(name, savedBefore, editBefore) }
                val detail = if (rollback is Props.Result.Error) ". Runtime rollback failed: ${rollback.msg}" else ""
                return Props.Result.Error("Could not save property settings$detail")
            }
            return write
        }

        private suspend fun verifiedWrite(value: String?): Props.Result {
            val result = Props.write(io, name, value)
            val readback = try {
                Props.read(name)
            } catch (e: IOException) {
                return Props.Result.Error(e.message ?: "Could not verify the property")
            }
            runtime = readback
            if (result is Props.Result.Error) return result
            return if (readback == value) Props.Result.Ok
            else Props.Result.Error(if (value == null) "Property is still present" else "Property did not read back as requested")
        }

        private suspend fun persist(saved: SavedProp?, edit: PropEdit?, clearPending: Boolean) {
            store.restore {
                val next = it.withProperty(name, saved, edit)
                if (clearPending) next.copy(pending = next.pending - name) else next
            }
        }
    }

    private fun PropConfig.withProperty(name: String, saved: SavedProp?, edit: PropEdit?): PropConfig {
        val current = currentEdits()
        return copy(
            props = if (saved == null) props - name else props + (name to saved),
            edits = if (edit == null) current - name else current + (name to edit),
            editSession = session(),
        )
    }

    private fun patch(name: String, runtime: String?) {
        val previous = _snapshot.value ?: return
        val config = store.value
        val index = previous.positionOf(name)
        val old = previous.getOrNull(index)
        val next = entry(name, runtime, config.props[name], config.currentEdits()[name], config.pending[name], old)
        if (old === next) return
        _snapshot.value = previous.toMutableList().apply {
            when {
                index < 0 && next != null -> add(-index - 1, next)
                index >= 0 && next == null -> removeAt(index)
                index >= 0 && next != null -> set(index, next)
            }
        }
    }

    private fun List<PropertyEntry>.positionOf(name: String): Int {
        val normalized = name.lowercase(Locale.ROOT)
        return binarySearch { row ->
            val primary = row.searchName.compareTo(normalized)
            if (primary == 0) row.name.compareTo(name) else primary
        }
    }

    private fun entry(
        name: String, value: String?, saved: SavedProp?, edit: PropEdit?, pending: SavedProp?, old: PropertyEntry?,
    ): PropertyEntry? {
        val boot = saved?.takeIf { it.onBoot }?.value
        if (value == null && boot == null && pending == null) return null
        val original = edit?.original
        val modified = edit != null && edit.value == value && value != original
        if (old != null && old.value == value && old.original == original &&
            old.bootValue == boot && old.modified == modified && old.pending == pending) return old
        return PropertyEntry(name, value, original, boot, modified, pending)
    }
}
