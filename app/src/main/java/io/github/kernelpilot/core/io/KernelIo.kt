package io.github.kernelpilot.core.io

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.ShellLane
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.SHELL_PRINT_LINE
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.kernel.NodePolicy
import io.github.kernelpilot.kernel.Sched
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

enum class ReadIssue { MISSING, PERMISSION, IO, INVALID, STUCK }

/** Outcome of a kernel write, after readback. */
sealed interface WriteOutcome {
    data class Applied(val effective: String?) : WriteOutcome
    /** The driver accepted a request. Its cached readback cannot verify the hardware state. */
    data class Requested(val requested: String, val readback: String?) : WriteOutcome
    /** The write succeeded but the kernel (or a vendor service) kept or substituted another value. */
    data class Overridden(val requested: String, val effective: String?) : WriteOutcome
    data class Failed(val reason: String, val exitCode: Int? = null) : WriteOutcome
    data object NoRoot : WriteOutcome
}

/**
 * All sysfs/procfs access goes through here.
 *
 * Without root, reads use plain file access. With root, unreadable nodes are read in one batched
 * root command. Inside [batch], every value and the
 * root write permission are memoised, so discovering a section and loading its values costs one
 * root round trip instead of one per directory and per pass. [prefix] maps kernel paths onto a
 * fixture tree in tests; production uses "".
 */
class KernelIo(
    val priv: Privileged,
    private val prefix: String = "",
    private val directReads: Boolean = true,
    val guard: NodeGuard = NodeGuard.InMemory(),
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val unverifiedTimeoutMs: Long = UNVERIFIED_TIMEOUT_MS,
    monitorExecutable: File? = null,
    private val gedExecutable: File? = null,
) {

    internal val hasGedHelper: Boolean get() = gedExecutable != null

    private val shellTextPaths = TEXT_READ_PATHS.joinToString("|") { "*MIRBSD*:${q(prefix)}$it" }

    private val settingsReader = monitorExecutable?.takeIf { prefix.isEmpty() }?.let { q(it.absolutePath) }
    private val nativeMonitor = monitorExecutable?.takeIf { prefix.isEmpty() }?.let {
        NativeMonitor(it, { priv.isRoot })
    }

    internal fun invalidateMonitoring() { nativeMonitor?.invalidate() }

    fun file(path: String) = File(prefix + path)

    /** Per-[batch] memo: path -> content (null = missing/unreadable) and glob listings. */
    private class Memo : AbstractCoroutineContextElement(Key) {
        val values = ConcurrentHashMap<String, Value>()
        val globs = ConcurrentHashMap<String, List<String>>()
        val globMatchers = ConcurrentHashMap<String, Regex>()
        companion object Key : CoroutineContext.Key<Memo>
    }
    /** [w] is root writability, null when the node was read without root. */
    private class Value(val v: String?, val w: Boolean? = null)

    private class Prefetch(val allowed: () -> Boolean) : AbstractCoroutineContextElement(Key) {
        var remaining = 40
        val values = HashMap<String, String?>()
        companion object Key : CoroutineContext.Key<Prefetch>
    }

    /**
     * Preview providers use only bounded public reads and local metadata. In particular, they
     * never borrow a monitor worker, start a root shell, or retry on a privileged path.
     */
    internal suspend fun <T> prefetch(allowed: () -> Boolean, block: suspend () -> T): T =
        withContext(Prefetch(allowed)) { block() }

    internal fun prefetchReadable(path: String): Boolean =
        !isGuarded(path) && monitorReadable(path) && NodePolicy.prefetchReadable(path)

    private suspend fun prefetchRead(paths: Collection<String>, preview: Prefetch): Map<String, String?> = buildMap {
        for (path in paths) {
            coroutineContext.ensureActive()
            if (!preview.allowed()) break
            if (path in preview.values) {
                put(path, preview.values[path].takeIf { prefetchReadable(path) })
                continue
            }
            if (preview.remaining == 0 || !prefetchReadable(path)) continue
            preview.remaining--
            val file = file(path)
            val canonical = runCatching { file.canonicalPath.removePrefix(prefix) }.getOrNull()
            val value = if (canonical != null && !isLink(path) &&
                NodePolicy.prefetchReadable(path, canonical) && monitorReadable(canonical) &&
                file.isFile && file.canRead()
            ) directRead(path, bounded = true, trackFailures = false)?.trim() else null
            preview.values[path] = value
            put(path, value)
        }
    }

    /** Runs [block] with read memoisation; nested calls share the outer memo. */
    suspend fun <T> batch(block: suspend () -> T): T =
        if (coroutineContext[Memo] != null) block() else withContext(Memo()) { block() }

    /** Runs [block] with a new, empty memo, for code that must see values changed after an outer [batch] started. */
    suspend fun <T> fresh(block: suspend () -> T): T = withContext(Memo()) { block() }

    /**
     * Paths whose plain read failed recently. Without this, a non-root app retries SELinux-denied
     * nodes (/proc/stat, zram sysfs ...) on every tick and floods the audit log. Entries expire so
     * hotplugged or late-appearing nodes are picked up again.
     */
    private data class Failure(val at: Long, val issue: ReadIssue)
    private val failedDirect = ConcurrentHashMap<String, Failure>()
    private val manualRead = Mutex()
    private val recovered = ConcurrentHashMap.newKeySet<String>()
    private val interrupted = ConcurrentHashMap.newKeySet<String>()

    private fun mayRevalidate(path: String): Boolean =
        (trustedNamespace(path) || Sched.isWaltParameter(path)) && NodePolicy.access(path) == NodePolicy.Access.READ &&
            guard.quarantineReason(path)?.let { it == "Read did not return" || legacyBatchTimeout.matches(it) } == true

    private fun isGuarded(path: String) =
        path.startsWith("/proc/") && !trustedNamespace(path) ||
            path.startsWith("/sys/kernel/") || path.startsWith("/sys/module/") ||
            path.startsWith("/sys/devices/system/cpu/sched_ctl/") || path.startsWith("/sys/devices/system/cpu/eas/")

    private fun now() = System.nanoTime() / 1_000_000

    internal fun readIssue(path: String): ReadIssue? =
        if (guard.quarantined(path)) ReadIssue.STUCK else failedDirect[path]?.issue

    private fun directRead(path: String, bounded: Boolean = false, trackFailures: Boolean = true): String? {
        if (!directReads) return null
        val now = now()
        // Dashboard retries /proc/version during boot and stops after the first successful read.
        if (path != "/proc/version") {
            failedDirect[path]?.let { if (now - it.at < RETRY_MS) return null }
        }
        return try {
            val f = file(path)
            if (f.isDirectory) return null
            val value = if (bounded) f.bufferedReader().use { reader ->
                val buffer = CharArray(TUNABLE_LIMIT + 1)
                var size = 0
                while (size < buffer.size) {
                    val count = reader.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size <= TUNABLE_LIMIT) String(buffer, 0, size) else null
            } else f.readText()
            value.also { if (trackFailures) failedDirect.remove(path) }
        } catch (e: IOException) {
            val message = e.message.orEmpty().lowercase(Locale.ROOT)
            val issue = when {
                "permission denied" in message || "operation not permitted" in message -> ReadIssue.PERMISSION
                "no such file" in message || "not a directory" in message -> ReadIssue.MISSING
                else -> ReadIssue.IO
            }
            if (trackFailures) failedDirect[path] = Failure(now, issue)
            null
        } catch (_: SecurityException) {
            if (trackFailures) failedDirect[path] = Failure(now, ReadIssue.PERMISSION)
            null
        }
    }

    suspend fun read(path: String): String? = readMany(listOf(path))[path]

    /**
     * Recurring values need neither writable flags nor discovery metadata. Only this entry point
     * admits native reads. The ordinary reader still owns guarded nodes and fallback.
     */
    internal suspend fun readMonitoring(paths: Collection<String>): Map<String, String?> {
        val worker = nativeMonitor
        if (worker == null || !priv.isRoot || coroutineContext[Memo] != null) return readMany(paths)
        return withContext(Dispatchers.IO) {
            val result = LinkedHashMap<String, String?>(paths.size)
            val native = ArrayList<String>(paths.size)
            val shell = LinkedHashSet<String>()
            for (path in paths) {
                if (path in result) continue
                result[path] = null
                if (!monitorReadable(path)) continue
                if (isGuarded(path) || (!path.startsWith("/sys/") && !path.startsWith("/proc/"))) {
                    shell += path
                    continue
                }
                val direct = directRead(path)
                if (direct == null) native += path else result[path] = direct.trim()
            }
            for (batch in native.chunked(NativeMonitor.MAX_PATHS)) {
                val read = worker.read(batch, readTimeoutMs, ::monitorReadable) { path, idleMs ->
                    if (idleMs >= minOf(unverifiedTimeoutMs, readTimeoutMs * 3 / 4)) {
                        guard.quarantine(listOf(path), "Kernel read timed out")
                    } else {
                        interrupted += path
                    }
                }
                if (read == null) shell += batch else {
                    result.putAll(read.values)
                    shell += read.fallback
                }
            }
            if (shell.isNotEmpty()) result.putAll(readMany(shell))
            result
        }
    }

    internal fun monitoringBatchable(path: String): Boolean = !isGuarded(path)

    private fun monitorReadable(path: String): Boolean =
        path != NodePolicy.KCOMPRESSD && !guard.quarantined(path) && path !in interrupted

    /** Reads many nodes; values are trimmed. Missing or unreadable nodes map to null. */
    suspend fun readMany(paths: Collection<String>, bounded: Boolean = false,
        classified: Boolean = false): Map<String, String?> = withContext(Dispatchers.IO) {
        coroutineContext[Prefetch]?.let { return@withContext prefetchRead(paths, it) }
        val memo = coroutineContext[Memo]
        val result = LinkedHashMap<String, String?>(paths.size)
        val needRoot = ArrayList<String>()
        val revalidate = LinkedHashSet<String>()
        for (p in paths) {
            if (p == NodePolicy.KCOMPRESSD || Sched.isBlockedParameter(p)) { result[p] = null; continue }
            if (guard.quarantined(p)) {
                result[p] = null
                if (classified && priv.isRoot && mayRevalidate(p) && p !in recovered) revalidate += p
                continue
            }
            if (p in interrupted) { result[p] = null; continue }
            memo?.values?.get(p)?.let { result[p] = it.v; continue }
            // A glob read in this batch listed every existing match, so a matching path it did not return does not exist.
            if (memo != null && memo.globMatchers.values.any { it.matches(p) }) { result[p] = null; continue }
            // Under root, a batch reads everything in one round trip and also learns writability.
            val v = if ((memo != null || classified) && priv.isRoot) null else if (classified && isLink(p)) null else directRead(p, bounded)
            if (v != null) { result[p] = v.trim(); memo?.values?.put(p, Value(v.trim())) } else { result[p] = null; needRoot += p }
        }
        if (priv.isRoot) {
            val (guarded, ordinary) = needRoot.distinct().partition { path ->
                classified && isGuarded(path) && NodePolicy.access(path) == NodePolicy.Access.READ
            }
            val values = HashMap<String, Pair<Boolean, String?>>()
            val pending = ordinary.toMutableList()
            repeat(2) {
                if (pending.isEmpty()) return@repeat
                val batch = readPaths(pending, bounded, classified)
                values.putAll(batch.records)
                if (batch.complete) pending.forEach { values.putIfAbsent(it, false to null) }
                val index = pending.indexOf(batch.interruptedPath ?: batch.lastCompletedPath)
                if (batch.timedOut && index >= 0) pending.subList(0, index + 1).clear() else pending.clear()
            }
            for (path in guarded) {
                val batch = rootRead(q(prefix + path), bounded = bounded, rejectLinks = true, journalPath = path)
                values.putAll(batch.records)
                if (batch.complete) values.putIfAbsent(path, false to null)
            }
            for (path in revalidate) {
                if (!recovered.add(path)) continue
                val raw = readUnverified(path).first ?: continue
                values[path] = (path in rootWritable(listOf(path))) to raw
            }
            for ((path, value) in values) {
                result[path] = value.second
                memo?.values?.put(path, Value(value.second, value.first))
            }
        } else if (memo != null) needRoot.forEach { memo.values[it] = Value(null) }
        result
    }

    /**
     * Regular files matching glob patterns with their contents, e.g. "/proc/sys/vm/*",
     * "/proc/sys/kernel/sched_*" or "/sys/devices/system/cpu/cpufreq/policy*/*" ('*' never
     * crosses '/'). One root round trip for all patterns; without root, plain listing and reads.
     */
    suspend fun readGlob(
        patterns: List<String>,
        exclude: Set<String> = emptySet(),
        bounded: Boolean = false,
        singleLine: Boolean = false,
    ): Map<String, String?> = withContext(Dispatchers.IO) {
        check(coroutineContext[Prefetch] == null)
        val memo = coroutineContext[Memo]
        val out = LinkedHashMap<String, String?>()
        val todo = ArrayList<String>()
        for (p in patterns) {
            val known = memo?.globs?.get(p)
            if (known != null) known.forEach { out[it] = memo.values[it]?.v } else todo += p
        }
        if (todo.isEmpty()) return@withContext out
        if (priv.isRoot) {
            val args = globOperands(todo)
            val quarantined = guard.quarantinedPaths().filter { path -> todo.any { globRegex(it).matches(path) } }
            val batch = rootRead(args, exclude, bounded, singleLine,
                skipPaths = quarantined + interrupted + NodePolicy.KCOMPRESSD)
            val got = batch.records
            for (p in todo) {
                val rx = globRegex(p)
                val matched = got.keys.filter { rx.matches(it) && !guard.quarantined(it) }.sorted()
                matched.forEach { out[it] = got[it]!!.second; memo?.values?.put(it, Value(got[it]!!.second, got[it]!!.first)) }
                if (batch.complete) {
                    memo?.globs?.put(p, matched)
                    memo?.globMatchers?.put(p, rx)
                }
            }
        } else {
            for (p in todo) {
                val files = directGlob(p, exclude).filterNot { it == NodePolicy.KCOMPRESSD || guard.quarantined(it) }
                val v = if (bounded) files.associateWith { path ->
                    val value = directRead(path, bounded = true)?.trim()
                    memo?.values?.put(path, Value(value))
                    value
                } else readMany(files)
                out.putAll(v)
                memo?.globs?.put(p, v.keys.toList())
                memo?.globMatchers?.put(p, globRegex(p))
            }
        }
        out
    }

    /** A regular kernel file found by [scan]: its path and the access root has, from metadata only. */
    data class Node(val path: String, val readable: Boolean, val writable: Boolean)

    /**
     * Lists regular files matching [patterns] using metadata (stat and access checks) only, so no
     * read handler runs. At most [limit] entries are returned; the scan never follows directories,
     * so symlink loops cannot make it recurse. Without root, plain listing is used.
     */
    suspend fun scan(patterns: List<String>, exclude: Set<String> = emptySet(), limit: Int = SCAN_LIMIT): List<Node> = withContext(Dispatchers.IO) {
        if (patterns.isEmpty()) return@withContext emptyList()
        val preview = coroutineContext[Prefetch]
        if (preview != null && !preview.allowed()) return@withContext emptyList()
        val max = if (preview == null) limit else minOf(limit, 48)
        if (preview != null || !priv.isRoot) {
            val paths = LinkedHashSet<String>()
            for (pattern in patterns) {
                val remaining = if (preview == null) limit else max - paths.size
                paths += directGlob(pattern, exclude, requireReadable = false, limit = remaining).filterNot(::isLink)
                if (paths.size >= max || preview?.allowed() == false) break
            }
            return@withContext paths.take(max).map { Node(it, file(it).canRead(), false) }
        }
        val r = priv.run("$SHELL_PRINT_LINE n=0; for f in ${globOperands(patterns)}; do [ -f \"${'$'}f\" ] && [ ! -L \"${'$'}f\" ] || continue; " +
            "n=${'$'}((n+1)); [ ${'$'}n -gt $limit ] && break; a=-; [ -r \"${'$'}f\" ] && a=r; [ -w \"${'$'}f\" ] && a=${'$'}{a}w; " +
            "kp_line \"${'$'}a\t${'$'}f\"; done; true")
        if (r.code < 0) return@withContext emptyList()
        r.out.mapNotNull { line ->
            val access = line.substringBefore('\t', ""); val path = line.substringAfter('\t', "").removePrefix(prefix)
            if (path.isEmpty() || path.substringAfterLast('/') in exclude) null
            else Node(path, 'r' in access, 'w' in access)
        }.distinctBy { it.path }
    }

    private suspend fun directGlob(pattern: String, exclude: Set<String>, requireReadable: Boolean = true, limit: Int = Int.MAX_VALUE): List<String> {
        val (fixed, rest) = splitGlob(pattern)
        var paths = listOf(fixed)
        for (part in rest.split('/')) {
            val rx = globRegex(part)
            val next = ArrayList<String>()
            for (dir in paths) {
                if ('*' in part) {
                    list(dir).asSequence().filter(rx::matches).take(limit - next.size).forEach { next += "$dir/$it" }
                } else next += "$dir/$part"
                if (next.size >= limit) break
            }
            paths = next
        }
        return paths.filter { it.substringAfterLast('/') !in exclude && file(it).isFile && (!requireReadable || file(it).canRead()) }.sorted()
    }

    private fun isLink(path: String): Boolean = runCatching {
        val f = file(path)
        val leaf = File(f.parentFile?.canonicalFile, f.name)
        leaf.canonicalFile != leaf
    }.getOrDefault(true)

    private fun globOperands(patterns: List<String>): String = patterns.joinToString(" ") { p ->
        val (fixed, rest) = splitGlob(p)
        require(rest.matches(GLOB)) { "Unsupported glob $p" }
        q(prefix + fixed) + "/" + rest
    }

    /** "/a/b/c*\/d" -> ("/a/b", "c*\/d"): the longest directory prefix without wildcards, and the rest. */
    private fun splitGlob(p: String): Pair<String, String> {
        val star = p.indexOf('*').let { if (it < 0) p.length else it }
        val cut = p.lastIndexOf('/', star - 1).coerceAtLeast(0)
        return p.substring(0, cut) to p.substring(cut + 1)
    }

    /**
     * One root command reading every operand (quoted paths or glob words); each record also says
     * whether root may write the node. On mksh, known text nodes can be read in blocks by
     * its builtin. Other interfaces use streaming readers to preserve the bytes including NULs.
     */
    private data class BatchRead(val records: Map<String, Pair<Boolean, String?>>, val complete: Boolean,
        val timedOut: Boolean = false, val interruptedPath: String? = null, val lastCompletedPath: String? = null)

    /** Avoid a process per attribute when discovering a menu. Guarded probes stay one per journal entry. */
    private suspend fun readPaths(paths: List<String>, bounded: Boolean, rejectLinks: Boolean): BatchRead {
        val operands = paths.joinToString(" ") { q(prefix + it) }
        if (coroutineContext[ShellLane]?.lane != Lane.DISCOVERY)
            return rootRead(operands, bounded = bounded, rejectLinks = rejectLinks)
        // The block scheduler ABI is a single line. Use the same builtin as Block.schedulerValues.
        if (paths.all { it.startsWith("/sys/block/") && it.endsWith("/queue/scheduler") }) {
            return rootRead(operands, bounded = bounded, singleLine = true, rejectLinks = rejectLinks)
        }
        if (settingsReader != null && paths.size > 1 && operands.length < 32_768 &&
            paths.all { it.startsWith("/sys/") || it.startsWith("/proc/") || it.startsWith("/dev/") }) {
            val command = "$settingsReader --settings " + (if (bounded) "1 " else "0 ") +
                (if (rejectLinks) "1 " else "0 ") + operands
            val result = priv.run(command, timeoutMs = readTimeoutMs)
            // Only fall back on launch failure. Never retry a partially executed or timed-out read.
            if (result.code <= 0 || result.out.isNotEmpty()) return decodeBatch(result, bounded)
        }
        return rootRead(operands, bounded = bounded, rejectLinks = rejectLinks)
    }

    private suspend fun rootRead(
        operands: String, exclude: Set<String> = emptySet(), bounded: Boolean = false, singleLine: Boolean = false,
        rejectLinks: Boolean = false, skipPaths: List<String> = emptyList(), journalPath: String? = null,
    ): BatchRead {
        val names = exclude.joinToString("|", transform = ::q)
        val skip = if (names.isEmpty()) "" else "case \"\${f##*/}\" in $names) continue;; esac; "
        val refused = skipPaths.joinToString("|") { q(prefix + it) }
        val skipPath = if (refused.isEmpty()) "" else "case \"\$f\" in $refused) continue;; esac; "
        val read = if (singleLine) {
            """value=; { IFS= read -r value < "${'$'}f" || [ -n "${'$'}value" ]; } && kp_line "${'$'}value" """
        } else {
            val limit = if (bounded) TUNABLE_LIMIT + 1 else -1
            val external = if (bounded) """head -c $limit "${'$'}f" """ else """cat "${'$'}f" """
            // The streaming readers stay in use for unknown, vendor and binary nodes.
            """case "${'$'}{KSH_VERSION-}:${'$'}f" in
                $shellTextPaths) kp_text $limit "${'$'}f";;
                *) $external;;
                esac"""
        }
        // Flush the header before opening the node. A timed-out read still identifies the path.
        val linkCheck = if (rejectLinks) "[ ! -L \"\$f\" ] || continue; " else ""
        val script = "$SHELL_PRINT_LINE$SHELL_TEXT for f in $operands; do [ -f \"\$f\" ] || continue; $linkCheck$skipPath$skip" +
            "a=R; [ -w \"\$f\" ] && a=W; kp_line \"\u001E\$f\u001F\$a\u001F\"; " +
            "if [ -r \"\$f\" ]; then $read || kp_line '\u0015'; else kp_line '\u0015'; fi; " +
            "kp_line \"\n\u001D\"; done 2>/dev/null; true"
        if (journalPath == null) return decodeBatch(priv.run(script, timeoutMs = readTimeoutMs), bounded)
        var batch: BatchRead? = null
        val result = priv.runGuarded(script, readTimeoutMs, dedicated = false) { execute ->
            guard.journaled(listOf(journalPath)) { execute().also { batch = decodeBatch(it, bounded) } }
        }
        return batch ?: decodeBatch(result, bounded)
    }

    private fun decodeBatch(r: ShellResult, bounded: Boolean): BatchRead {
        val output = r.text
        val lastHeader = output.lastIndexOf('\u001E')
        val lastEnd = output.lastIndexOf('\u001D')
        val unfinished = lastHeader >= 0 && lastHeader > lastEnd
        val path = if (unfinished) output.substring(lastHeader + 1).substringBefore('\u001F', "").removePrefix(prefix)
            .ifEmpty { null } else null
        if (path != null && r.code == ShellResult.TIMEOUT) {
            val minimum = minOf(unverifiedTimeoutMs, readTimeoutMs * 3 / 4)
            if ((r.outputIdleMs ?: 0L) >= minimum) {
                guard.quarantine(listOf(path), "Kernel read timed out")
            } else {
                // A late record may have had little of the batch's deadline left. Don't
                // stack another automatic read on top of a possibly unfinished kernel call.
                interrupted += path
            }
        }
        val parsed = parseRecords(if (unfinished) output.substring(0, lastHeader) else output, prefix)
        val records = if (bounded) parsed.mapValues { (_, record) ->
            if ((record.second?.length ?: 0) > TUNABLE_LIMIT) record.first to null else record
        } else parsed
        val lastCompleted = if (lastEnd >= 0) output.substring(0, lastEnd)
            .substringAfterLast('\u001E', "").substringBefore('\u001F', "").removePrefix(prefix).ifEmpty { null } else null
        return BatchRead(records, r.ok && !unfinished, r.code == ShellResult.TIMEOUT, path, lastCompleted)
    }

    suspend fun readUnverified(path: String): Pair<String?, ReadIssue?> =
        readManual(path).let { it.value to it.issue }

    internal data class ManualRead(val value: String? = null, val issue: ReadIssue? = null, val writable: Boolean = false)

    /** One bounded read per journal entry. Only the custom list has its own reusable, isolated shell. */
    internal suspend fun readManual(path: String, checkMode: Boolean = false): ManualRead = withContext(Dispatchers.IO) {
        if (NodePolicy.access(path) == NodePolicy.Access.NEVER) return@withContext ManualRead(issue = ReadIssue.INVALID)
        if (!priv.isRoot) return@withContext ManualRead(issue = ReadIssue.PERMISSION)
        if (!manualRead.tryLock()) return@withContext ManualRead(issue = ReadIssue.IO)
        var writable = false
        val r = try {
            val operand = q(prefix + path)
            val marker = "\u001E"
            val mode = if (checkMode) """if [ -w $operand ]; then stat -c '%a' $operand || echo -; else echo -; fi; """ else ""
            val script = "[ -f $operand ] && [ ! -L $operand ] && { $mode" +
                "printf '%s\\n' '$marker' && head -c ${TUNABLE_LIMIT + 1} $operand; }"
            val privateWorker = coroutineContext[ShellLane]?.lane == Lane.CUSTOM
            priv.runGuarded(script, unverifiedTimeoutMs, dedicated = !privateWorker) { execute ->
                guard.journaled(listOf(path)) {
                    val result = execute()
                    val markerIndex = if (checkMode) 1 else 0
                    val started = result.out.getOrNull(markerIndex) == marker
                    if (started && checkMode) writable = hasWriteBits(result.out.first())
                    if (result.code == ShellResult.TIMEOUT && started) guard.quarantine(listOf(path), "Kernel read timed out")
                    if (result.ok && started) {
                        guard.release(path)
                        interrupted.remove(path)
                    }
                    when {
                        started -> result.copy(out = result.out.drop(markerIndex + 1))
                        result.code == ShellResult.TIMEOUT -> result.copy(code = ShellResult.BUSY)
                        result.ok -> result.copy(code = ShellResult.SHELL_EXIT)
                        else -> result
                    }
                }
            }
        } catch (_: IOException) {
            return@withContext ManualRead(issue = ReadIssue.IO)
        } finally {
            manualRead.unlock()
        }
        when {
            r.code == ShellResult.TIMEOUT -> ManualRead(issue = ReadIssue.STUCK)
            !r.ok -> ManualRead(issue = if (r.error.contains("denied", true)) ReadIssue.PERMISSION else ReadIssue.IO)
            r.text.length > TUNABLE_LIMIT -> ManualRead(issue = ReadIssue.INVALID)
            else -> ManualRead(r.text.trim(), writable = writable)
        }
    }

    /**
     * Paths root can write. Inside a [batch] this is free for nodes already read; other nodes
     * take one round trip.
     */
    suspend fun writable(paths: Collection<String>): Set<String> {
        if (paths.isEmpty() || !priv.isRoot) return emptySet()
        val memo = coroutineContext[Memo]
        if (memo != null) {
            val unknown = paths.filter { !memo.values.containsKey(it) }
            val direct = paths.filter { memo.values[it]?.let { v -> v.w == null && v.v != null } == true }
            val known = paths.filterTo(HashSet()) { memo.values[it]?.w == true }
            val unchecked = unknown + direct
            return if (unchecked.isEmpty()) known else known + rootWritable(unchecked)
        }
        return rootWritable(paths.toList())
    }

    private suspend fun rootWritable(paths: List<String>): Set<String> {
        val out = HashSet<String>()
        paths.chunked(400).forEach { chunk ->
            val script = "for f in ${chunk.joinToString(" ") { q(prefix + it) }}; do [ -w \"\$f\" ] && echo \"\$f\"; done; true"
            priv.run(script).out.forEach { out += it.removePrefix(prefix) }
        }
        return out
    }

    private fun hasWriteBits(mode: String) = (mode.trim().toIntOrNull(8) ?: 0) and 0b010_010_010 != 0

    /** A root access check can succeed on an attribute with no write method or write mode. */
    internal suspend fun writableFile(path: String): Boolean {
        val operand = q(file(path).path)
        val mode = priv.run("[ ! -L $operand ] && [ -f $operand ] && [ -w $operand ] && stat -L -c '%a' $operand")
            .takeIf { it.ok }?.text ?: return false
        return hasWriteBits(mode)
    }

    /** Lists a directory's entry names (not paths). Empty when missing. */
    suspend fun list(dir: String): List<String> = withContext(Dispatchers.IO) {
        val now = now()
        val recentlyFailed = !directReads || failedDirect[dir]?.let { now - it.at < RETRY_MS } == true
        if (!recentlyFailed) {
            file(dir).list()?.sorted()?.let { failedDirect.remove(dir); return@withContext it }
            failedDirect[dir] = Failure(now, ReadIssue.IO)
        }
        if (!priv.isRoot) return@withContext emptyList()
        val r = priv.run("ls -1 ${q(prefix + dir)} 2>/dev/null")
        if (r.ok) r.out.filter { it.isNotBlank() }.sorted() else emptyList()
    }

    suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        coroutineContext[Memo]?.values?.get(path)?.let { if (it.v != null) return@withContext true }
        if (file(path).exists()) return@withContext true
        priv.isRoot && priv.run("[ -e ${q(prefix + path)} ]").ok
    }

    internal suspend fun canonicalPaths(paths: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        fun logicalPath(path: String): String? =
            path.takeIf { prefix.isEmpty() || it.startsWith("$prefix/") }?.removePrefix(prefix)

        val resolved = paths.mapNotNull { path ->
            val entry = file(path)
            runCatching { entry.canonicalPath }.getOrNull()?.takeIf { entry.exists() }
                ?.let(::logicalPath)?.let { path to it }
        }.toMap()
        val unresolved = paths.filterNot { it in resolved }
        if (unresolved.isEmpty() || !priv.isRoot) return@withContext resolved
        val operands = unresolved.joinToString(" ") { q(file(it).path) }
        val script = """
            for f in $operands; do
                dest=$(readlink -f "${'$'}f") || continue
                printf '%s\t%s\n' "${'$'}f" "${'$'}dest"
            done
        """.trimIndent()
        resolved + priv.run(script).out.mapNotNull { line ->
            val path = line.substringBefore('\t').removePrefix(prefix)
            line.substringAfter('\t', "").takeIf { it.isNotBlank() }?.let(::logicalPath)?.let { path to it }
        }
    }

    internal suspend fun deviceTreeCompatible(path: String): Set<String> = withContext(Dispatchers.IO) {
        val raw = runCatching { file(path).readText() }.getOrNull()
        if (raw != null) return@withContext raw.split('\u0000').filter { it.isNotBlank() }.toSet()
        if (!priv.isRoot) return@withContext emptySet()
        priv.run("tr '\\000' '\\n' < ${q(file(path).path)}").takeIf { it.ok }?.out.orEmpty().toSet()
    }

    /** A single big-endian cell in an Open Firmware device-tree property. */
    internal suspend fun deviceTreeU32(path: String): Long? = withContext(Dispatchers.IO) {
        runCatching {
            java.io.DataInputStream(file(path).inputStream()).use { it.readInt().toLong() and 0xffff_ffffL }
        }.getOrNull() ?: if (priv.isRoot) {
            priv.run("od -An -v -N4 -tx1 ${q(file(path).path)}").takeIf { it.ok }?.text
                ?.filterNot(Char::isWhitespace)?.takeIf { it.length == 8 }?.toLongOrNull(16)
        } else null
    }

    /** Writes [value] as root, then reads it back. [normalize] maps raw readback to the comparable form. */
    suspend fun write(path: String, value: String, manualReadback: Boolean = false,
        normalize: (String) -> String = { it.trim() }): WriteOutcome {
        if (Sched.isBlockedParameter(path)) return WriteOutcome.Failed("Scheduler parameter is disabled")
        return writeAndRead(path, value, manualReadback, normalize, writeScript(path, value))
    }

    /** Verifies a write through a separate request getter, in the caller's input units. */
    internal suspend fun writeVerified(path: String, value: String, readback: suspend () -> String?): WriteOutcome {
        writeError(value, writeScript(path, value))?.let { return it }
        val actual = fresh { readback() }
            ?: return WriteOutcome.Failed("Kernel did not provide a verifiable value")
        return if (actual == value) WriteOutcome.Applied(actual) else WriteOutcome.Overridden(value, actual)
    }

    private fun writeScript(path: String, value: String) =
        "printf '%s\\n' ${q(value)} > ${q(prefix + path)}"

    /** Reports shell open and driver write errors separately, without changing procfs permissions. */
    internal suspend fun writeEemOffset(path: String, value: String, parse: (String) -> String?): WriteOutcome {
        require(Eem.isOffsetPath(path))
        val script = """
            (
                node=${q(prefix + path)}
                if [ ! -f "${'$'}node" ] || [ -L "${'$'}node" ]; then
                    printf '%s\n' 'EEM offset node is absent or invalid' >&2
                    exit 1
                fi
                opened=0
                if { opened=1; printf '%s\n' ${q(value)} >&3; } 3>"${'$'}node"; then
                    exit 0
                else
                    status=${'$'}?
                fi
                if [ "${'$'}opened" = 0 ]; then
                    printf '%s\n' 'Could not open the EEM offset for writing' >&2
                else
                    printf '%s\n' 'The kernel rejected the EEM offset write' >&2
                fi
                exit "${'$'}status"
            )
        """.trimIndent()
        writeError(value, script)?.let { return it }
        val readback = fresh { readMany(listOf(path), bounded = true, classified = true)[path] }
        return WriteOutcome.Requested(value, readback?.let(parse))
    }

    /**
     * Sets the independent GED bottom-frequency floor via /proc/ged ioctl
     * (`GED_BRIDGE_COMMAND_BOOST_GPU_FREQ`), leaving `custom_boost_gpu_freq` to vendor services.
     */
    internal suspend fun writeGedBottomFloor(
        level: Int, expected: String, readback: suspend () -> String?,
    ): WriteOutcome {
        require(level >= 0) { "GED bottom-floor level must be non-negative" }
        val helper = gedExecutable ?: return WriteOutcome.Failed("GED bridge helper is unavailable")
        writeError(expected, "${q(helper.absolutePath)} boost-gpu-freq $level")?.let { return it }
        val actual = fresh { readback() }
            ?: return WriteOutcome.Failed("Kernel did not provide a verifiable value")
        return if (actual == expected) WriteOutcome.Applied(actual) else WriteOutcome.Overridden(expected, actual)
    }

    internal suspend fun writeCpuOnline(cpu: Int, value: String): WriteOutcome {
        require(cpu >= 0 && value in setOf("0", "1"))
        val result = writeWithModeFallback(Cpu.onlinePath(cpu), value)
        return if (result is WriteOutcome.Applied && result.effective == null)
            WriteOutcome.Failed("Could not verify CPU online state") else result
    }

    /** GED has a store handler even when another tuner removed all the write bits. */
    internal suspend fun writeGedFloorIndex(value: String): WriteOutcome {
        require(value.toIntOrNull()?.let { it >= 0 } == true)
        return writeWithModeFallback("/sys/kernel/ged/hal/custom_boost_gpu_freq", value)
    }

    /** Only for known sysfs store handlers. Kernfs can reject even root when all write bits are gone. */
    private suspend fun writeWithModeFallback(path: String, value: String): WriteOutcome {
        val script = """
            (
                node=${q(prefix + path)}
                opened=0
                if { opened=1; printf '%s\n' ${q(value)} >&3; } 3>"${'$'}node"; then
                    exit 0
                else
                    status=${'$'}?
                fi
                # A store-handler error must never be retried as a permissions problem.
                [ "${'$'}opened" = 0 ] && [ -f "${'$'}node" ] && [ ! -L "${'$'}node" ] || exit "${'$'}status"
                info=${'$'}(stat -c '%a:%u' "${'$'}node") || exit "${'$'}status"
                case "${'$'}info" in
                    400:0|440:0|444:0) mode=${'$'}{info%:*} ;;
                    *) exit "${'$'}status" ;;
                esac
                restore() {
                    if chmod "${'$'}mode" "${'$'}node"; then
                        trap - EXIT HUP INT TERM
                    else
                        printf '%s\n' 'Could not restore the original sysfs permissions' >&2
                        return 1
                    fi
                }
                trap 'restore' EXIT
                trap 'exit 1' HUP INT TERM
                chmod u+w "${'$'}node" || exit 1
                # Restore while holding the open descriptor, before entering the driver store.
                { restore && printf '%s\n' ${q(value)} >&3; } 3>"${'$'}node"
            )
        """.trimIndent()
        return writeAndRead(path, value, false, String::trim, script)
    }

    // Probe and write with the same checks. Only the known kernel attribute may
    // use the temporary mode change, and the probe never changes permissions.
    private fun thermalSelectorAccess() = """
        node=${q(prefix + XIAOMI_THERMAL_SELECTOR)}
        [ -f "${'$'}node" ] && [ ! -L "${'$'}node" ] || exit 1
        info=${'$'}(stat -L -c '%a:%u' "${'$'}node") || exit 1
        mode=${'$'}{info%%:*}
        case "${'$'}info" in
            4[04][04]:0|4[04][04]:1000)
                if [ "${'$'}(readlink -f "${'$'}node")" != ${q(prefix + "/sys/devices/virtual/thermal/thermal_message/sconfig")} ]; then
                    echo 'Permission denied: could not verify the Xiaomi thermal selector' >&2
                    exit 1
                fi
                adjust=1 ;;
            *)
                # Check the octal mode digits directly, including on shells that
                # interpret a leading zero as decimal in arithmetic expressions.
                case "${'$'}mode" in
                    *[2367]??|*[2367]?|*[2367]) [ -w "${'$'}node" ] || exit 1 ;;
                    *) exit 1 ;;
                esac
                adjust=0 ;;
        esac
    """.trimIndent()

    internal suspend fun isXiaomiThermalProfileWritable(): Boolean =
        priv.isRoot && priv.run("(\n${thermalSelectorAccess()}\n)").ok

    /** Selects a Xiaomi stock thermal profile through its kernel driver. */
    internal suspend fun writeXiaomiThermalProfile(value: String): WriteOutcome {
        val profileId = requireNotNull(value.toIntOrNull()?.takeIf { it >= -1 }).toString()
        val script = """
            (
                ${thermalSelectorAccess()}
                if [ "${'$'}adjust" = 0 ]; then
                    printf '%s\n' ${q(profileId)} >"${'$'}node"
                    exit ${'$'}?
                fi
                restore() {
                    if chmod "${'$'}mode" "${'$'}node"; then
                        trap - EXIT HUP INT TERM
                    else
                        echo 'Could not restore the original thermal selector permissions' >&2
                        return 1
                    fi
                }
                trap 'restore' EXIT
                trap 'exit 1' HUP INT TERM
                chmod u+w "${'$'}node" || exit 1
                # Kernfs checks the write bits when opening the attribute.
                { restore && printf '%s\n' ${q(profileId)} >&3; } 3>"${'$'}node"
            )
        """.trimIndent()
        return writeAndRead(XIAOMI_THERMAL_SELECTOR, profileId, false, String::trim, script)
    }

    private suspend fun writeAndRead(path: String, value: String, manualReadback: Boolean,
        normalize: (String) -> String, script: String): WriteOutcome {
        writeError(value, script)?.let { return it }
        // Read back with a fresh memo: the value just changed.
        val raw = if (manualReadback) readUnverified(path).first else fresh { read(path) }
        val back = raw?.let(normalize)
        return if (back == null || back == normalize(value)) WriteOutcome.Applied(back) else WriteOutcome.Overridden(value, back)
    }

    private suspend fun writeError(value: String, script: String): WriteOutcome? {
        require(!value.contains('\n') && !value.contains('\u0000')) { "Multi-line values are not allowed" }
        if (!priv.ensure()) return WriteOutcome.NoRoot
        val r = onLane(Lane.INTERACTIVE) { priv.run(script) }
        if (r.code == ShellResult.NO_ROOT) return WriteOutcome.NoRoot
        return if (r.ok) null else WriteOutcome.Failed(r.error, r.code)
    }

    companion object {
        internal const val XIAOMI_THERMAL_SELECTOR = "/sys/class/thermal/thermal_message/sconfig"

        const val RETRY_MS = 60_000L
        const val READ_TIMEOUT_MS = 15_000L
        const val UNVERIFIED_TIMEOUT_MS = 5_000L
        const val SCAN_LIMIT = 2000

        /** Standard kernel interfaces whose read handlers only format a value (sysctl, cpufreq, block, cgroup). */
        fun trustedNamespace(path: String): Boolean =
            listOf("/proc/sys/kernel/", "/proc/sys/vm/", "/proc/sys/net/", "/proc/sys/fs/", "/proc/sys/walt/").any(path::startsWith) ||
            path.startsWith("/sys/devices/system/cpu/") && ("/cpufreq/" in path || path.endsWith("/online") || path == "/sys/devices/system/cpu/possible") ||
            path.startsWith("/sys/block/") || path.startsWith("/dev/cpuset/") || path.startsWith("/dev/stune/") ||
            path.startsWith("/dev/cpuctl/") || path.startsWith("/sys/fs/cgroup/") ||
            path == "/proc/stat" || path == "/proc/meminfo" || path == "/proc/swaps" || path == "/proc/diskstats" || path == "/proc/version"
        private const val DCVS = "/sys/devices/system/cpu/bus_dcvs"
        private val DCVS_TEXT_PATHS = listOf("DDR", "LLCC", "L3", "L3_1").flatMap { domain ->
            listOf("cur_freq", "boost_freq", "hw_min_freq", "hw_max_freq",
                "available_frequencies", "min_freq", "max_freq").map { "$DCVS/$domain/$it" } +
                listOf("min_freq", "max_freq", "hyst_trigger_count", "hist_memory", "hyst_length").flatMap {
                    listOf("$DCVS/$domain/*memlat*/$it", "$DCVS/$domain/*bwmon*/$it")
                }
        }
        private val TEXT_READ_PATHS = listOf(
            "/proc/stat", "/proc/meminfo", "/proc/swaps", "/proc/diskstats", "/proc/version",
            "/proc/sys/vm/*", "/proc/sys/kernel/sched_*", "/proc/sys/walt/*",
            "/sys/devices/system/cpu/cpu[0-9]*/online",
            "/sys/devices/system/cpu/cpu[0-9]*/cpufreq/scaling_cur_freq",
            "/sys/devices/system/cpu/cpufreq/policy[0-9]*/scaling_*",
            "/sys/devices/system/cpu/cpufreq/policy[0-9]*/cpuinfo_*",
            "/sys/devices/system/cpu/cpufreq/policy[0-9]*/related_cpus",
            "/sys/devices/system/cpu/cpufreq/policy[0-9]*/affected_cpus",
            "/sys/devices/system/cpu/cpufreq/policy[0-9]*/stats/time_in_state",
            "/sys/block/zram0/disksize", "/sys/block/zram0/comp_algorithm", "/sys/block/zram0/mm_stat",
            "/sys/class/thermal/thermal_zone[0-9]*/type", "/sys/class/thermal/thermal_zone[0-9]*/temp",
            "/sys/class/power_supply/battery/charge_full", "/sys/class/power_supply/battery/charge_full_design",
            "/sys/class/kgsl/kgsl-3d0/gpuclk", "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
            "/sys/class/kgsl/kgsl-3d0/gpubusy", "/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies",
            "/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", "/sys/class/kgsl/kgsl-3d0/devfreq/min_freq",
            "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq", "/sys/class/kgsl/kgsl-3d0/devfreq/governor",
            "/sys/class/kgsl/kgsl-3d0/devfreq/available_frequencies", "/sys/class/kgsl/kgsl-3d0/devfreq/available_governors",
        ) + DCVS_TEXT_PATHS + Block.queueTextPaths + NodePolicy.ioSchedTextPaths
        // mksh returns 1 at a short EOF in bounded mode and 2 on read errors. For a zero-byte
        // result, the external reader distinguishes an empty file from a failed redirection.
        private val SHELL_TEXT = """
            kp_text() {
                value=
                IFS= read -r -N "${'$'}1" value < "${'$'}2"
                status=${'$'}?
                if [ "${'$'}status" = 0 ] || { [ "${'$'}status" = 1 ] && [ -n "${'$'}value" ]; }; then
                    print -rn -- "${'$'}value"
                elif [ "${'$'}status" = 1 ]; then
                    if [ "${'$'}1" = -1 ]; then cat "${'$'}2"; else head -c "${'$'}1" "${'$'}2"; fi
                else
                    return "${'$'}status"
                fi
            };
        """.trimIndent() + " "
        private val legacyBatchTimeout = Regex("Read did not return within [0-9]+ s")
        private const val TUNABLE_LIMIT = 4096
        private val GLOB = Regex("^[A-Za-z0-9_.*/-]+$")

        private fun globRegex(glob: String) = Regex(glob.split('*').joinToString("[^/]*") { Regex.escape(it) })

        /** Parses the `\x1Epath\x1F(W|R)\x1Fcontent` stream of [rootRead]: path -> (writable, content or null). */
        fun parseRecords(raw: String, prefix: String = ""): Map<String, Pair<Boolean, String?>> {
            val out = HashMap<String, Pair<Boolean, String?>>()
            raw.split('\u001E').forEach { rec ->
                val a = rec.indexOf('\u001F'); if (a < 0) return@forEach
                val b = rec.indexOf('\u001F', a + 1); if (b < 0) return@forEach
                val path = rec.substring(0, a).removePrefix(prefix)
                val content = rec.substring(b + 1).substringBeforeLast('\u001D')
                out[path] = (rec.substring(a + 1, b) == "W") to (if (content.trimEnd().endsWith('\u0015')) null else content.trim())
            }
            return out
        }
    }
}
