package io.github.kernelpilot.monitor.recording

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.LruCache
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.monitor.Series
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class TelemetryPoint(val timeNs: Long, val values: Map<String, Double>)

internal class RecordingStore(
    context: Context, name: String = "performance_recordings.db",
) : SQLiteOpenHelper(context, name, null, 2) {
    private val changeCounter = MutableStateFlow(0L)
    val changes = changeCounter.asStateFlow()
    private val db: SQLiteDatabase by lazy {
        writableDatabase.also { database ->
            val unfinished = database.rawQuery("SELECT id FROM sessions WHERE active=1", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
            }
            unfinished.forEach { finish(database, it, null, RecordingEnd.PROCESS_ENDED, null) }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, active INTEGER NOT NULL, summary TEXT NOT NULL, source TEXT)")
        db.execSQL("CREATE TABLE frames (session INTEGER REFERENCES sessions ON DELETE CASCADE, t INTEGER, dt INTEGER, PRIMARY KEY(session,t)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX intervals ON frames(session,dt)")
        db.execSQL("CREATE TABLE coverage (session INTEGER REFERENCES sessions ON DELETE CASCADE, a INTEGER, b INTEGER, PRIMARY KEY(session,a)) WITHOUT ROWID")
        db.execSQL("CREATE TABLE telemetry (session INTEGER REFERENCES sessions ON DELETE CASCADE, t INTEGER, metrics TEXT NOT NULL, PRIMARY KEY(session,t)) WITHOUT ROWID")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.transaction {
                val rows = rawQuery("SELECT id,summary FROM sessions WHERE active=0", null).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) }
                }
                for ((id, json) in rows) {
                    val summary = runCatching { AppJson.decodeFromString<RecordingSummary>(json) }.getOrNull() ?: continue
                    val intervals = rawQuery("SELECT COUNT(dt) FROM frames WHERE session=?", args(id)).use {
                        it.moveToFirst(); it.getLong(0)
                    }
                    val updated = summary.copy(frames = summary.frames.copy(
                        low1Fps = lowFps(this, id, intervals, 0.01, 100),
                        low01Fps = lowFps(this, id, intervals, 0.001, 1000),
                    ))
                    execSQL("UPDATE sessions SET summary=? WHERE id=?", arrayOf<Any>(
                        AppJson.encodeToString(RecordingSummary.serializer(), updated), id,
                    ))
                }
            }
        }
    }

    fun begin(
        target: RecordingTarget, created: Long, device: String, monotonicNs: Long, bootNs: Long,
        cpuClusterNames: Map<String, String> = emptyMap(),
        clockStepsKhz: Map<String, List<Long>> = emptyMap(),
    ): Long = db.insertOrThrow("sessions", null, ContentValues().apply {
        put("active", 1)
        put("summary", AppJson.encodeToString(
            RecordingSummary.serializer(), RecordingSummary(0, target, created, device, monotonicNs, bootNs,
                cpuClusterNames = cpuClusterNames, clockStepsKhz = clockStepsKhz),
        ))
    })

    fun append(id: Long, batches: List<FrameBatch>, source: String?, telemetry: List<TelemetryPoint>) {
        if (batches.isEmpty() && telemetry.isEmpty()) return
        db.transaction {
            if (batches.isNotEmpty()) {
                compileStatement("UPDATE coverage SET b=? WHERE session=? AND b=?").use { merge ->
                    merge.bindLong(2, id)
                    for (batch in batches) {
                        val range = batch.coverage
                        merge.bindLong(1, range.endNs)
                        merge.bindLong(3, range.startNs)
                        if (merge.executeUpdateDelete() == 0) {
                            execSQL("INSERT INTO coverage VALUES (?,?,?)", arrayOf(id, range.startNs, range.endNs))
                        }
                    }
                }
                compileStatement("INSERT INTO frames VALUES (?,?,?)").use { stmt ->
                    stmt.bindLong(1, id)
                    for (batch in batches) for (frame in batch.frames) {
                        stmt.bindLong(2, frame.timeNs)
                        if (frame.intervalNs == null) stmt.bindNull(3) else stmt.bindLong(3, frame.intervalNs)
                        stmt.executeInsert()
                    }
                }
                if (source != null) execSQL(
                    "UPDATE sessions SET source=CASE WHEN source IS NULL THEN ? WHEN source=? THEN source ELSE 'Mixed presentation providers' END WHERE id=?",
                    arrayOf<Any>(source, source, id),
                )
            }
            for (point in telemetry) execSQL("INSERT INTO telemetry VALUES (?,?,?)", arrayOf<Any>(
                id, point.timeNs, AppJson.encodeToString(point.values)
            ))
        }
    }

    fun finish(
        id: Long, untilNs: Long, end: RecordingEnd, source: String?, clockStepsKhz: Map<String, List<Long>> = emptyMap(),
    ) {
        finish(db, id, untilNs, end, source, clockStepsKhz)
        changeCounter.update { it + 1 }
    }

    private fun finish(
        database: SQLiteDatabase, id: Long, untilNs: Long?, end: RecordingEnd, source: String?,
        clockStepsKhz: Map<String, List<Long>> = emptyMap(),
    ) {
        database.transaction {
            val header = rawQuery("SELECT summary,source FROM sessions WHERE id=? AND active=1", args(id)).use {
                if (!it.moveToFirst()) return@transaction
                AppJson.decodeFromString<RecordingSummary>(it.getString(0)).copy(id = id, source = it.getString(1))
            }
            val duration = (untilNs ?: rawQuery(
                "SELECT MAX(COALESCE((SELECT MAX(b) FROM coverage WHERE session=?),0),COALESCE((SELECT MAX(t) FROM telemetry WHERE session=?),0))",
                arrayOf(id.toString(), id.toString()),
            ).use { it.moveToFirst(); it.getLong(0) }).coerceAtLeast(0)
            for (table in listOf("frames", "telemetry")) {
                execSQL("DELETE FROM $table WHERE session=? AND t>?", arrayOf(id, duration))
            }
            execSQL("DELETE FROM coverage WHERE session=? AND a>=?", arrayOf(id, duration))
            execSQL("UPDATE coverage SET b=? WHERE session=? AND b>?", arrayOf(duration, id, duration))
            val stats = stats(database, id, duration)
            execSQL("UPDATE sessions SET active=0,summary=? WHERE id=?", arrayOf<Any>(
                AppJson.encodeToString(RecordingSummary.serializer(), header.copy(
                    durationNs = duration, end = end, source = header.source ?: source,
                    frames = stats.frames, power = stats.power, batteryDelta = stats.batteryDelta,
                    energyPerFrameMj = stats.energyPerFrameMj,
                    averages = stats.averages, peaks = stats.peaks, clockStepsKhz = header.clockStepsKhz + clockStepsKhz,
                )), id,
            ))
        }
    }

    fun delete(id: Long) {
        db.delete("sessions", "id=? AND active=0", args(id))
        savedDetails.snapshot().keys.filter { it.id == id }.forEach { savedDetails.remove(it) }
        savedFrameTimes.snapshot().keys.filter { it.id == id }.forEach { savedFrameTimes.remove(it) }
        savedDistributions.remove(id)
        changeCounter.update { it + 1 }
    }

    private val savedSessions = LruCache<Long, List<RecordingSummary>>(2)
    private data class DetailKey(val id: Long, val duration: Long, val start: Long, val end: Long)
    private val savedDetails = LruCache<DetailKey, Map<String, Series>>(6)
    private val savedFrameTimes = LruCache<DetailKey, Series>(6)
    private val savedDistributions = LruCache<Long, Distribution>(8)

    fun history(): List<RecordingSummary> {
        val revision = changeCounter.value
        return savedSessions[revision] ?: db.rawQuery(
            "SELECT summary FROM sessions WHERE active=0 ORDER BY id DESC", null,
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(AppJson.decodeFromString<RecordingSummary>(cursor.getString(0))) }
        }.also { savedSessions.put(revision, it) }
    }

    fun cachedOverview(summary: RecordingSummary, fromMs: Long, toMs: Long): Map<String, Series>? =
        savedDetails[DetailKey(summary.id, summary.durationNs, fromMs, toMs)]

    fun overview(summary: RecordingSummary, fromMs: Long, toMs: Long): Map<String, Series> =
        cachedOverview(summary, fromMs, toMs) ?: readDetails(summary, fromMs, toMs).also {
            savedDetails.put(DetailKey(summary.id, summary.durationNs, fromMs, toMs), it)
        }

    fun cachedFrameTimes(summary: RecordingSummary, fromMs: Long, toMs: Long): Series? =
        savedFrameTimes[DetailKey(summary.id, summary.durationNs, fromMs, toMs)]

    fun frameTimes(summary: RecordingSummary, fromMs: Long, toMs: Long): Series =
        cachedFrameTimes(summary, fromMs, toMs) ?: readFrameTimes(summary.id, fromMs, toMs).also {
            savedFrameTimes.put(DetailKey(summary.id, summary.durationNs, fromMs, toMs), it)
        }

    fun details(summary: RecordingSummary, fromMs: Long, toMs: Long): Map<String, Series> {
        val graphs = overview(summary, fromMs, toMs)
        val frames = frameTimes(summary, fromMs, toMs)
        return if (frames.values.any(Float::isFinite)) graphs + ("ft" to frames) else graphs
    }

    private fun readFrameTimes(id: Long, fromMs: Long, toMs: Long): Series {
        val plot = PlotSamples(fromMs, toMs, null)
        db.rawQuery("SELECT t,dt FROM frames WHERE session=? AND t BETWEEN ? AND ? ORDER BY t",
            args(id, fromMs * MILLI_NS, toMs * MILLI_NS)).use {
            while (it.moveToNext()) {
                plot.add(it.getLong(0) / MILLI_NS, if (it.isNull(1)) Double.NaN else it.getLong(1).toDouble() / MILLI_NS)
            }
        }
        return plot.series()
    }

    private fun readDetails(summary: RecordingSummary, fromMs: Long, toMs: Long): Map<String, Series> {
        val end = toMs * MILLI_NS
        val start = fromMs * MILLI_NS
        val graphs = linkedMapOf<String, PlotSamples>()
        fun add(metric: String, time: Long, value: Double, gap: Boolean = false) {
            graphs.getOrPut(metric) { PlotSamples(fromMs, toMs, gapLimitMs(metric)) }.add(time / MILLI_NS, value, gap)
        }
        fpsWindows(db, summary.id, summary.durationNs, start / SECOND_NS, (end + SECOND_NS - 1) / SECOND_NS) { time, rate ->
            add("fps", time, rate?.toDouble() ?: Double.NaN)
        }
        readTelemetry(db, summary.id, start, end) { time, values ->
            values.forEach { (key, value) ->
                if (!key.startsWith("battery.") || key == "battery.power") add(key, time, value)
            }
            if (("battery.level" in values || "battery.missing" in values) && "battery.power" !in values) add("battery.power", time, Double.NaN)
        }
        return graphs.mapValues { (_, plot) -> plot.series() }.filterValues { series -> series.values.any(Float::isFinite) }
    }

    data class Distribution(val limits: List<Int>, val counts: LongArray)

    fun distribution(id: Long): Distribution = savedDistributions[id] ?: readDistribution(id).also {
        savedDistributions.put(id, it)
    }

    private fun readDistribution(id: Long): Distribution {
        val limits = listOf(8, 12, 17, 25, 34, 50, 100)
        val clauses = limits.mapIndexed { index, ms -> "WHEN dt<=${ms * MILLI_NS} THEN $index" }.joinToString(" ")
        val counts = LongArray(limits.size + 1)
        db.rawQuery("SELECT CASE $clauses ELSE ${limits.size} END AS bin,COUNT(*) FROM frames WHERE session=? AND dt IS NOT NULL GROUP BY bin",
            args(id)).use { while (it.moveToNext()) counts[it.getInt(0)] = it.getLong(1) }
        return Distribution(limits, counts)
    }

    private data class Totals(
        val frames: FrameStats, val power: PowerStats, val batteryDelta: Double?,
        val averages: Map<String, Double>, val peaks: Map<String, Double>, val energyPerFrameMj: Double?,
    )

    private fun stats(database: SQLiteDatabase, id: Long, duration: Long): Totals {
        fun count(query: String): Long = database.rawQuery(query, args(id)).use { it.moveToFirst(); it.getLong(0) }
        val frames = count("SELECT COUNT(*) FROM frames WHERE session=?")
        val covered = count("SELECT COALESCE(SUM(b-a),0) FROM coverage WHERE session=?")
        val intervals = count("SELECT COUNT(dt) FROM frames WHERE session=?")
        fun percentile(p: Double, min: Long = 1): Double? {
            val index = percentileIndex(intervals, p, min) ?: return null
            return database.rawQuery("SELECT dt FROM frames WHERE session=? AND dt IS NOT NULL ORDER BY dt LIMIT 1 OFFSET ?",
                args(id, index)).use { if (it.moveToFirst()) it.getLong(0).toDouble() / MILLI_NS else null }
        }
        var minFps: Int? = null
        var maxFps: Int? = null
        fpsWindows(database, id, duration) { _, rate ->
            if (rate != null) {
                minFps = minOf(minFps ?: rate, rate)
                maxFps = maxOf(maxFps ?: rate, rate)
            }
        }
        val median = percentile(0.50)
        val thresholdMs = median?.let { maxOf(50.0, it * 2) }
        val long = thresholdMs?.let { threshold ->
            database.rawQuery("SELECT COUNT(*),SUM(dt) FROM frames WHERE session=? AND dt>=?",
                args(id, (threshold * MILLI_NS).toLong())).use { it.moveToFirst(); it.getLong(0) to it.getLong(1) }
        }
        val frameStats = FrameStats(
            frames, covered, minFps, maxFps, median, percentile(0.95, 20), percentile(0.99, 100), percentile(0.999, 1000),
            long?.first, long?.second?.toDouble()?.div(MILLI_NS), percentile(1.0),
            low1Fps = lowFps(database, id, intervals, 0.01, 100),
            low01Fps = lowFps(database, id, intervals, 0.001, 1000),
        )
        val integration = PowerIntegration()
        var batteryStart: Pair<Long, Double>? = null
        var batteryEnd: Pair<Long, Double>? = null
        val seconds = mutableMapOf<String, MetricAverage>()
        val peaks = mutableMapOf<String, Double>()
        readTelemetry(database, id, 0, duration) { time, values ->
            values["battery.level"]?.let { level ->
                if (batteryStart == null) batteryStart = time to level
                batteryEnd = time to level
            }
            if ("battery.level" in values || "battery.missing" in values) integration.add(time, values["battery.power"])
            values.filterKeys(::hasRecordingAverage).forEach { (key, value) ->
                seconds.getOrPut(key) { MetricAverage() }.add(time, value)
                peaks[key] = maxOf(peaks[key] ?: value, value)
            }
        }
        val start = batteryStart
        val end = batteryEnd
        val delta = if (start != null && end != null && start.first < end.first &&
            start.first <= SECOND_NS && duration - end.first <= SECOND_NS) end.second - start.second else null
        val power = integration.stats(duration)
        val from = power.fromNs
        val to = power.toNs
        val energyPerFrame = if (power.joules != null && from != null && to != null) {
            val span = database.rawQuery("SELECT 1 FROM coverage WHERE session=? AND a<=? AND b>=?", args(id, from, to))
                .use { it.moveToFirst() }
            val alignedFrames = if (span) database.rawQuery(
                "SELECT COUNT(*) FROM frames WHERE session=? AND t BETWEEN ? AND ?", args(id, from, to),
            ).use { it.moveToFirst(); it.getLong(0) } else 0
            power.joules.times(1000).div(alignedFrames).takeIf { alignedFrames > 0 }
        } else null
        return Totals(frameStats, power, delta,
            seconds.mapNotNull { (key, metric) -> metric.average()?.let { key to it } }.toMap(), peaks, energyPerFrame)
    }

    private fun readTelemetry(
        database: SQLiteDatabase, id: Long, start: Long, end: Long, block: (Long, Map<String, Double>) -> Unit,
    ) = database.rawQuery("SELECT t,metrics FROM telemetry WHERE session=? AND t BETWEEN ? AND ? ORDER BY t",
        args(id, start, end)).use { while (it.moveToNext()) block(it.getLong(0), AppJson.decodeFromString(it.getString(1))) }

    private fun fpsWindows(
        database: SQLiteDatabase, id: Long, duration: Long, fromSecond: Long = 0, toSecond: Long = duration / SECOND_NS,
        accept: (Long, Int?) -> Unit,
    ) {
        if (toSecond <= fromSecond) return
        val value = arrayOf(id.toString(), (fromSecond * SECOND_NS).toString(), (toSecond * SECOND_NS).toString())
        database.rawQuery("SELECT a,b FROM coverage WHERE session=? AND b>? AND a<? ORDER BY a", value).use { coverage ->
            database.rawQuery(
                "SELECT t/$SECOND_NS AS bin,COUNT(*) FROM frames WHERE session=? AND t>=? AND t<? GROUP BY bin ORDER BY bin",
                value,
            ).use { presents -> scanWindows(coverage, presents, fromSecond, minOf(toSecond, duration / SECOND_NS), accept) }
        }
    }

    private fun scanWindows(coverage: Cursor, presents: Cursor, from: Long, to: Long, accept: (Long, Int?) -> Unit) {
        var span = coverage.moveToNext()
        var frames = presents.moveToNext()
        for (bin in from until to) {
            val start = bin * SECOND_NS
            val end = start + SECOND_NS
            while (span && coverage.getLong(1) <= start) span = coverage.moveToNext()
            while (frames && presents.getLong(0) < bin) frames = presents.moveToNext()
            val known = span && coverage.getLong(0) <= start && coverage.getLong(1) >= end
            accept(start + SECOND_NS / 2, if (!known) null else if (frames && presents.getLong(0) == bin) presents.getInt(1) else 0)
        }
    }

    private fun lowFps(database: SQLiteDatabase, id: Long, intervals: Long, fraction: Double, min: Long): Double? {
        val sample = lowSampleCount(intervals, fraction, min) ?: return null
        val totalNs = database.rawQuery(
            "SELECT SUM(dt) FROM (SELECT dt FROM frames WHERE session=? AND dt IS NOT NULL ORDER BY dt DESC LIMIT ?)",
            args(id, sample),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else 0L }
        return if (totalNs > 0) sample.toDouble() * SECOND_NS / totalNs else null
    }

    private fun args(vararg numbers: Long) = numbers.map(Long::toString).toTypedArray()

    private inline fun SQLiteDatabase.transaction(block: SQLiteDatabase.() -> Unit) {
        beginTransaction()
        try {
            block()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }
}

internal fun hasRecordingAverage(key: String): Boolean =
    key.startsWith("freq.") || key.startsWith("temp.") || key == "rate.memory" || key.startsWith("bandwidth.")

private class MetricAverage {
    private var previousTime = -1L
    private var previous = 0.0
    private var integral = 0.0
    private var covered = 0L

    fun add(time: Long, value: Double) {
        val elapsed = time - previousTime
        if (previousTime >= 0 && elapsed in 1..3 * SECOND_NS) {
            integral += (previous + value) * elapsed / 2
            covered += elapsed
        }
        previous = value
        previousTime = time
    }

    fun average(): Double? = when {
        covered > 0 -> integral / covered
        previousTime >= 0 -> previous
        else -> null
    }
}

private fun gapLimitMs(metric: String): Long = if (metric == "fps") 1500 else 3000

/** Retain extrema and their original positions in each bucket. Raw timestamps stay in SQLite. */
internal class PlotSamples(from: Long, to: Long, private val gapLimit: Long?) {
    private data class Sample(val time: Long, val value: Float, val gap: Boolean, val order: Int)
    private val width = ((to - from) / 400L).coerceAtLeast(1)
    private val values = ArrayList<Sample>()
    private var bucket = Long.MIN_VALUE
    private var first: Sample? = null
    private var last: Sample? = null
    private var min: Sample? = null
    private var max: Sample? = null
    private var wasFinite: Boolean? = null
    private var previous = Long.MIN_VALUE / 2
    private var sequence = 0

    fun add(time: Long, value: Double, gap: Boolean = false) {
        val sample = Sample(time, value.toFloat(), gap || gapLimit?.let { time - previous > it } == true, sequence++)
        val key = time / width
        val finite = sample.value.isFinite()
        // Flush at every real discontinuity, even when both sides land in one bucket.
        if (key != bucket || sample.gap || wasFinite != finite) {
            flush()
            bucket = key
        }
        if (first == null) first = sample
        last = sample
        if (finite) {
            if (min?.let { it.value <= sample.value } != true) min = sample
            if (max?.let { it.value >= sample.value } != true) max = sample
        }
        wasFinite = finite
        previous = time
    }

    private fun flush() {
        listOfNotNull(first, last, min, max).distinctBy { it.order }.sortedBy { it.order }.forEach { values.add(it) }
        first = null
        last = null
        min = null
        max = null
    }

    fun series(): Series {
        flush()
        return Series(LongArray(values.size) { values[it].time }, FloatArray(values.size) { values[it].value },
            BooleanArray(values.size) { values[it].gap })
    }
}
