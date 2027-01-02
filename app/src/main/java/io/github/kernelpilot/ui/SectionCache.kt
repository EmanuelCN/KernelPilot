package io.github.kernelpilot.ui

import android.os.SystemClock
import androidx.core.util.AtomicFile
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** Live section state stays in memory. Only discovery metadata is eligible for disk storage. */
class SectionCache(file: File, private val scope: CoroutineScope, private val identify: () -> String) {
    data class Entry(
        val specs: List<TunableSpec>, val deps: Map<String, String?>, val items: List<Tunable>,
        val at: Long, val checkedAt: Long = at, val rooted: Boolean, val identity: String,
    )

    @Serializable
    private data class Snapshot(
        val identity: String, val specs: List<TunableSpec> = emptyList(), val restorable: Boolean,
        val capturedAt: Long, val provider: JsonElement? = null, val revision: Int = 0,
        val dependencySignature: String? = null,
    )

    // Only these providers changed their discovery rules. Preserve the other warm sections.
    private fun revision(key: String): Int = when {
        key == "ddr" || key == "provider:bus" || key == "provider:bus-v3" -> 5
        key == "corectl" -> 1
        key == "misc" -> 4
        key == "sched" -> 5
        key == "gpu" || key == "provider:gpu-v2" -> 7
        key == "provider:gpu" -> 4
        key == "mem" -> 4
        key.startsWith("gov_") -> 2
        key.startsWith("iotun_") -> 1
        else -> 0
    }

    private val live = ConcurrentHashMap<String, Entry>()
    private val memoryLock = Any()
    internal data class SearchChange(val revision: Long, val invalidated: Boolean)
    private val _searchChanges = MutableStateFlow<Map<String, SearchChange>>(emptyMap())
    internal val searchChanges = _searchChanges.asStateFlow()
    private val _searchGeneration = MutableStateFlow(0L)
    internal val searchGeneration = _searchGeneration.asStateFlow()

    private fun searchChanged(key: String, invalidated: Boolean = false) {
        if (!isKernelSearchSection(key)) return
        _searchChanges.update {
            it + (key to SearchChange((it[key]?.revision ?: 0L) + 1, invalidated))
        }
    }
    private data class Prefetch(val items: List<Tunable>, val at: Long, val rooted: Boolean)
    private val prefetched = LinkedHashMap<String, Prefetch>()
    @Volatile var generation: Long = 0
        private set
    private class SectionLock(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val locks = HashMap<String, SectionLock>()
    private val atomic = AtomicFile(file)
    private val json = Json { ignoreUnknownKeys = true }
    private val snapshotsLock = Mutex()
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val snapshots = scope.async(Dispatchers.IO) {
        runCatching {
            require(atomic.baseFile.length() <= MAX_BYTES)
            json.decodeFromString<LinkedHashMap<String, Snapshot>>(atomic.readFully().decodeToString())
        }.getOrDefault(linkedMapOf())
    }
    private val identityLock = Mutex()
    private var signature: String? = null
    private var checkedAt = 0L

    init {
        scope.launch(Dispatchers.IO) {
            for (change in changes) {
                delay(300)
                while (changes.tryReceive().isSuccess) { /* coalesce recent discoveries */ }
                val saved = snapshots.await()
                val copy = snapshotsLock.withLock { LinkedHashMap(saved) }
                runCatching {
                    var bytes = json.encodeToString(copy).encodeToByteArray()
                    while (bytes.size > MAX_BYTES && copy.isNotEmpty()) {
                        copy.remove(copy.keys.first())
                        bytes = json.encodeToString(copy).encodeToByteArray()
                    }
                    val out = atomic.startWrite()
                    try {
                        out.write(bytes)
                        atomic.finishWrite(out)
                    } catch (e: java.io.IOException) {
                        atomic.failWrite(out)
                        throw e
                    }
                }
            }
        }
    }

    suspend fun identity(): String = identityLock.withLock {
        val now = SystemClock.elapsedRealtime()
        signature?.takeIf { now - checkedAt < MODULE_CHECK_MS }?.let { return@withLock it }
        withContext(Dispatchers.IO) { identify() }.also {
            signature = it
            checkedAt = now
        }
    }

    suspend fun <T> load(key: String, block: suspend () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(key) { SectionLock() }.also { it.users++ } }
        try {
            return lock.mutex.withLock { block() }
        } finally {
            synchronized(locks) { if (--lock.users == 0) locks.remove(key) }
        }
    }

    operator fun get(key: String): Entry? = live[key]

    fun put(key: String, entry: Entry, expectedGeneration: Long, discovered: Boolean = false) {
        synchronized(memoryLock) {
            if (generation != expectedGeneration) return
            prefetched.remove(key)
            if (live.size >= MAX_SECTIONS && key !in live.keys) live.keys.firstOrNull()?.let(live::remove)
            val previous = live.put(key, entry)
            if (isKernelSearchSection(key) && (previous == null || !previous.hasSameSearchMetadata(entry))) searchChanged(key)
        }
        if (!discovered || key == "custom") return
        scope.launch(Dispatchers.Default) {
            persistSection(key, entry, expectedGeneration)
        }
    }

    private suspend fun persistSection(key: String, entry: Entry, expectedGeneration: Long) {
        val saved = snapshots.await()
        // Plain specs have no executable adapters to reconstruct. Bound their lifetime because
        // vendor interfaces can appear after launch even when the module list does not change.
        val deps = if (tracksDependencies(key)) dependencySignature(entry.deps) else null
        val restorable = (entry.deps.isEmpty() || deps != null) && entry.specs.none { it.reader != null || it.writer != null }
        val specs = entry.specs.map { spec ->
            if (spec.reader == null && spec.writer == null) spec else spec.copy(reader = null, writer = null)
        }
        snapshotsLock.withLock {
            val latest = live[key]
            if (generation != expectedGeneration || latest == null || latest.at != entry.at || latest.rooted != entry.rooted) return
            val storageKey = storageKey(key, entry.rooted)
            if (specs.isEmpty() || specs.size > MAX_SPECS) {
                if (saved.remove(storageKey) != null) changes.trySend(Unit)
                return
            }
            val previous = saved[storageKey]
            val captured = System.currentTimeMillis()
            if (previous != null && previous.identity == entry.identity && previous.revision == revision(key) && previous.restorable == restorable &&
                captured - previous.capturedAt in 0 until MAX_AGE_MS &&
                previous.dependencySignature == deps && previous.specs == specs) return
            saved.remove(storageKey)
            saved[storageKey] = Snapshot(entry.identity, specs, restorable, captured, revision = revision(key), dependencySignature = deps)
            while (saved.size > MAX_SECTIONS) saved.remove(saved.keys.first())
            changes.trySend(Unit)
        }
    }

    internal fun prefetched(key: String, rooted: Boolean): List<Tunable>? = synchronized(memoryLock) {
        prefetched[key]?.takeIf {
            it.rooted == rooted && SystemClock.elapsedRealtime() - it.at in 0 until PREFETCH_AGE_MS
        }?.items
    }

    /** Speculative rows fill a cold first frame only. The live cache keeps its original lifetime. */
    internal suspend fun prefetch(
        key: String, rooted: Boolean, allowed: () -> Boolean,
        build: suspend (List<TunableSpec>) -> List<Tunable>,
    ) {
        if (hasLiveSection(key, rooted) || prefetched(key, rooted) != null || !allowed()) return
        val expected = generation
        val identity = identity()
        val specs = if (allowed()) restore(key, rooted, identity, rebindsAdapters = false).orEmpty() else return
        if (!allowed()) return
        val items = build(specs)
        if (items.isEmpty() || !allowed()) return
        coroutineContext.ensureActive()
        synchronized(memoryLock) {
            if (generation != expected || hasLiveSection(key, rooted)) return
            prefetched.remove(key)
            prefetched[key] = Prefetch(items, SystemClock.elapsedRealtime(), rooted)
            if (prefetched.size > MAX_PREFETCHED) prefetched.remove(prefetched.keys.first())
        }
    }

    private fun hasLiveSection(key: String, rooted: Boolean) = live[key]?.rooted == rooted

    suspend fun preview(key: String, rooted: Boolean): List<Tunable> {
        val current = identity()
        val saved = snapshots.await()
        return snapshotsLock.withLock { saved[storageKey(key, rooted)] }
            ?.takeIf { it.identity == current && it.revision == revision(key) }?.specs.orEmpty().map {
                Tunable(it, null, null, it.staticChoices, Availability.REFRESHING)
            }
    }

    suspend fun restore(key: String, rooted: Boolean, identity: String, rebindsAdapters: Boolean,
        deps: Map<String, String?> = emptyMap(),
    ): List<TunableSpec>? {
        val signature = if (deps.isEmpty()) null else {
            if (!tracksDependencies(key)) return null
            dependencySignature(deps) ?: return null
        }
        val saved = snapshots.await()
        val now = System.currentTimeMillis()
        return snapshotsLock.withLock { saved[storageKey(key, rooted)] }
            ?.takeIf { it.identity == identity && it.revision == revision(key) && (it.restorable || rebindsAdapters) &&
                it.dependencySignature == signature && now - it.capturedAt in 0 until MAX_AGE_MS }?.specs
    }

    private fun tracksDependencies(key: String) = key.startsWith("iotun_") || key.startsWith("gov_")

    private fun dependencySignature(deps: Map<String, String?>): String? {
        if (deps.isEmpty() || deps.values.any { it.isNullOrBlank() }) return null
        val bytes = json.encodeToString<Map<String, String?>>(deps.toSortedMap()).encodeToByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    suspend fun <T : Any> provider(
        name: String, rooted: Boolean, serializer: KSerializer<T>, refresh: Boolean = false,
        discover: suspend () -> T?,
    ): T? {
        val identity = identity()
        val key = storageKey("provider:$name", rooted)
        val saved = snapshots.await()
        val now = System.currentTimeMillis()
        val previous = snapshotsLock.withLock { saved[key] }?.takeIf { it.identity == identity && it.revision == revision("provider:$name") }
        val stored = previous?.takeIf { now - it.capturedAt in 0 until MAX_AGE_MS }?.provider?.let {
            runCatching { json.decodeFromJsonElement(serializer, it) }.getOrNull()
        }
        if (!refresh && stored != null) return stored
        val value = discover()
        if (value == null) {
            if (refresh) snapshotsLock.withLock {
                if (saved.remove(key) != null) changes.trySend(Unit)
            }
            return null
        }
        val encoded = json.encodeToJsonElement(serializer, value)
        snapshotsLock.withLock {
            saved.remove(key)
            saved[key] = Snapshot(identity, restorable = false, capturedAt = now, provider = encoded, revision = revision("provider:$name"))
            while (saved.size > MAX_SECTIONS) saved.remove(saved.keys.first())
            changes.trySend(Unit)
        }
        return value
    }

    private fun Tunable.isSearchable(): Boolean =
        availability != Availability.UNREADABLE &&
            (availability != Availability.NEEDS_ROOT || raw != null)

    private fun Entry.hasSameSearchMetadata(other: Entry): Boolean =
        rooted == other.rooted && identity == other.identity && deps == other.deps &&
            items.size == other.items.size && items.indices.all {
                val before = items[it]
                val after = other.items[it]
                before.spec.id == after.spec.id && before.spec.path == after.spec.path &&
                    before.spec.label == after.spec.label && before.spec.group == after.spec.group &&
                    before.spec.note == after.spec.note && before.isSearchable() == after.isSearchable()
            }

    internal fun searchableLive(key: String, rooted: Boolean, identity: String): List<TunableSpec>? =
        live[key]?.takeIf { isKernelSearchSection(key) && it.rooted == rooted && it.identity == identity && it.checkedAt >= 0L }
            ?.items?.filter { it.isSearchable() }?.map { it.spec }

    internal suspend fun searchableSnapshots(rooted: Boolean, identity: String): Map<String, List<TunableSpec>> {
        val saved = snapshots.await()
        val prefix = if (rooted) "root:" else "public:"
        val now = System.currentTimeMillis()
        return snapshotsLock.withLock {
            saved.entries.mapNotNull { (storage, snapshot) ->
                val key = storage.removePrefix(prefix)
                if (key == storage || !isKernelSearchSection(key) || tracksDependencies(key) ||
                    snapshot.identity != identity || snapshot.revision != revision(key) ||
                    now - snapshot.capturedAt !in 0 until MAX_AGE_MS) null
                else key to snapshot.specs
            }.toMap()
        }
    }

    fun expire(key: String) {
        synchronized(memoryLock) {
            prefetched.remove(key)
            live.computeIfPresent(key) { _, entry -> entry.copy(checkedAt = -MAX_AGE_MS) }
        }
    }

    internal fun invalidateSearch(key: String) = searchChanged(key, invalidated = true)

    suspend fun invalidate(key: String) {
        synchronized(memoryLock) {
            prefetched.remove(key)
            live.remove(key)
        }
        val saved = snapshots.await()
        snapshotsLock.withLock {
            val publicRemoved = saved.remove(storageKey(key, false)) != null
            val rootRemoved = saved.remove(storageKey(key, true)) != null
            if (publicRemoved || rootRemoved) changes.trySend(Unit)
        }
        searchChanged(key, invalidated = true)
    }

    fun clear() = synchronized(memoryLock) {
        generation++
        live.clear()
        prefetched.clear()
        _searchChanges.value = emptyMap()
        _searchGeneration.value = generation
    }

    suspend fun modulesChanged() {
        identityLock.withLock { signature = null }
        clear()
    }

    private fun storageKey(key: String, rooted: Boolean) = if (rooted) "root:$key" else "public:$key"

    companion object {
        const val MAX_AGE_MS = 5 * 60_000L
        private const val MAX_PREFETCHED = 8
        private const val PREFETCH_AGE_MS = 2500L
        private const val MODULE_CHECK_MS = 15_000L
        private const val MAX_SECTIONS = 40
        private const val MAX_SPECS = 600
        private const val MAX_BYTES = 1_048_576
    }
}
