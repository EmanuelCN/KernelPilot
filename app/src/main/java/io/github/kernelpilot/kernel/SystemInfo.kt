package io.github.kernelpilot.kernel

import android.opengl.EGL14
import android.opengl.GLES20
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.SHELL_PRINT_LINE
import io.github.kernelpilot.core.shell.q

/** GL strings, read once through a throwaway pbuffer context (works without root). */
object GlInfo {
    data class Strings(val vendor: String?, val renderer: String?, val version: String?)

    private val glApiVersion = Regex("""^OpenGL(?:\s+ES(?:-CM|-CL)?)?\s+\d+(?:\.\d+)+(?=\s|$)""")
    private val adrenoRelease = Regex("""^V@\d+(?:\.\d+)+(?=\s|\(|$)""", RegexOption.IGNORE_CASE)
    // The Adreno Git group can also contain a change ID and build timestamp.
    private val adrenoGitBuild = Regex("""\s*\(\s*GIT@[0-9a-f]{6,64}(?:\s*,[^()]*)?\s*\)""", RegexOption.IGNORE_CASE)
    private val adrenoDate = Regex("""\s*\(\s*Date\s*:\s*(\d{1,4}([./-])\d{1,2}\2\d{1,4})\s*\)""", RegexOption.IGNORE_CASE)
    private const val maliRelease = """(?:v\d+\.)?r\d+p\d+"""
    private val maliDriver = Regex("""^$maliRelease(?=[-.\s(]|$)""", RegexOption.IGNORE_CASE)
    private val maliDottedBuild = Regex("""^$maliRelease-\d+(?:rel|eac|bet|dev)\d+(?=\.)""", RegexOption.IGNORE_CASE)
    private const val gitRevision = """git(?:\s+(?:commit|hash|revision))?\s*[@:=]\s*[0-9a-f]{6,64}"""
    private val gitDriverField = Regex(
        """\s*\(\s*$gitRevision\s*\)|(\()\s*$gitRevision\s*,\s*|\s*,\s*$gitRevision(?=\s*[,)])|(?:^|\s+)$gitRevision(?=\s|$)""",
        RegexOption.IGNORE_CASE,
    )

    internal fun displayVersion(raw: String?, renderer: String? = null): String? {
        val version = raw?.takeUnless { it.isBlank() } ?: return null
        val api = glApiVersion.find(version) ?: return version
        val rawDriver = version.substring(api.range.last + 1).trimStart()
        if (maliDriver.containsMatchIn(rawDriver) || renderer?.contains("Mali", ignoreCase = true) == true ||
            renderer?.contains("Immortalis", ignoreCase = true) == true
        ) {
            val known = maliDottedBuild.find(rawDriver) ?: return version
            return "${api.value} ${known.value}"
        }
        val release = if (adrenoRelease.containsMatchIn(rawDriver)) {
            adrenoDate.replace(adrenoGitBuild.replace(rawDriver, "")) { " · ${it.groupValues[1]}" }
        } else rawDriver
        val driver = gitDriverField.replace(release) {
            it.groups[1]?.value.orEmpty()
        }.trim()
        return if (driver.isEmpty()) api.value else "${api.value} · $driver"
    }

    @Volatile private var cached: Strings? = null

    fun get(): Strings = cached ?: query().also { cached = it }

    fun lastKnown(): Strings? = cached

    private fun query(): Strings = runCatching {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val cfgs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, cfgs, 0, 1, num, 0)
        val ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
        val s = Strings(GLES20.glGetString(GLES20.GL_VENDOR), GLES20.glGetString(GLES20.GL_RENDERER), GLES20.glGetString(GLES20.GL_VERSION))
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(dpy, surf)
        EGL14.eglDestroyContext(dpy, ctx)
        EGL14.eglTerminate(dpy)
        s
    }.getOrDefault(Strings(null, null, null))
}

/** Static kernel facts for the dashboard System card. */
object KernelInfo {
    suspend fun version(io: KernelIo): String? = io.read("/proc/version")

    private val versionToken = Regex("""^(?:Linux version\s+)?(\d+\.\d+\S*)""", RegexOption.IGNORE_CASE)
    private val buildSuffix = Regex("""-(?:g[0-9a-f]{7,}|ab\d+|dirty)(?=-|$)""", RegexOption.IGNORE_CASE)
    private val toolVersion = Regex("""\b(clang|LLD)(?:\s+version)?\s+(\d+(?:\.\d+)+(?:[-.]rc\d+)?)""", RegexOption.IGNORE_CASE)
    private const val buildWeekday = """(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun),?\s+)?"""
    private const val buildMonth = """(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)"""
    private const val buildClock = """\d{1,2}:\d{2}(?::\d{2}(?:[.,]\d+)?)?"""
    private const val buildOffset = """[+-]\d{2}(?::?\d{2})?"""
    private const val buildZone = """(?:[A-Z]{1,6}(?:$buildOffset)?|$buildOffset)"""

    // The trailing stamp is build-defined. Match complete dates without reading compiler or release tags as dates.
    private val linuxBuildStamp = Regex(
        """\s$buildWeekday($buildMonth)\s+(\d{1,2})\s+($buildClock(?:\s+[AP]M)?)""" +
            """(?:\s+($buildZone))?\s+(\d{4})(?:\s+($buildZone))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val rfcBuildStamp = Regex(
        """\s$buildWeekday(\d{1,2})\s+($buildMonth)\s+(\d{4})\s+($buildClock)(?:\s+($buildZone))?$""",
        RegexOption.IGNORE_CASE,
    )
    private val isoBuildStamp = Regex(
        """\s(\d{4}-\d{2}-\d{2})(?:(?:T|\s+)($buildClock)(?:\s*($buildZone))?)?$""",
        RegexOption.IGNORE_CASE,
    )

    data class BuildDetails(
        val release: String?,
        val clang: String?,
        val lld: String?,
        val compiledOn: String?,
        val clangName: String? = null,
    )

    fun buildDetails(raw: String): BuildDetails {
        val text = raw.trim()
        val version = versionToken.find(text) ?: return BuildDetails(null, null, null, null)
        val release = version.groupValues[1].replace(buildSuffix, "")
        val metadata = text.substring(version.range.last + 1)
        val tools = toolVersion.findAll(metadata).associateBy { it.groupValues[1].lowercase() }
        val clang = tools["clang"]
        return BuildDetails(release, clang?.groupValues?.get(2), tools["lld"]?.groupValues?.get(2), buildTimestamp(metadata),
            clang?.let { clangName(metadata, it.range.first) })
    }

    private fun buildTimestamp(metadata: String): String? {
        linuxBuildStamp.find(metadata)?.destructured?.let { (month, day, time, zone, year, trailingZone) ->
            return formatBuildTimestamp("$month $day, $year", time, zone.ifEmpty { trailingZone })
        }
        rfcBuildStamp.find(metadata)?.destructured?.let { (day, month, year, time, zone) ->
            return formatBuildTimestamp("$month $day, $year", time, zone)
        }
        return isoBuildStamp.find(metadata)?.destructured?.let { (date, time, zone) ->
            formatBuildTimestamp(date, time, zone)
        }
    }

    private fun formatBuildTimestamp(date: String, time: String, zone: String): String =
        if (time.isEmpty()) date else "$date\n$time ${if (zone.equals("Z", ignoreCase = true)) "UTC" else zone}".trimEnd()

    private fun clangName(metadata: String, start: Int): String? {
        // Android Clang can put build flags in parentheses between the distribution and "clang".
        var nested = 0
        for (index in start - 1 downTo 0) {
            when (metadata[index]) {
                ')' -> nested++
                '(' -> if (nested > 0) nested-- else
                    return metadata.substring(index + 1, start).substringBefore('(').trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    /** "5.15.225-xyz" -> (5, 15). */
    fun release(): Pair<Int, Int>? {
        val r = System.getProperty("os.version") ?: return null
        val m = Regex("^(\\d+)\\.(\\d+)").find(r) ?: return null
        return m.groupValues[1].toInt() to m.groupValues[2].toInt()
    }

    fun atLeast(major: Int, minor: Int): Boolean = release()?.let { (a, b) -> a > major || (a == major && b >= minor) } ?: false

    suspend fun wireguard(io: KernelIo): String? = io.read("/sys/module/wireguard/version")
}

/** power_supply discovery (Documentation/ABI/testing/sysfs-class-power). */
object PowerSupply {
    const val BASE = "/sys/class/power_supply"

    @Volatile private var cached: String? = null

    /** The battery supply directory; looked up once per process (it does not change at runtime). */
    suspend fun batteryDir(io: KernelIo): String? = cached ?: find(io)?.also { cached = it }

    private suspend fun find(io: KernelIo): String? {
        if (io.exists("$BASE/battery/capacity")) return "$BASE/battery"
        val names = io.list(BASE)
        val types = io.readMany(names.map { "$BASE/$it/type" })
        return names.firstOrNull { types["$BASE/$it/type"].equals("Battery", true) }?.let { "$BASE/$it" }
    }
}

/** Per-source counters from the Linux wakeup ABI or Android's privileged SystemSuspend dump. */
object Wakelocks {
    data class Source(val name: String, val totalMs: Long, val activeCount: Long)
    enum class Status { AVAILABLE, PERMISSION, UNSUPPORTED, UNAVAILABLE }
    data class Snapshot(val status: Status, val sources: List<Source> = emptyList())

    suspend fun read(io: KernelIo): Snapshot {
        val base = "/sys/class/wakeup"
        val sources = readWakeupClass(io, base)
        if (sources.isNotEmpty()) return available(sources)

        val legacy = "/proc/wakelocks"
        val debugPaths = listOf("/sys/kernel/debug/wakeup_sources", "/d/wakeup_sources")
        val raw = io.readMany(listOf(legacy) + debugPaths)
        for (path in debugPaths) {
            val report = raw[path] ?: continue
            val rows = parseDebugfs(report)
            if (rows.isNotEmpty() || report.startsWith("name")) return available(rows)
        }
        raw[legacy]?.let { report ->
            val rows = report.lineSequence().drop(1).mapNotNull { line ->
                val label = line.substringAfter('"', "").substringBefore('"')
                if (label.isBlank()) return@mapNotNull null
                val columns = Parse.words(line.substringAfter('"' + label + '"'))
                val activations = columns.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val ns = columns.getOrNull(5)?.toLongOrNull() ?: return@mapNotNull null
                Source(label, ns / 1_000_000L, activations)
            }.toList()
            if (rows.isNotEmpty()) return available(rows)
        }
        if (io.priv.isRoot) {
            val report = io.priv.runLong("dumpsys -t 2 suspend_control_internal --wakelocks", timeoutMs = 3500)
            val rows = parseSystemSuspend(report.text)
            if (rows.isNotEmpty()) return available(rows)
            val error = report.text + report.error
            if (error.contains("Permission Denial", true) || error.contains("Permission denied", true)) return Snapshot(Status.PERMISSION)
            val tableShown = report.text.contains("WAKELOCK STATS")
            return Snapshot(if (tableShown || io.exists(base) || raw.values.any { it != null }) Status.UNAVAILABLE else Status.UNSUPPORTED)
        }
        val denied = (listOf(legacy) + debugPaths).any { io.readIssue(it) == ReadIssue.PERMISSION }
        return Snapshot(if (denied || io.exists(base)) Status.PERMISSION else Status.UNAVAILABLE)
    }

    private suspend fun readWakeupClass(io: KernelIo, base: String): List<Source> {
        if (io.priv.isRoot) {
            // The wakeup ABI uses single lines. Read with shell builtins to avoid three forks per source.
            val path = q(io.file(base).path)
            val result = io.priv.run(
                "$SHELL_PRINT_LINE for d in $path/wakeup*; do [ -d \"\$d\" ] || continue; " +
                    "IFS= read -r name < \"\$d/name\" || continue; " +
                    "IFS= read -r count < \"\$d/active_count\" || continue; " +
                    "IFS= read -r total < \"\$d/total_time_ms\" || continue; " +
                    "kp_line \"\$name\u001F\$count\u001F\$total\"; done 2>/dev/null",
                timeoutMs = 8000,
            )
            return if (result.ok) result.out.mapNotNull { row ->
                val fields = row.split('\u001f', limit = 3)
                source(fields.getOrNull(0), fields.getOrNull(1), fields.getOrNull(2))
            } else emptyList()
        }
        val values = io.readGlob(listOf("$base/wakeup*/name", "$base/wakeup*/total_time_ms", "$base/wakeup*/active_count"))
        return values.keys.filter { it.endsWith("/name") }.mapNotNull { path ->
            val dir = path.substringBeforeLast('/')
            source(values[path], values["$dir/active_count"], values["$dir/total_time_ms"])
        }
    }

    private fun source(name: String?, count: String?, time: String?): Source? {
        val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val activations = count?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val total = time?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Source(label, total, activations)
    }

    private fun available(rows: List<Source>) = Snapshot(Status.AVAILABLE, rows.groupBy { it.name }
        .map { (name, same) -> Source(name, same.sumOf { it.totalMs }, same.sumOf { it.activeCount }) }
        .sortedWith(compareByDescending<Source> { it.totalMs }.thenBy { it.name }))

    /** Debugfs columns: name active_count event_count wakeup_count expire_count active_since total_time ... */
    fun parseDebugfs(raw: String): List<Source> = raw.lineSequence().drop(1).mapNotNull { line ->
        val fields = if ('\t' in line) line.split('\t').map(String::trim).filter(String::isNotEmpty) else Parse.words(line)
        val count = fields.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        val total = fields.getOrNull(6)?.toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        Source(fields[0], total, count)
    }.toList()

    /** The dump includes native locks and suspend stats. Only rows explicitly typed Kernel belong here. */
    fun parseSystemSuspend(raw: String): List<Source> = raw.lineSequence().mapNotNull { line ->
        val fields = line.trim().split('|').map(String::trim)
        if (fields.getOrNull(3) != "Kernel" || fields.getOrNull(1).isNullOrBlank()) return@mapNotNull null
        val count = fields.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        val total = fields.getOrNull(6)?.takeIf { it.endsWith("ms") }?.removeSuffix("ms")?.trim()?.toLongOrNull()
            ?.takeIf { it >= 0 } ?: return@mapNotNull null
        Source(fields[1], total, count)
    }.toList()
}

/** Per-process CPU and RSS from /proc/[pid]/stat, sampled in one root command. */
object Processes {
    data class Stat(
        val pid: Int, val name: String, val ticks: Long, val rssPages: Long,
        val startTicks: Long, val state: String, val parentPid: Int?, val threads: Int?,
    )
    data class Row(
        val pid: Int, val name: String, val cpu: Float, val rssBytes: Long,
        val startTicks: Long, val state: String, val parentPid: Int?, val threads: Int?,
        val uid: Int? = null, val category: Category = Category.UNKNOWN,
    )

    enum class Category { USER_APP, SYSTEM_APP, SHARED_APP, NATIVE, UNKNOWN }
    enum class Filter {
        ALL, APPS, USER_APPS, SYSTEM_APPS, NATIVE;
        fun accepts(category: Category): Boolean = when (this) {
            ALL -> true
            APPS -> category == Category.USER_APP || category == Category.SYSTEM_APP || category == Category.SHARED_APP
            USER_APPS -> category == Category.USER_APP
            SYSTEM_APPS -> category == Category.SYSTEM_APP
            NATIVE -> category == Category.NATIVE
        }
    }
    enum class Sort { CPU_HIGH, CPU_LOW, RAM_HIGH, RAM_LOW;
        fun order(): Comparator<Row> = when (this) {
            CPU_HIGH -> compareByDescending<Row> { it.cpu }
            CPU_LOW -> compareBy<Row> { it.cpu }
            RAM_HIGH -> compareByDescending<Row> { it.rssBytes }
            RAM_LOW -> compareBy<Row> { it.rssBytes }
        }.thenBy { it.pid }
    }

    data class Package(val name: String, val process: String?, val system: Boolean)
    data class Identity(val pid: Int, val uid: Int, val command: String)
    private val fields = Regex("\\s+")

    fun parseIdentity(line: String): Identity? {
        val values = line.trim().split(fields, limit = 3)
        val pid = values.getOrNull(0)?.toIntOrNull() ?: return null
        val uid = values.getOrNull(1)?.toIntOrNull() ?: return null
        return Identity(pid, uid, values.getOrNull(2)?.substringBefore(' ').orEmpty())
    }

    fun classify(identity: Identity, packages: List<Package>): Category {
        val command = identity.command
        val appId = identity.uid % 100_000
        val exact = packages.filter { command == it.process || command.substringBefore(':') == it.name }
        if (exact.isEmpty() && (command.startsWith("/") || command.startsWith("[") || appId < 10_000)) return Category.NATIVE
        val associated = exact.ifEmpty { packages }
        return when {
            associated.isEmpty() -> Category.UNKNOWN
            associated.all { it.system } -> Category.SYSTEM_APP
            associated.none { it.system } -> Category.USER_APP
            else -> Category.SHARED_APP
        }
    }

    const val SCRIPT = """IFS= read -r total < /proc/stat && echo "${'$'}total"; cat /proc/[0-9]*/stat 2>/dev/null"""

    /** stat line: pid (comm) state ppid ... utime(14) stime(15) ... rss(24). comm may contain spaces/parens. */
    fun parseStat(line: String): Stat? {
        val open = line.indexOf('('); val close = line.lastIndexOf(')')
        if (open < 0 || close < open || close + 2 > line.length) return null
        val pid = line.substring(0, open).trim().toIntOrNull() ?: return null
        val rest = Parse.words(line.substring(close + 2))
        if (rest.size < 22) return null
        val ticks = (rest[11].toLongOrNull() ?: 0) + (rest[12].toLongOrNull() ?: 0)
        val start = rest[19].toLongOrNull() ?: return null
        return Stat(pid, line.substring(open + 1, close), ticks, rest[21].toLongOrNull() ?: 0, start,
            rest[0], rest[1].toIntOrNull(), rest[17].toIntOrNull())
    }

    /** CPU% is the share of all CPUs' time (the aggregate "cpu" line), like top's default view. */
    fun rows(prevTotal: Long?, curTotal: Long, prev: Map<Int, Stat>, cur: List<Stat>, pageSize: Long): List<Row> {
        val dt = if (prevTotal == null) 0 else curTotal - prevTotal
        return cur.map { s ->
            val p = prev[s.pid]
            val cpu = if (dt > 0 && p != null && s.startTicks == p.startTicks && s.ticks >= p.ticks) (s.ticks - p.ticks).toFloat() / dt * 100f else 0f
            Row(s.pid, s.name, cpu.coerceIn(0f, 100f), s.rssPages * pageSize, s.startTicks, s.state, s.parentPid, s.threads)
        }
    }
}
