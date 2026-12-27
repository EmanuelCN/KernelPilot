package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.LongArraySerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** How a node's text is interpreted, validated and displayed. */
enum class ValueKind {
    /** Frequency in the node's native unit; see [freqToKhz]. */
    FREQ,
    INT,
    /** 0/1 switch (shown as Enabled/Disabled). */
    BOOL,
    /** Plain value picked from a list read from another node. */
    CHOICE,
    /** "[current] a b" style node; the list and current value come from the node itself. */
    BRACKET,
    TEXT,
    KIB,
    BYTES,
    MS,
    NS,
    CPULIST,
}

/** Custom write logic for settings that are not a single node write (zram, props, hotplug ...). */
fun interface Writer {
    suspend fun write(io: KernelIo, spec: TunableSpec, value: String): WriteOutcome
}

/** Unit of a FREQ node. cpufreq is kHz by ABI; GPU/bus drivers vary, so AUTO decides by magnitude. */
enum class FreqUnit { KHZ, AUTO, HZ }

/** Custom read for settings whose value is not a node's text (e.g. zram swap state). */
fun interface Reader {
    suspend fun read(io: KernelIo): String?
}

/**
 * A discovered, semantically identified setting. [id] is what gets persisted for profiles
 * and apply-on-boot, never the path alone, so saved values are re-resolved and re-validated
 * against the running kernel.
 */
@Serializable
data class TunableSpec(
    val id: String,
    val path: String,
    val label: String,
    val kind: ValueKind,
    val group: String = "",
    val choicesPath: String? = null,
    val staticChoices: List<String> = emptyList(),
    val valueLabels: Map<String, String> = emptyMap(),
    @Serializable(with = TunableRangeSerializer::class) val range: LongRange? = null,
    /** Boot/profile apply order; lower goes first. */
    val order: Int = 500,
    val note: String? = null,
    /** For FREQ min/max pairs: id of the partner limit and whether this is the max side. */
    val pairId: String? = null,
    val isMax: Boolean = false,
    @Transient val writer: Writer? = null,
    @Transient val reader: Reader? = null,
    val freqUnit: FreqUnit = FreqUnit.AUTO,
    val bandwidthClock: BandwidthClock? = null,
    /** Explicitly known to be read-only (still shown for information). */
    val readOnly: Boolean = false,
    val readDependencies: List<String> = emptyList(),
    /** Show an inline switch when the kernel reports this choice and exactly one alternative. */
    val switchOnChoice: String? = null,
    /** Found from metadata only: its read handler is not source-verified, so it is read only on request. */
    val deferred: Boolean = false,
    /** Setting can be included in boot or profile automation. */
    val allowBoot: Boolean = true,
    val writeOnly: Boolean = false,
    /** Check whether the custom writer can access this path before offering changes. */
    val requiresWritablePath: Boolean = false,
) {
    override fun equals(other: Any?) = other is TunableSpec && other.id == id && other.path == path
    override fun hashCode() = id.hashCode() * 31 + path.hashCode()
}

private object TunableRangeSerializer : KSerializer<LongRange> {
    private val delegate = LongArraySerializer()
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: LongRange) =
        encoder.encodeSerializableValue(delegate, longArrayOf(value.first, value.last))
    override fun deserialize(decoder: Decoder): LongRange {
        val bounds = decoder.decodeSerializableValue(delegate)
        require(bounds.size == 2)
        return bounds[0]..bounds[1]
    }
}

enum class Availability { WRITABLE, READ_ONLY, NEEDS_ROOT, UNREADABLE, DEFERRED, REFRESHING }

/** A spec plus its live state. */
data class Tunable(
    val spec: TunableSpec,
    val raw: String?,
    val value: String?,
    val choices: List<String>,
    val availability: Availability,
) {
    val display: String get() = displayValue(spec, value)
    val canApplyOnBoot: Boolean get() = spec.allowBoot && !spec.deferred &&
        NodePolicy.allowsBoot(spec.path) && availability == Availability.WRITABLE &&
        value != null && !value.contains('\n') && !value.contains('\u0000') &&
        (spec.id != XiaomiThermalProfiles.tunableId || choices.isEmpty() || value in choices) &&
        (spec.range?.let { range -> value.toLongOrNull()?.let { it in range } == true } ?: true)

    fun showsBootControl(armed: Boolean): Boolean =
        canApplyOnBoot || armed && (spec.allowBoot || !spec.readOnly)

    fun displayChoice(v: String) = displayValue(spec, v)
}

/** A FREQ value of this spec in kHz. */
fun TunableSpec.khz(v: Long): Long = bandwidthClock?.khz(v) ?: when (freqUnit) {
    FreqUnit.KHZ -> v
    FreqUnit.HZ -> v / 1000
    FreqUnit.AUTO -> freqToKhz(v)
}

/**
 * Saved values are raw node values (what the user picked). Builds before this fix saved GPU
 * frequencies as normalised kHz readback (585000 for a Hz node listing 585000000). Such a value is
 * mapped back only when exactly one supported raw value means the same frequency; anything else
 * is returned unchanged and validation decides.
 */
fun TunableSpec.migrateSaved(value: String): String {
    if (kind != ValueKind.FREQ || freqUnit != FreqUnit.AUTO || staticChoices.isEmpty() || value in staticChoices) return value
    val khz = value.trim().toLongOrNull() ?: return value
    if (freqToKhz(khz) != khz) return value // not a kHz-magnitude value
    return staticChoices.filter { c -> c.toLongOrNull()?.let { freqToKhz(it) == khz && it != khz } == true }.singleOrNull() ?: value
}

/** Normalises any frequency reading (Hz, kHz or MHz) to kHz by magnitude. Covers 1 MHz .. 10 GHz. */
fun freqToKhz(v: Long): Long = when {
    v >= 10_000_000L -> v / 1000      // Hz
    v >= 10_000L -> v                 // kHz
    else -> v * 1000                  // MHz
}

fun displayValue(spec: TunableSpec, v: String?): String {
    if (v == null) return "Unavailable"
    spec.valueLabels[v]?.let { return it }
    return when (spec.kind) {
        ValueKind.FREQ -> v.trim().toLongOrNull()?.let { Format.mhzFromKhz(spec.khz(it), exact = spec.bandwidthClock != null) } ?: v
        ValueKind.BOOL -> when (v.trim()) { "0", "N", "n" -> "Disabled"; "1", "Y", "y" -> "Enabled"; else -> v }
        ValueKind.KIB -> v.toLongOrNull()?.let { "$it KiB" } ?: v
        ValueKind.BYTES -> v.toLongOrNull()?.let { Format.mib(it) } ?: v
        ValueKind.MS -> "$v ms"
        ValueKind.NS -> "$v ns"
        else -> v
    }
}

sealed interface Validation {
    data object Ok : Validation
    data class Invalid(val reason: String) : Validation
}

/** Loads, validates and applies tunables. */
class TunableRepository(val io: KernelIo) {
    // Boot apply and the accessibility service share this repository. A delayed boot
    // request must become the restore target if an app already owns the selector.
    private val thermalLock = Mutex()
    private var thermalOverride = false
    private var deferredThermal: String? = null

    internal suspend fun <T> thermalTransition(
        originals: MutableMap<String, Pair<TunableSpec, String>>,
        block: suspend () -> T,
    ): T = thermalLock.withLock {
        val id = XiaomiThermalProfiles.tunableId
        deferredThermal?.let { value ->
            originals[id]?.let { originals[id] = it.first to value }
            deferredThermal = null
        }
        try {
            block()
        } finally {
            thermalOverride = id in originals
        }
    }

    /** Read live values and capabilities together with discovery inside a [KernelIo.batch]. */
    suspend fun load(specs: List<TunableSpec>, extra: Collection<String> = emptyList()): List<Tunable> = io.batch {
        withContext(Dispatchers.IO) {
            if (specs.isEmpty()) return@withContext emptyList()
            val live = specs.filterNot { it.deferred }
            val paths = (live.flatMap { spec ->
                listOfNotNull(spec.path.takeUnless { spec.writeOnly }, spec.choicesPath) + spec.readDependencies
            } + extra).distinct()
            val (waltPaths, otherPaths) = paths.partition(Sched::isWaltParameter)
            val values = HashMap(io.readMany(otherPaths, classified = true))
            if (waltPaths.isNotEmpty()) values.putAll(io.readMany(waltPaths, bounded = true, classified = true))
            live.forEach { s -> s.reader?.let { values[s.path + "#" + s.id] = it.read(io) } }
            var checkThermal = false
            val writable = io.writable(live.mapNotNull {
                when {
                    it.readOnly -> null
                    it.id == XiaomiThermalProfiles.tunableId -> { checkThermal = true; null }
                    it.writer == null || it.writeOnly || it.requiresWritablePath -> it.path
                    else -> null
                }
            })
            val thermalWritable = checkThermal && io.isXiaomiThermalProfileWritable()
            specs.map { s ->
                val raw = if (s.reader != null) values[s.path + "#" + s.id] else values[s.path]
                val canWrite = if (s.id == XiaomiThermalProfiles.tunableId) thermalWritable else s.path in writable
                build(s, raw, values[s.choicesPath], canWrite)
            }
        }
    }

    /** Builds rows for a cold entry from KernelIo's restricted prefetch context. */
    internal suspend fun preview(specs: List<TunableSpec>): List<Tunable> {
        val readable = specs.filter { !it.deferred && !it.writeOnly && it.reader == null }
        val paths = readable.flatMap { listOfNotNull(it.path, it.choicesPath) }.distinct()
        val values = io.readMany(paths, bounded = true, classified = true)
        return specs.map { spec ->
            val raw = values[spec.path].takeUnless { spec.deferred || spec.writeOnly || spec.reader != null }
            build(spec, raw, values[spec.choicesPath], false).copy(availability = Availability.REFRESHING)
        }
    }

    private fun build(s: TunableSpec, raw: String?, choicesRaw: String?, writable: Boolean): Tunable {
        val (value, choices) = when (s.kind) {
            ValueKind.BRACKET -> Parse.bracketChoice(raw)
            else -> raw?.trim() to (if (s.choicesPath != null) Parse.words(choicesRaw) else s.staticChoices)
        }
        val availability = when {
            s.deferred -> Availability.DEFERRED
            s.writeOnly && !io.priv.isRoot -> Availability.NEEDS_ROOT
            s.writeOnly -> if (writable && s.writer != null) Availability.WRITABLE else Availability.UNREADABLE
            raw == null -> if (io.priv.isRoot) Availability.UNREADABLE else Availability.NEEDS_ROOT
            s.readOnly -> Availability.READ_ONLY
            s.writer != null && !s.requiresWritablePath -> if (io.priv.isRoot) Availability.WRITABLE else Availability.NEEDS_ROOT
            writable -> Availability.WRITABLE
            !io.priv.isRoot -> Availability.NEEDS_ROOT
            else -> Availability.READ_ONLY
        }
        val sortedChoices = if (s.kind == ValueKind.FREQ) choices.distinct().sortedBy { it.toLongOrNull() ?: 0 } else choices
        return Tunable(s, raw, value, sortedChoices, availability)
    }

    suspend fun loadManual(spec: TunableSpec, requireWriteMode: Boolean = false): Pair<Tunable?, ReadIssue?> {
        val (raw, issue, modeWritable) = io.readManual(spec.path, checkMode = requireWriteMode)
        val item = raw?.let {
            val choices = spec.choicesPath?.let { path -> io.readUnverified(path).first }
            val readOnly = spec.readOnly || it.contains('\n') ||
                (Gpu.isKgslPopp(spec.path) && !Gpu.poppWritable(io, spec.path))
            val writable = !readOnly && if (requireWriteMode) modeWritable else spec.path in io.writable(listOf(spec.path))
            build(spec.copy(deferred = false, allowBoot = spec.allowBoot && NodePolicy.allowsBoot(spec.path),
                readOnly = readOnly), it, choices, writable)
        }
        return item to issue
    }

    suspend fun applyManual(t: Tunable, value: String): WriteOutcome = onLane(Lane.INTERACTIVE) {
        if (t.availability != Availability.WRITABLE || io.guard.quarantined(t.spec.path))
            return@onLane WriteOutcome.Failed("Read a writable value first")
        when (val validation = validate(t, value)) {
            is Validation.Invalid -> WriteOutcome.Failed(validation.reason)
            Validation.Ok -> io.write(t.spec.path, value.trim(), manualReadback = true)
        }
    }

    fun validate(t: Tunable, value: String): Validation {
        val v = value.trim()
        if (v.isEmpty()) return Validation.Invalid("Value is empty")
        if (v.length > 4096 || v.any { it == '\n' || it == '\u0000' }) return Validation.Invalid("Value must be a single line")
        if (t.choices.isNotEmpty() && t.spec.kind in setOf(ValueKind.FREQ, ValueKind.CHOICE, ValueKind.BRACKET) && v !in t.choices)
            return Validation.Invalid("Not a supported value")
        when (t.spec.kind) {
            ValueKind.FREQ, ValueKind.INT, ValueKind.KIB, ValueKind.BYTES, ValueKind.MS, ValueKind.NS ->
                v.toLongOrNull() ?: return Validation.Invalid("Must be a whole number")
            ValueKind.BOOL -> if (v !in setOf("0", "1", "Y", "N")) return Validation.Invalid("Must be 0 or 1")
            ValueKind.CPULIST -> if (Parse.cpuList(v).isEmpty()) return Validation.Invalid("Use a CPU list like 0-3,6")
            else -> {}
        }
        t.spec.range?.let { r -> val n = v.toLongOrNull(); if (n != null && n !in r) return Validation.Invalid("Must be between ${r.first} and ${r.last}") }
        return Validation.Ok
    }

    /** Imported automation needs evidence from the target for choices and frequency units. */
    internal fun validatePortable(t: Tunable, value: String, boot: Boolean = false): Validation {
        if (t.availability != Availability.WRITABLE || t.value == null ||
            !NodePolicy.allowsBoot(t.spec.path) || t.spec.deferred || t.spec.writeOnly ||
            io.guard.quarantined(t.spec.path)) return Validation.Invalid("Interface unavailable or read-only")
        // Numeric thermal IDs are ROM-specific. Require a matching entry for boot imports.
        if (boot && t.spec.id == XiaomiThermalProfiles.tunableId && value !in t.choices)
            return Validation.Invalid("Target does not advertise this thermal profile")
        val verified = when (t.spec.kind) {
            ValueKind.CHOICE, ValueKind.BRACKET, ValueKind.TEXT -> t.choices.isNotEmpty() && value in t.choices
            ValueKind.FREQ -> t.choices.isNotEmpty() && value in t.choices ||
                t.choices.isEmpty() && t.spec.range != null
            ValueKind.CPULIST -> false // A list of source CPU indices has no portable topology mapping.
            ValueKind.INT, ValueKind.KIB, ValueKind.BYTES, ValueKind.MS, ValueKind.NS ->
                !boot || t.spec.range != null || value in t.choices
            ValueKind.BOOL -> true
        }
        if (!verified) return Validation.Invalid("Target does not advertise this value")
        return validate(t, value)
    }

    /** Validates against fresh kernel state, writes, and reports the effective value. */
    suspend fun apply(spec: TunableSpec, value: String): WriteOutcome = onLane(Lane.INTERACTIVE) { io.fresh { applyFresh(spec, value) } }

    private suspend fun applyFresh(
        spec: TunableSpec, value: String, perApp: Boolean = false, portable: Boolean = false,
        boot: Boolean = false,
    ): WriteOutcome {
        if (spec.deferred) return WriteOutcome.Failed("Read the current value first")
        val fresh = load(listOf(spec)).first()
        if (spec.readOnly) return WriteOutcome.Failed("Kernel interface is read-only")
        if (spec.writeOnly && fresh.availability != Availability.WRITABLE || fresh.raw == null && spec.writer == null)
            return WriteOutcome.Failed("Interface not present or writable on this kernel")
        if (fresh.availability != Availability.WRITABLE && (spec.requiresWritablePath || perApp) ||
            fresh.availability == Availability.READ_ONLY && spec.writer == null)
            return WriteOutcome.Failed("Kernel interface is read-only or unavailable")
        if (perApp && Block.isSchedulerId(spec.id) && fresh.choices.size < 2)
            return WriteOutcome.Failed("No selectable I/O schedulers")
        when (val v = if (portable) validatePortable(fresh, value, boot) else validate(fresh, value)) {
            is Validation.Invalid -> return WriteOutcome.Failed(v.reason)
            Validation.Ok -> {}
        }
        if (perApp && fresh.value == value.trim()) return WriteOutcome.Applied(fresh.value)
        fun verified(outcome: WriteOutcome) =
            if (perApp && outcome is WriteOutcome.Applied && outcome.effective == null)
                WriteOutcome.Failed("Could not verify the effective value") else outcome
        spec.writer?.let { return verified(it.write(io, spec, value.trim())) }
        val normalize: (String) -> String = when (spec.kind) {
            ValueKind.BRACKET -> { s -> Parse.bracketChoice(s).first ?: s.trim() }
            ValueKind.FREQ -> { s -> if (spec.bandwidthClock != null) s.trim() else s.trim().toLongOrNull()?.let { spec.khz(it).toString() } ?: s.trim() }
            ValueKind.CPULIST -> { s -> Parse.toCpuList(Parse.cpuList(s)) }
            else -> { s -> s.trim() }
        }
        return verified(io.write(spec.path, value.trim(), normalize = normalize))
    }

    /**
     * Applies many saved values in dependency order. Frequency pairs are ordered so the
     * kernel never sees min > max: when the new min exceeds the current max, max goes first.
     */
    suspend fun applyAll(
        entries: List<Pair<TunableSpec, String>>,
        includeManual: Boolean = false,
        perApp: Boolean = false,
        portableIds: Set<String> = emptySet(),
        onThermalDeferred: () -> Unit = {},
        onResult: (TunableSpec, WriteOutcome) -> Unit = { _, _ -> },
    ) {
        val automatic = entries.filter { (spec, _) -> spec.allowBoot &&
            !spec.readOnly && (!spec.deferred || includeManual) && NodePolicy.allowsBoot(spec.path) }
        suspend fun write(spec: TunableSpec, value: String) = onLane(Lane.INTERACTIVE) {
            io.fresh { applyFresh(spec, value, perApp, portable = spec.id in portableIds, boot = includeManual) }
        }
        suspend fun bootThermal(spec: TunableSpec, value: String) = thermalLock.withLock {
            if (!thermalOverride) return@withLock write(spec, value)
            val item = io.fresh { load(listOf(spec)).single() }
            val valid = if (spec.id in portableIds) validatePortable(item, value, boot = true) else validate(item, value)
            when {
                item.availability != Availability.WRITABLE -> WriteOutcome.Failed("Thermal selector is unavailable")
                valid is Validation.Invalid -> WriteOutcome.Failed(valid.reason)
                else -> {
                    deferredThermal = value
                    onThermalDeferred()
                    null
                }
            }
        }
        val byId = automatic.associateBy { it.first.id }
        val done = HashSet<String>()
        for ((spec, value) in automatic.sortedBy { it.first.order }) {
            if (spec.id in done) continue
            val partner = spec.pairId?.let { byId[it] }
            if (partner != null && spec.kind == ValueKind.FREQ && partner.first.id !in done) {
                val (maxE, minE) = if (spec.isMax) (spec to value) to partner else partner to (spec to value)
                val maxSpec = maxE.first
                val curMax = io.fresh {
                    val reader = maxSpec.reader
                    if (reader != null) reader.read(io) else io.read(maxSpec.path)
                }?.toLongOrNull()?.let(maxSpec::khz)
                val newMin = minE.second.toLongOrNull()?.let { minE.first.khz(it) }
                val newMax = maxE.second.toLongOrNull()?.let(maxSpec::khz)
                if ((minE.first.id in portableIds || maxSpec.id in portableIds) &&
                    newMin != null && newMax != null && newMin > newMax) {
                    for ((s, _) in listOf(minE, maxE)) {
                        onResult(s, WriteOutcome.Failed("Minimum frequency exceeds maximum"))
                        done += s.id
                    }
                    continue
                }
                val order = if (curMax != null && newMin != null && newMin > curMax) listOf(maxE, minE) else listOf(minE, maxE)
                for ((s, v) in order) { onResult(s, write(s, v)); done += s.id }
            } else {
                val output = if (spec.deferred) {
                    val verified = if (spec.id in portableIds || io.guard.quarantined(spec.path)) null
                        else loadManual(spec, requireWriteMode = spec.id.startsWith("custom:")).first
                    if (verified?.canApplyOnBoot == true) applyManual(verified, value)
                    else WriteOutcome.Failed("Could not verify a writable value")
                } else if (includeManual && spec.id == XiaomiThermalProfiles.tunableId) bootThermal(spec, value)
                else write(spec, value)
                if (output != null) onResult(spec, output)
                done += spec.id
            }
        }
    }
}
