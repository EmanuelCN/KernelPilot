package io.github.kernelpilot.monitor

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.data.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale

/** Per-uid figures from the batterystats report. Null means the report did not include it. */
@Serializable
data class UidStat(
    val uid: Int,
    /** Android's power-model estimate, mAh. */
    val mah: Double = 0.0,
    val fgMs: Long? = null,
    val bgMs: Long? = null,
    val fgsMs: Long? = null,
    val cachedMs: Long? = null,
    val cpuMs: Long? = null,
    /** Sum of this uid's partial wake locks; overlapping locks are each counted. */
    val wakeMs: Long? = null,
    val wakeCount: Int? = null,
    val components: Map<String, Double> = emptyMap(),
    /** Null for older snapshots, where only a nonzero estimate establishes availability. */
    val mahKnown: Boolean? = null,
)

/** A named wake lock (uid >= 0), kernel wakeup source or wakeup reason (uid = -1). */
@Serializable
data class WakeStat(val uid: Int, val name: String, val ms: Long, val count: Int)

/**
 * Parser for `dumpsys batterystats --charged`. The "Estimated power use (mAh)" block has two
 * layouts:
 * - Android 7-11 (BatteryStatsHelper): "Uid u0a12: 3.4 ( cpu=... )", "Screen: 15.2".
 * - Android 12+ (BatteryUsageStats.dump): a "Global" block ("screen: 15.2 apps: 3.1 duration: ...")
 *   then "UID u0a12: 3.4 fg: 1.2 (5m) bg: ..." lines printed at the heading's own indent, followed
 *   by a "cpu=... sensors=..." component line.
 * The rest of the report gives measured times (on battery, screen, CPU awake), the fuel gauge's
 * discharge counters and the wake lock tables. Every field is optional: OEM builds and older
 * releases omit sections, and a missing value stays null rather than becoming zero.
 */
object BatteryStatsParser {
    data class Result(
        val perUid: List<Pair<Int, Double>>,
        val components: Map<String, Double>,
        val learnedCapacity: String?,
        val timeOnBattery: String?,
        val uids: List<UidStat> = emptyList(),
        /** Portion of each component Android attributed to apps (12+), to avoid double counting. */
        val appComponents: Map<String, Double> = emptyMap(),
        val screenOnMah: Double? = null,
        val screenOffMah: Double? = null,
        val computedDrainMah: Double? = null,
        val statsStart: Long? = null,
        val onBatteryMs: Long? = null,
        val onBatteryUptimeMs: Long? = null,
        val screenOffMs: Long? = null,
        val screenOffUptimeMs: Long? = null,
        val screenOnMs: Long? = null,
        /** Fuel-gauge discharge since the reset, mAh (measured). */
        val dischargeMah: Double? = null,
        val screenOnDischargeMah: Double? = null,
        val screenOffDischargeMah: Double? = null,
        val brightness: Map<String, Long> = emptyMap(),
        val wakeLocks: List<WakeStat> = emptyList(),
        val kernelWakeLocks: List<WakeStat> = emptyList(),
        val wakeupReasons: List<WakeStat> = emptyList(),
    )

    // Older releases formatted numbers with the default locale; accept a decimal comma.
    private const val NUM = "([0-9]+(?:[.,][0-9]+)?)"
    private val uidRe = Regex("^\\s*(?:UID|Uid) (\\S+?):\\s*$NUM")
    private val compRe = Regex("^\\s*([A-Za-z_ ]+?):\\s*$NUM(?:\\s|$)")
    private val appsRe = Regex("\\bapps:\\s*$NUM")
    private val stateRe = Regex("\\b(fg|bg|fgs|cached):\\s*$NUM(?:\\s*\\(([^)]*)\\))?")
    private val pairRe = Regex("(?:^|\\s|\\()([a-z_]+)=$NUM")
    private val wanted = mapOf("screen" to "Screen", "mobile_radio" to "Mobile radio", "mobile radio" to "Mobile radio", "cell standby" to "Cell standby",
        "wifi" to "Wi-Fi", "bluetooth" to "Bluetooth", "cpu" to "CPU", "idle" to "Idle", "phone" to "Phone", "flashlight" to "Flashlight",
        "camera" to "Camera", "gnss" to "GNSS", "audio" to "Audio", "video" to "Video", "sensors" to "Sensors", "gpu" to "GPU",
        "wakelock" to "Wake locks", "system_services" to "System services", "memory" to "Memory", "ambient_display" to "Ambient display",
        "wifi_radio" to "Wi-Fi", "bluetooth_radio" to "Bluetooth")
    // Names can contain ": ", so the time must be nothing but duration tokens before "(N times)".
    private const val TIME = "((?:\\d+(?:ms|d|h|m|s)\\s*)+)"
    private val wakeRe = Regex("^\\s*Wake lock (\\S+) (.+?): $TIME\\((\\d+) times\\)")
    private val kernelRe = Regex("^\\s*(?:Kernel Wake lock|Wakeup reason) (.+?): $TIME\\((\\d+) times\\)")
    private val brightnessRe = Regex("(dark|dim|medium|light|bright) (.+?) \\(")

    /** First isolated-process uid (Process.FIRST_ISOLATED_UID); everything isolated is grouped under it. */
    const val ISOLATED = 99_000

    /** "u0a123" -> 10123, "u10a5" -> 1010005, "u0s1000" -> 1000, "1000" -> 1000, "u0i7"/"u0ai3" -> [ISOLATED]. */
    fun parseUid(s: String): Int? {
        Regex("^u(\\d+)a(\\d+)$").find(s)?.let { m -> return m.groupValues[1].toInt() * 100_000 + 10_000 + m.groupValues[2].toInt() }
        Regex("^u(\\d+)s(\\d+)$").find(s)?.let { m -> return m.groupValues[1].toInt() * 100_000 + m.groupValues[2].toInt() }
        if (Regex("^u\\d+a?i\\d+$").matches(s)) return ISOLATED
        return s.toIntOrNull()
    }

    /** "1d 2h 3m 4s 5ms" (TimeUtils.formatDuration) -> milliseconds. */
    fun parseDuration(s: String): Long? {
        val parts = Regex("(\\d+)(d|h|m|s|ms)\\b").findAll(s.trim()).toList()
        if (parts.isEmpty()) return null
        return parts.sumOf { m ->
            val v = m.groupValues[1].toLong()
            when (m.groupValues[2]) { "d" -> v * 86_400_000; "h" -> v * 3_600_000; "m" -> v * 60_000; "s" -> v * 1000; else -> v }
        }
    }

    private fun num(s: String) = s.replace(',', '.').toDoubleOrNull()

    fun parse(text: String): Result = parse(text.lines())

    internal fun parse(lines: List<String>): Result {
        val start = lines.indexOfFirst { it.contains("Estimated power use (mAh)") }
        val perUid = LinkedHashMap<Int, Double>()
        val details = LinkedHashMap<Int, UidStat>()
        val comps = LinkedHashMap<String, Double>()
        val apps = LinkedHashMap<String, Double>()
        var screenOn: Double? = null
        var screenOff: Double? = null
        var computed: Double? = null
        // Android 14+ splits every figure by power and screen state; the plain totals then include
        // time on the charger. Battery attribution uses only the "(on battery, ...)" parts.
        val batteryComps = LinkedHashMap<String, Double>()
        val batteryApps = LinkedHashMap<String, Double>()
        val batteryUid = LinkedHashMap<Int, MutableMap<String, Double>>()
        var split = false
        if (start >= 0) {
            val indent = lines[start].takeWhile { it == ' ' }.length
            var state: String? = null
            var stateIndent = 0
            var lastUid: Int? = null
            for (l in lines.subList(start + 1, lines.size)) {
                val lineIndent = l.takeWhile { it == ' ' }.length
                if (l.isBlank() || lineIndent < indent) break
                val trimmed = l.trim()
                if (state != null && lineIndent <= stateIndent && !trimmed.startsWith("(")) state = null
                if (trimmed.startsWith("Capacity:")) {
                    computed = Regex("Computed drain: $NUM").find(trimmed)?.groupValues?.get(1)?.let(::num)
                    continue
                }
                val m = uidRe.find(l)
                if (m != null) {
                    val uid = parseUid(m.groupValues[1]); val mah = num(m.groupValues[2])
                    lastUid = null
                    state = null
                    if (uid != null && mah != null) {
                        perUid[uid] = (perUid[uid] ?: 0.0) + mah
                        lastUid = uid
                        details[uid] = merge(details[uid], uidLine(uid, mah, l))
                    }
                    continue
                }
                if (lastUid != null) {
                    // Android 12+ component line under a UID: "cpu=1.2 cpu:fg=0.3 sensors=4", then
                    // the same split by state: "(on battery, screen on) cpu=1.0 ...".
                    if (trimmed.startsWith("(")) {
                        split = true
                        if (trimmed.startsWith("(on battery")) {
                            val target = batteryUid.getOrPut(lastUid) { LinkedHashMap() }
                            pairRe.findAll(trimmed.substringAfter(')')).forEach { p ->
                                num(p.groupValues[2])?.let { v -> (wanted[p.groupValues[1]] ?: p.groupValues[1]).let { k -> target[k] = (target[k] ?: 0.0) + v } }
                            }
                        }
                        continue
                    }
                    if (trimmed.contains('=')) {
                        val components = pairRe.findAll(trimmed).mapNotNull { p ->
                            num(p.groupValues[2])?.let { (wanted[p.groupValues[1]] ?: p.groupValues[1]) to it }
                        }.toMap()
                        details[lastUid] = details.getValue(lastUid).let { it.copy(components = it.components + components) }
                        continue
                    }
                    lastUid = null
                }
                if (trimmed.startsWith("(")) {
                    state = trimmed.substringBefore(')') + ")"
                    stateIndent = lineIndent
                    if (state.startsWith("(on battery") || state.startsWith("(not on battery")) split = true
                    continue
                }
                if (trimmed == "Global") continue
                val c = compRe.find(l) ?: continue
                val key = wanted[c.groupValues[1].trim().lowercase()] ?: continue
                val value = num(c.groupValues[2]) ?: continue
                when (state) {
                    null -> {
                        comps.putIfAbsent(key, value) // the first (total) line wins over per-state lines
                        appsRe.find(l)?.groupValues?.get(1)?.let(::num)?.let { apps.putIfAbsent(key, it) }
                    }
                    "(on battery, screen on)" -> screenOn = (screenOn ?: 0.0) + value
                    "(on battery, screen off/doze)" -> screenOff = (screenOff ?: 0.0) + value
                }
                if (state?.startsWith("(on battery") == true) {
                    batteryComps[key] = (batteryComps[key] ?: 0.0) + value
                    appsRe.find(l)?.groupValues?.get(1)?.let(::num)?.let { batteryApps[key] = (batteryApps[key] ?: 0.0) + it }
                }
            }
        }
        fun after(prefix: String) = lines.firstOrNull { it.trim().startsWith(prefix) }?.trim()?.removePrefix(prefix)?.trim()?.trimStart(':')?.trim()
        fun durations(prefix: String): Pair<Long?, Long?> {
            val v = after(prefix) ?: return null to null
            val parts = v.split(',')
            return parseDuration(parts[0].substringBefore('(')) to parts.getOrNull(1)?.let { parseDuration(it.substringBefore('(')) }
        }
        fun mah(prefix: String) = after(prefix)?.let { Regex("^$NUM").find(it)?.groupValues?.get(1)?.let(::num) }
        val (onBattery, onBatteryUp) = durations("Time on battery:")
        val (screenOffMs, screenOffUp) = durations("Time on battery screen off:")
        val wakeLocks = section(lines, "All partial wake locks:").mapNotNull { l ->
            val w = wakeRe.find(l) ?: return@mapNotNull null
            val uid = parseUid(w.groupValues[1]) ?: return@mapNotNull null
            WakeStat(uid, w.groupValues[2], parseDuration(w.groupValues[3]) ?: return@mapNotNull null,
                w.groupValues[4].toInt())
        }
        fun kernel(heading: String) = section(lines, heading).mapNotNull { l ->
            val k = kernelRe.find(l) ?: return@mapNotNull null
            WakeStat(-1, k.groupValues[1], parseDuration(k.groupValues[2]) ?: return@mapNotNull null, k.groupValues[3].toInt())
        }
        if (split) {
            // On-battery share only; a uid active only on the charger drops to zero.
            details.replaceAll { uid, d ->
                val parts = batteryUid[uid].orEmpty()
                d.copy(mah = parts.values.sum(), components = parts)
            }
            perUid.replaceAll { uid, _ -> details[uid]?.mah ?: 0.0 }
            comps.clear(); comps.putAll(batteryComps)
            apps.clear(); apps.putAll(batteryApps)
        }
        val byUid = wakeLocks.groupBy { it.uid }
        val cpu = cpuTimes(lines)
        val uids = (details.keys + byUid.keys + cpu.keys).distinct().map { uid ->
            val base = details[uid] ?: UidStat(uid)
            val locks = byUid[uid]
            base.copy(mahKnown = uid in details, wakeMs = locks?.sumOf { it.ms } ?: base.wakeMs, wakeCount = locks?.sumOf { it.count } ?: base.wakeCount,
                cpuMs = cpu[uid] ?: base.cpuMs)
        }
        val brightness = after("Screen brightnesses:")?.let { first ->
            val block = sequenceOf(first) + lines.asSequence().dropWhile { !it.trim().startsWith("Screen brightnesses:") }.drop(1)
                .takeWhile { it.startsWith("        ") || it.trim().matches(Regex("^(dark|dim|medium|light|bright) .*")) }
            block.flatMap { brightnessRe.findAll(it).toList() }.mapNotNull { b -> parseDuration(b.groupValues[2])?.let { b.groupValues[1] to it } }.toMap()
        }.orEmpty()
        return Result(perUid.entries.map { it.key to it.value }.filter { it.second > 0 }.sortedByDescending { it.second }, comps,
            after("Last learned battery capacity"), after("Time on battery"),
            uids = uids, appComponents = apps, screenOnMah = screenOn, screenOffMah = screenOff, computedDrainMah = computed,
            statsStart = after("Start clock time:")?.let(::clockTime),
            onBatteryMs = onBattery, onBatteryUptimeMs = onBatteryUp, screenOffMs = screenOffMs, screenOffUptimeMs = screenOffUp,
            screenOnMs = after("Screen on:")?.let { parseDuration(it.substringBefore('(')) },
            dischargeMah = mah("Discharge:"), screenOnDischargeMah = mah("Screen on discharge:"), screenOffDischargeMah = mah("Screen off discharge:"),
            brightness = brightness, wakeLocks = wakeLocks.sortedByDescending { it.ms },
            kernelWakeLocks = kernel("All kernel wake locks:").sortedByDescending { it.ms },
            wakeupReasons = kernel("All wakeup reasons:").sortedByDescending { it.ms })
    }

    private fun uidLine(uid: Int, mah: Double, line: String): UidStat {
        val states = stateRe.findAll(line).associate { m -> m.groupValues[1] to parseDuration(m.groupValues[3]) }
        val components = pairRe.findAll(line.substringAfter(':')).mapNotNull { p ->
            num(p.groupValues[2])?.let { (wanted[p.groupValues[1]] ?: p.groupValues[1]) to it }
        }.toMap()
        // Android 14+ prints each process state's duration; older layouts give only the mAh split.
        return UidStat(uid, mah, fgMs = states["fg"], bgMs = states["bg"], fgsMs = states["fgs"], cachedMs = states["cached"],
            components = components)
    }

    private fun merge(a: UidStat?, b: UidStat): UidStat = if (a == null) b else a.copy(mah = a.mah + b.mah)

    /** BatteryStats prints these tables at the heading's own indent and ends each with a blank line. */
    private fun section(lines: List<String>, heading: String): List<String> {
        val i = lines.indexOfFirst { it.trim() == heading }
        if (i < 0) return emptyList()
        var end = i + 1
        while (end < lines.size && lines[end].isNotBlank()) end++
        return lines.subList(i + 1, end)
    }

    /** "    Total cpu time: u=1m 2s 3ms s=4s 5ms" inside each "  u0a12:" block of the statistics. */
    private fun cpuTimes(lines: List<String>): Map<Int, Long> {
        val out = HashMap<Int, Long>()
        var uid: Int? = null
        val header = Regex("^  (u\\d+[a-z]*\\d+|\\d+):$")
        for (l in lines) {
            header.find(l)?.let { uid = parseUid(it.groupValues[1]); return@let }
            if (l.isNotEmpty() && !l.startsWith("    ") && header.find(l) == null) uid = null
            val u = uid ?: continue
            val t = l.trim()
            if (t.startsWith("Total cpu time:")) {
                val user = parseDuration(t.substringAfter("u=").substringBefore(" s="))
                val sys = parseDuration(t.substringAfter(" s=").substringBefore(" p="))
                if (user != null || sys != null) out[u] = (out[u] ?: 0L) + (user ?: 0L) + (sys ?: 0L)
            }
        }
        return out
    }

    /** "2026-11-24-21-29-35", the reset time in the device's local zone. */
    private fun clockTime(s: String): Long? =
        runCatching { SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US).parse(s.trim())?.time }.getOrNull()
}

/** How privileged battery statistics are read on this device right now. */
enum class StatsAccess {
    /** The app's existing root shell. */
    ROOT,
    /** Unrooted, with DUMP and usage access granted over ADB: `dumpsys` runs as the app. */
    ADB,
    /** Neither: only public APIs and KernelPilot's own measurements. */
    NONE,
}

object BatteryStatsAccess {
    const val DUMP = "android.permission.DUMP"

    fun dumpGranted(ctx: Context) = ctx.checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED

    /**
     * BatteryStatsService.dump also runs DumpUtils.checkUsageStatsPermission: the caller must hold
     * PACKAGE_USAGE_STATS itself and the usage-stats app op must not be denied. The Settings
     * "Usage access" toggle only sets the app op, so the permission is granted over ADB too
     * (verified on an API 36 emulator: DUMP alone, or DUMP with only the app op, is refused).
     */
    fun usageStatsGranted(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED &&
            usageMode(ctx).let { it == AppOpsManager.MODE_ALLOWED || it == AppOpsManager.MODE_DEFAULT }

    /** Usage events (foreground time) need only the app op, which Settings > Usage access sets. */
    fun usageEventsAllowed(ctx: Context): Boolean = usageMode(ctx).let {
        it == AppOpsManager.MODE_ALLOWED || it == AppOpsManager.MODE_DEFAULT &&
            ctx.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
    }

    private fun usageMode(ctx: Context): Int? {
        val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            else ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
    }

    fun adbGranted(ctx: Context) = dumpGranted(ctx) && usageStatsGranted(ctx)

    /** Commands for the actual installed package, so debug and release builds both work. */
    fun adbCommands(packageName: String) = listOf(
        "adb shell pm grant $packageName $DUMP",
        "adb shell pm grant $packageName ${Manifest.permission.PACKAGE_USAGE_STATS}",
    )

    /** Runs `dumpsys` as this app; only useful once [adbGranted]. */
    suspend fun dumpAsApp(args: List<String>, timeoutMs: Long): ShellResult = runAsApp(listOf("dumpsys") + args, timeoutMs)

    /** A shell pipeline as this app, for filtering a dump on the device like the root path does. */
    suspend fun shellAsApp(command: String, timeoutMs: Long): ShellResult = runAsApp(listOf("sh", "-c", command), timeoutMs)

    private suspend fun runAsApp(command: List<String>, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        val process = runCatching { ProcessBuilder(command).redirectErrorStream(true).start() }
            .getOrElse { return@withContext ShellResult(-1, emptyList(), listOf(it.message ?: "dumpsys failed")) }
        // A pipe read can block past a coroutine deadline. Await the reader
        // separately so timeout or cancellation can still stop the process.
        val output = async {
            runCatching { process.inputStream.bufferedReader().use { it.readLines() } }
        }
        try {
            val out = withTimeoutOrNull(timeoutMs) { output.await() }?.getOrThrow()
            // The no-argument wait is interruptible on Android 7 as well.
            val code = if (out != null) withTimeoutOrNull(2_000L) { runInterruptible { process.waitFor() } } else null
            if (out == null || code == null) {
                return@withContext ShellResult(ShellResult.TIMEOUT, out.orEmpty(), listOf("Timed out after ${timeoutMs}ms"))
            }
            val denied = out.firstOrNull { it.startsWith("Permission Denial") }
            if (denied != null) ShellResult(-1, emptyList(), listOf(denied)) else ShellResult(code, out, emptyList())
        } finally {
            process.destroy()
        }
    }
}

/**
 * Battery statistics since Android's last stats reset, read once and shared by the battery
 * screens. One `--charged` report (no history section) carries the usage estimates, measured
 * times and wake lock tables; the result is reused for a minute, so tab switches cause no extra
 * dumpsys. Root is preferred; an ADB-granted DUMP permission is the unrooted alternative.
 */
class BatteryUsage(
    private val priv: Privileged,
    private val supportsUsageReport: Boolean = Build.VERSION.SDK_INT >= 31,
    private val adb: (() -> Boolean)? = null,
) {
    sealed interface Load {
        /** Neither authorized root nor the ADB grant: the only case that needs the user's setup. */
        data object NoAccess : Load
        /** Access exists but the command failed (timeout, denial, shell error). */
        data class Failed(val reason: String, val access: StatsAccess? = null) : Load
        data class Ok(val result: BatteryStatsParser.Result, val access: StatsAccess = StatsAccess.ROOT, val at: Long = 0) : Load {
            /** The report parsed but carried no per-app estimate block: an unsupported or changed format. */
            val unsupported get() = result.uids.isEmpty() && result.components.isEmpty()
        }
    }

    sealed interface History {
        data object NoAccess : History
        data object Empty : History
        data class Failed(val reason: String) : History
        data class Ok(val history: AndroidBatteryHistory.Result, val at: Long) : History
    }

    private val mutex = Mutex()
    private val historyMutex = Mutex()
    private var cached: Pair<Long, Load.Ok>? = null
    @Volatile private var cachedHistory: Pair<Long, History>? = null
    internal fun cachedHistory(): History? = cachedHistory?.second
    private val _last = MutableStateFlow<Load?>(null)
    /** The latest report outcome, so every screen describes the same capability and failure. */
    val last: StateFlow<Load?> = _last.asStateFlow()

    suspend fun access(): StatsAccess = when {
        priv.ensure() -> StatsAccess.ROOT
        adb?.invoke() == true -> StatsAccess.ADB
        else -> StatsAccess.NONE
    }

    suspend fun get(maxAgeMs: Long = 60_000): Load = mutex.withLock {
        cached?.let { (at, r) -> if (SystemClock.elapsedRealtime() - at < maxAgeMs) return@withLock r }
        readReport().also { load ->
            if (load is Load.Ok) cached = SystemClock.elapsedRealtime() to load
            _last.value = load
        }
    }

    /** The monitor consumes a report once for its snapshot and never needs the UI cache. */
    internal suspend fun readReport(): Load {
        val access = access()
        suspend fun dump(arg: String): ShellResult = when (access) {
            // Stream the report to the dedicated shell's stdout. Reprinting it as one argument to
            // printf can exceed the kernel's argument limit on Android builds with an external printf.
            StatsAccess.ROOT -> priv.runLong("dumpsys batterystats $arg", timeoutMs = 45_000)
            StatsAccess.ADB -> BatteryStatsAccess.dumpAsApp(listOf("batterystats", arg), 45_000)
            StatsAccess.NONE -> ShellResult.noRoot
        }
        if (access == StatsAccess.NONE) return Load.NoAccess
        val r = dump("--charged")
        var lines = r.out
        // Some vendor builds leave the usage estimate out of the full report.
        if (r.ok && supportsUsageReport && r.out.none { it.contains("Estimated power use (mAh)") }) {
            val usage = dump("--usage")
            if (usage.ok) lines = r.out + usage.out
        }
        return when {
            r.code == ShellResult.NO_ROOT -> Load.NoAccess
            !r.ok || r.out.isEmpty() -> Load.Failed(r.error.ifBlank { "exit ${r.code}" }, access)
            else -> {
                Load.Ok(withContext(Dispatchers.Default) { BatteryStatsParser.parse(lines) }, access, System.currentTimeMillis())
            }
        }
    }

    /**
     * Android's battery history, filtered on the device (about 1 s and a few MB on a phone with a
     * full 4 MB history buffer), parsed off the main thread and reused for [maxAgeMs].
     */
    suspend fun history(maxAgeMs: Long = 5 * 60_000): History = historyMutex.withLock {
        cachedHistory?.let { (at, h) -> if (SystemClock.elapsedRealtime() - at < maxAgeMs) return@withLock h }
        val access = access()
        val parser = AndroidBatteryHistory.Parser()
        val r = when (access) {
            StatsAccess.ROOT -> priv.stream(AndroidBatteryHistory.COMMAND, timeoutMs = 45_000, onLine = parser::accept)
            StatsAccess.ADB -> BatteryStatsAccess.shellAsApp(AndroidBatteryHistory.COMMAND, 45_000)
            StatsAccess.NONE -> return@withLock History.NoAccess
        }
        when {
            r.code == ShellResult.NO_ROOT -> History.NoAccess
            // grep returns 1 when the history contains no matching lines.
            !r.ok && (r.code != 1 || r.error.isNotBlank()) -> History.Failed(r.error.ifBlank { "exit ${r.code}" })
            else -> {
                if (access == StatsAccess.ADB) withContext(Dispatchers.Default) { r.out.forEach(parser::accept) }
                val parsed = parser.finish()
                val history = if (parsed.samples.isEmpty()) History.Empty else History.Ok(parsed, System.currentTimeMillis())
                history.also { cachedHistory = SystemClock.elapsedRealtime() to it }
            }
        }
    }

    fun invalidate() { cached = null; cachedHistory = null }
}

private const val UID_LIMIT = 300
private const val WAKE_LIMIT = 80
private const val KERNEL_LIMIT = 30

/** Cumulative counters at one moment, so any two can be subtracted for an interval. */
@Serializable
data class StatsSnapshot(
    val wall: Long,
    val elapsed: Long,
    val boot: Int,
    val statsStart: Long? = null,
    val onBatteryMs: Long? = null,
    val uids: List<UidStat> = emptyList(),
    val components: Map<String, Double> = emptyMap(),
    val appComponents: Map<String, Double> = emptyMap(),
    val wakeLocks: List<WakeStat> = emptyList(),
    val kernelWakeLocks: List<WakeStat> = emptyList(),
    val wakeupReasons: List<WakeStat> = emptyList(),
    val screenOffMs: Long? = null,
    val screenOffUptimeMs: Long? = null,
) {
    companion object {
        fun of(r: BatteryStatsParser.Result, wall: Long, elapsed: Long, boot: Int, limit: Boolean = true) = StatsSnapshot(
            wall, elapsed, boot, r.statsStart, r.onBatteryMs,
            uids = r.uids.filter { it.mah > 0 || (it.wakeMs ?: 0) > 0 || (it.cpuMs ?: 0) > 0 || (it.fgMs ?: 0) > 0 }
                .sortedByDescending { it.mah }.let { if (limit) it.take(UID_LIMIT) else it },
            components = r.components, appComponents = r.appComponents,
            wakeLocks = if (limit) r.wakeLocks.take(WAKE_LIMIT) else r.wakeLocks,
            kernelWakeLocks = if (limit) r.kernelWakeLocks.take(KERNEL_LIMIT) else r.kernelWakeLocks,
            wakeupReasons = if (limit) r.wakeupReasons.take(KERNEL_LIMIT) else r.wakeupReasons,
            screenOffMs = r.screenOffMs, screenOffUptimeMs = r.screenOffUptimeMs,
        )
    }
}

/**
 * Attribution for the span between two snapshots. When Android reset its statistics in between
 * (new start time, or counters going backwards), only the part after the reset is known, so
 * [afterReset] is set and the later snapshot is used on its own.
 */
data class Attribution(
    val from: Long,
    val to: Long,
    val afterReset: Boolean,
    /** No snapshot before the interval: the figures run from Android's own reset, not the interval start. */
    val sinceReset: Boolean,
    val uids: List<UidStat>,
    val components: Map<String, Double>,
    val appComponents: Map<String, Double>,
    val wakeLocks: List<WakeStat>,
    val kernelWakeLocks: List<WakeStat>,
    val wakeupReasons: List<WakeStat>,
) {
    val totalMah get() = uids.sumOf { it.mah }

    companion object {
        fun between(a: StatsSnapshot?, b: StatsSnapshot): Attribution {
            val reset = a != null && (b.statsStart != a.statsStart ||
                (a.onBatteryMs != null && b.onBatteryMs != null && b.onBatteryMs < a.onBatteryMs))
            if (a == null || reset) {
                return Attribution(if (reset) b.statsStart ?: a!!.wall else b.statsStart ?: b.wall, b.wall, afterReset = reset,
                    sinceReset = a == null, b.uids, b.components, b.appComponents, b.wakeLocks, b.kernelWakeLocks, b.wakeupReasons)
            }
            fun d(x: Double?, y: Double?) = ((y ?: 0.0) - (x ?: 0.0)).coerceAtLeast(0.0)
            fun d(x: Long?, y: Long?) = if (y == null) null else (y - (x ?: 0L)).coerceAtLeast(0L)
            val before = a.uids.associateBy { it.uid }
            val uids = b.uids.mapNotNull { u ->
                val p = before[u.uid]
                val delta = UidStat(u.uid, d(p?.mah, u.mah), d(p?.fgMs, u.fgMs), d(p?.bgMs, u.bgMs), d(p?.fgsMs, u.fgsMs),
                    d(p?.cachedMs, u.cachedMs), d(p?.cpuMs, u.cpuMs), d(p?.wakeMs, u.wakeMs),
                    u.wakeCount?.let { (it - (p?.wakeCount ?: 0)).coerceAtLeast(0) },
                    u.components.mapValues { (k, v) -> d(p?.components?.get(k), v) }.filterValues { it > 0 }, u.mahKnown)
                delta.takeIf { it.mah > 0 || (it.wakeMs ?: 0) > 0 || (it.cpuMs ?: 0) > 0 || (it.fgMs ?: 0) > 0 }
            }
            fun wake(x: List<WakeStat>, y: List<WakeStat>, limit: Int): List<WakeStat> {
                val old = x.associateBy { it.uid to it.name }
                // shortcut: snapshots keep only the longest [limit] entries. An entry missing from a full
                // earlier list held at most that list's shortest time, so subtracting it gives an upper bound.
                val floor = if (x.size >= limit) x.minOfOrNull { it.ms } ?: 0L else 0L
                return y.mapNotNull { w ->
                    val p = old[w.uid to w.name]
                    val before = p?.ms ?: minOf(w.ms, floor)
                    WakeStat(w.uid, w.name, (w.ms - before).coerceAtLeast(0), (w.count - (p?.count ?: 0)).coerceAtLeast(0))
                        .takeIf { it.ms > 0 }
                }.sortedByDescending { it.ms }
            }
            return Attribution(a.wall, b.wall, afterReset = false, sinceReset = false, uids.sortedByDescending { it.mah },
                b.components.mapValues { (k, v) -> d(a.components[k], v) }, b.appComponents.mapValues { (k, v) -> d(a.appComponents[k], v) },
                wake(a.wakeLocks, b.wakeLocks, WAKE_LIMIT), wake(a.kernelWakeLocks, b.kernelWakeLocks, KERNEL_LIMIT),
                wake(a.wakeupReasons, b.wakeupReasons, KERNEL_LIMIT))
        }
    }
}

/**
 * Snapshot log written by the battery monitor process (hourly and at charge boundaries) and read by
 * the UI. JSON lines, appended; pruned to [retentionMs] at most once a day.
 */
class StatsSnapshotStore(private val file: File, private val retentionMs: Long = 3 * 24 * 3_600_000L) {
    // One compact line per snapshot; absent values are simply left out.
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private var lastPrune = 0L

    @Synchronized
    fun append(s: StatsSnapshot, now: Long = System.currentTimeMillis()) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { it.write((json.encodeToString(StatsSnapshot.serializer(), s) + "\n").encodeToByteArray()) }
        if (now - lastPrune < 24 * 3_600_000L) return
        lastPrune = now
        pruneBatteryLog(file) { line -> decode(line)?.let { now - it.wall <= retentionMs } == true }
    }

    companion object {
        const val FILE = "battery_attribution.jsonl"

        private fun decode(line: String) = runCatching { AppJson.decodeFromString(StatsSnapshot.serializer(), line) }.getOrNull()

        fun read(file: File): List<StatsSnapshot> =
            runCatching { file.readLines().mapNotNull(::decode) }.getOrDefault(emptyList()).sortedBy { it.wall }

        /**
         * Snapshots bracketing [from, to]: the last one at or before [from] (else the first after it)
         * and the last one at or before [to]. Null when no useful pair exists.
         */
        fun bracket(snapshots: List<StatsSnapshot>, from: Long, to: Long): Pair<StatsSnapshot?, StatsSnapshot>? {
            val end = snapshots.lastOrNull { it.wall <= to } ?: return null
            val start = snapshots.lastOrNull { it.wall <= from } ?: snapshots.firstOrNull { it.wall in from until end.wall }
            return start to end
        }
    }
}
