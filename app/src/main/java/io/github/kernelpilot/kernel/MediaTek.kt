package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.parse.Parse
import kotlinx.coroutines.delay

/** Controls whose read/write contracts have been checked against public MediaTek drivers. */
object MediaTek {
    internal val hal = listOf("/sys/kernel/ged/hal", "/sys/kernel/debug/ged/hal", "/d/ged/hal")
    internal const val OPP = "/proc/gpufreqv2/gpu_working_opp_table"
    internal const val STACK_OPP = "/proc/gpufreqv2/stack_working_opp_table"
    internal const val LIMIT_TABLE = "/proc/gpufreqv2/limit_table"
    private const val FIX = "/proc/gpufreqv2/fix_target_opp_index"
    internal const val LEGACY_OPP = "/proc/gpufreq/gpufreq_opp_dump"
    private const val LEGACY_FIX = "/proc/gpufreq/gpufreq_opp_freq"
    internal const val GED_BRIDGE = "/proc/ged"
    internal const val BOTTOM_KHZ = "/sys/module/ged/parameters/gpu_bottom_freq"
    private const val FLOOR_KHZ = "/sys/module/ged/parameters/gpu_cust_boost_freq"
    private const val CAP_KHZ = "/sys/module/ged/parameters/gpu_cust_upbound_freq"
    private val frequencyNodes = listOf(OPP, STACK_OPP, FIX, LEGACY_OPP, LEGACY_FIX, BOTTOM_KHZ, FLOOR_KHZ, CAP_KHZ)
    private const val FBT = "/sys/kernel/fpsgo/fbt/enable_ceiling"
    private const val PPM = "/proc/ppm/enabled"
    private const val POLICIES = "/proc/ppm/policy_status"
    private val fpsgo = listOf("/sys/kernel/fpsgo/common/force_onoff", "/sys/kernel/debug/fpsgo/common/force_onoff")
    private val policyRow = Regex("""^\[(\d+)\]\s+(PPM_POLICY_[A-Z0-9_]+):\s+(enabled|disabled)$""")
    private val kpi = "/sys/module/ged/parameters/is_GED_KPI_enabled"
    private const val TIMER_BASED_EMU = "/sys/module/ged/parameters/g_gpu_timer_based_emu"
    private val forceLoadingBase = hal.map { "$it/force_loading_base" }
    private val dcs = hal.map { "$it/dcs_mode" }
    private val floors = hal.map { "$it/custom_boost_gpu_freq" }
    private val caps = hal.map { "$it/custom_upbound_gpu_freq" }
    private val counts = hal.map { "$it/total_gpu_freq_level_count" }
    private val oppRow = Regex("""^\[\s*(\d+)\]\s+freq\s*[:=]\s*(\d+),""")
    private val fixedRow = Regex("""^\[GPUFREQ-DEBUG\] fix(?:ed)? (?:GPU )?OPP index: (\d+)$""")
    private val dualFixedRow = Regex("""^\[GPUFREQ-DEBUG\] fix GPU/STACK OPP index: \d+/(\d+)$""")
    private val legacyFixedKhz = Regex("""(?m)^(?:\[\s*\d+\]\s+)?freq\s*=\s*(\d+)(?:,|$)""")
    private val legacyFixedHeaders = listOf("Keeping OPP frequency is", "[GPU-DVFS] fixed OPP is", "gpufreq keep opp frequency")
    private val dcsCode = Regex("""(?m)^\[\d+\] Achieve \d+/\d+ Freq --> ([1-9]\d*)$""")

    internal fun workingOpps(raw: String?): Map<String, Long> = raw.orEmpty().lineSequence().mapNotNull { line ->
        val match = oppRow.find(line.trim()) ?: return@mapNotNull null
        val index = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        val freq = match.groupValues[2].toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        index.toString() to freq
    }.toMap()

    // Some GED drivers append command history after the requested index.
    private fun gedIndex(raw: String?): String? = raw?.lineSequence()?.firstOrNull()?.trim()
        ?.toIntOrNull()?.takeIf { it >= 0 }?.toString()

    private fun gedBool(raw: String?): String? = when (raw?.trim()) {
        "Y", "1" -> "1"
        "N", "0" -> "0"
        else -> null
    }

    private fun forceLoadingBaseState(raw: String?): String? = when (raw?.lineSequence()?.firstOrNull()?.trim()) {
        "force_loading_base is enabled" -> "1"
        "force_loading_base is disabled",
        "force_loading_base & MFRC dvfs policy is disabled" -> "0"
        else -> null
    }

    private fun forceLoadingBaseEnableInput(raw: String?): String? = when (raw?.lineSequence()?.firstOrNull()?.trim()) {
        "force_loading_base is disabled" -> "1"
        "force_loading_base & MFRC dvfs policy is disabled" -> "256"
        else -> null
    }

    private fun fixedIndex(raw: String?): String? = when (val text = raw?.trim()) {
        "[GPUFREQ-DEBUG] fix OPP index is disabled",
        "[GPUFREQ-DEBUG] fix GPU OPP index is disabled",
        "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled",
        "[GPUFREQ-DEBUG] fixed OPP index is disabled" -> "-1"
        else -> text?.let {
            (fixedRow.matchEntire(it) ?: dualFixedRow.matchEntire(it))?.groupValues?.get(1)?.toIntOrNull()?.toString()
        }
    }

    private fun legacyFixed(raw: String?): String? {
        val text = raw?.trim() ?: return null
        val header = text.lineSequence().first()
        return when {
            legacyFixedHeaders.any { "$it disabled" == header } -> "-1"
            legacyFixedHeaders.any { "$it enabled" == header } -> legacyFixedKhz.find(text)?.groupValues?.get(1)
            else -> null
        }
    }

    private fun fixedOppConflict(values: Map<String, String?>): WriteOutcome.Failed? {
        val states = listOfNotNull(
            values[FIX]?.let { fixedIndex(it) ?: "" },
            values[LEGACY_FIX]?.let { legacyFixed(it) ?: "" },
        )
        return when {
            "" in states -> WriteOutcome.Failed("Could not verify whether the GPU frequency is fixed")
            states.any { it != "-1" } -> WriteOutcome.Failed("Release the fixed GPU frequency first")
            else -> null
        }
    }

    private fun dcsState(raw: String?): String? = when (raw?.lineSequence()?.firstOrNull()?.trim()) {
        "DCS Policy is enable", "DCS Policy is enabled" -> "1"
        "DCS Policy is disabled" -> "0"
        else -> null
    }

    private fun fbtState(raw: String?): String? = raw?.trim()?.toUIntOrNull(16)?.let { (it and 1u).toString() }

    private fun fpsgoMode(raw: String?): String? = when (raw?.trim()) {
        "free", "2" -> "2"
        "force on", "1" -> "1"
        "force off", "0" -> "0"
        else -> null
    }

    private fun ppmState(raw: String?): String? = when (raw?.trim()) {
        "ppm is enabled" -> "1"
        "ppm is disabled" -> "0"
        else -> null
    }

    private data class Policy(val index: String, val name: String, val enabled: String)

    private fun policies(raw: String?) = raw.orEmpty().lineSequence().mapNotNull { line ->
        val row = policyRow.matchEntire(line.trim()) ?: return@mapNotNull null
        val index = row.groupValues[1].toIntOrNull()?.toString() ?: return@mapNotNull null
        Policy(index, row.groupValues[2], if (row.groupValues[3] == "enabled") "1" else "0")
    }.toList()

    internal val sharedPaths = listOf(FBT) + fpsgo
    private val ppmPaths = listOf(PPM, POLICIES)

    suspend fun ppmAvailable(io: KernelIo): Boolean = io.scan(ppmPaths, limit = 1).isNotEmpty()

    suspend fun specs(io: KernelIo, includeGpu: Boolean = true): List<TunableSpec> = io.batch {
        val gpuPaths = if (includeGpu) frequencyNodes + kpi + TIMER_BASED_EMU + forceLoadingBase + dcs + floors + caps + counts else emptyList()
        val paths = sharedPaths + gpuPaths
        val raw = io.readMany(paths)
        val writable = io.writable(paths.filter { raw[it] != null })
        val specs = mutableListOf<TunableSpec>()
        val modernOpps = orderedOpps(v2Table(raw))
        val modernLimits = if (io.priv.isRoot && modernOpps.isNotEmpty()) readLimiters(io) else emptyList()
        val independentFloor = if (modernLimits.manualFloor(modernOpps) != null)
            modernFloorSpec(modernOpps, raw[STACK_OPP] != null, LIMIT_TABLE in io.writable(listOf(LIMIT_TABLE)))
        else null
        fixedSpec(raw, writable)?.let(specs::add)
        if ((frequencyNodes + counts).any { raw[it] != null }) {
            powerPolicySpec(io)?.let(specs::add)
        }
        fun capTable(values: Map<String, String?>, index: Int): Map<String, Long> {
            // Dual-buck GED caps use TARGET_DEFAULT (STACK), even when both tables have
            // the same number of levels. Only fall back to GPU indices on older layouts.
            val table = gedTable(values, index)
            if (table.isEmpty() && modernLimits.hasGoyaLimiters()) {
                val gpu = orderedOpps(values[OPP])
                if (gpu.isNotEmpty() && values[counts[index]]?.toIntOrNull() == gpu.size) return gpu
            }
            return table
        }
        val hasGedBridge = v2Table(raw) == null && io.hasGedHelper && io.exists(GED_BRIDGE)
        val floorIndex = floors.indices.firstOrNull { i ->
            val table = floorTable(raw, i)
            table.isNotEmpty() && (
                floors[i] in writable ||
                    io.priv.isRoot && hasSegmentIndexedFloor(raw, i) ||
                    hasGedBridge && bottomFloorKey(raw[BOTTOM_KHZ], table) != null
                )
        }
        val legacyBottomFloor = independentFloor == null && floorIndex != null && hasGedBridge &&
            bottomFloorKey(raw[BOTTOM_KHZ], floorTable(raw, floorIndex)) != null
        val capIndex = caps.indices.firstOrNull { i ->
            caps[i] in writable && gedIndex(raw[caps[i]]) in capTable(raw, i)
        }
        if (capIndex != null) {
            val cap = caps[capIndex]
            val opps = capTable(raw, capIndex)
            specs += TunableSpec("mtk.ged.cap", cap, "Max freq", ValueKind.CHOICE, "MediaTek GPU",
                staticChoices = opps.keys.toList(), valueLabels = opps.mapValues { Format.mhzFromKhz(it.value) },
                note = "Select the highest operating point to clear the limit.",
                reader = Reader { gedIndex(it.read(cap)) },
                writer = Writer { access, _, value ->
                    val floor = floors[capIndex]
                    val live = access.readMany(frequencyNodes + listOf(floor, cap, counts[capIndex]))
                    val limits = capTable(live, capIndex)
                    val gedMinimum = limits[gedIndex(live[floor])]
                    val minimum = when {
                        independentFloor != null -> {
                            val table = orderedOpps(v2Table(live))
                            val manual = readLimiters(access).singleOrNull { it.name == "FIXCMD" }
                            // GED reports its last boost request even when the app manages its floor
                            // through FIXCMD. Keep the legacy GED check if the limiter table is absent.
                            if (manual == null) gedMinimum
                            else limits[manual.floor.toString()].takeIf { manual.floorOn && limits.keys == table.keys }
                        }
                        legacyBottomFloor -> live[BOTTOM_KHZ]?.toLongOrNull()?.takeIf { it > 0 } ?: gedMinimum
                        else -> gedMinimum
                    }
                    val requested = limits[value]
                    val fixedConflict = fixedOppConflict(live)
                    when {
                        fixedConflict != null -> fixedConflict
                        requested == null -> WriteOutcome.Failed("GPU operating point is unavailable")
                        minimum != null && requested < minimum ->
                            WriteOutcome.Failed("Maximum GPU frequency must be at or above the minimum")
                        else -> verifiedWrite(access, cap, value, value, parse = ::gedIndex)
                    }
                })
        }
        if (independentFloor != null) {
            specs += independentFloor
        } else if (floorIndex != null) {
            val floor = floors[floorIndex]
            val ceiling = caps[floorIndex]
            val opps = floorTable(raw, floorIndex)
            val label = if (raw[STACK_OPP] == null) "Min freq" else "Stack min freq"
            if (legacyBottomFloor) {
                specs += TunableSpec("mtk.ged.floor", floor, label, ValueKind.CHOICE, "MediaTek GPU",
                    staticChoices = opps.keys.toList(), valueLabels = opps.mapValues { Format.mhzFromKhz(it.value) },
                    note = "Select the lowest operating point to clear the limit. Uses the GED bottom floor so vendor power boosts do not reset it; thermal and max limits still apply.",
                    readDependencies = listOf(BOTTOM_KHZ),
                    reader = Reader { access -> bottomFloorKey(access.read(BOTTOM_KHZ), opps) },
                    writer = Writer { access, _, value ->
                        val live = access.readMany(frequencyNodes + listOf(floor, ceiling, counts[floorIndex]))
                        val available = floorTable(live, floorIndex)
                        val descending = orderedOpps(live[LEGACY_OPP])
                        val requested = available[value]
                        val max = available[gedIndex(live[ceiling])]
                        val descendingIdx = requested?.let { khz ->
                            descending.entries.singleOrNull { it.value == khz }?.key?.toIntOrNull()
                        }
                        val fixedConflict = fixedOppConflict(live)
                        when {
                            requested == null || max == null || descendingIdx == null ->
                                WriteOutcome.Failed("GPU operating point is unavailable")
                            fixedConflict != null -> fixedConflict
                            requested > max -> WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                            else -> {
                                val bottomLevel = (descending.size - 1) - descendingIdx
                                access.writeGedBottomFloor(bottomLevel, value) {
                                    bottomFloorKey(access.read(BOTTOM_KHZ), available)
                                }
                            }
                        }
                    })
            } else {
                specs += TunableSpec("mtk.ged.floor", floor, label, ValueKind.CHOICE, "MediaTek GPU",
                    staticChoices = opps.keys.toList(), valueLabels = opps.mapValues { Format.mhzFromKhz(it.value) },
                    note = if (v2Table(raw) == null) "Select the lowest operating point to clear the limit."
                        else "Select the lowest operating point to clear the limit. The vendor power service can change the setting.",
                    reader = Reader { gedIndex(it.read(floor)) },
                    writer = Writer { access, _, value ->
                        val live = access.readMany(frequencyNodes + listOf(floor, ceiling, counts[floorIndex]))
                        val available = floorTable(live, floorIndex)
                        val requested = available[value]
                        val max = available[gedIndex(live[ceiling])]
                        val fixedConflict = fixedOppConflict(live)
                        when {
                            requested == null || max == null -> WriteOutcome.Failed("GPU operating point is unavailable")
                            fixedConflict != null -> fixedConflict
                            requested > max -> WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                            else -> writeGedFloor(access, floor, value, available, v2Table(live) != null,
                                hasSegmentIndexedFloor(live, floorIndex))
                        }
                    })
            }
        }
        dcs.firstOrNull { it in writable && dcsState(raw[it]) != null && dcsCode.containsMatchIn(raw[it].orEmpty()) }?.let { path ->
            specs += TunableSpec("mtk.ged.dcs", path, "DCS policy", ValueKind.BOOL, "MediaTek GPU",
                note = "Allows the GPU driver to scale its active shader cores using the advertised core mask.",
                reader = Reader { dcsState(it.read(path)) },
                writer = Writer { access, _, input ->
                    val code = dcsCode.findAll(access.read(path).orEmpty()).lastOrNull()?.groupValues?.get(1)
                    val enabled = input == "1" || input == "Y"
                    if (code == null) WriteOutcome.Failed("DCS core masks are unavailable")
                    else verifiedWrite(access, path, if (enabled) code else "0", if (enabled) "1" else "0", parse = ::dcsState)
                })
        }
        if (kpi in writable && gedBool(raw[kpi]) != null) {
            val timerPath = TIMER_BASED_EMU.takeIf { it in writable && gedBool(raw[it]) != null }
            val loadingBasePath = forceLoadingBase.firstOrNull { it in writable && forceLoadingBaseState(raw[it]) != null }
            specs += TunableSpec("mtk.ged.kpi", kpi, "GED KPI", ValueKind.BOOL, "MediaTek GPU",
                note = "Controls GED frame-time DVFS and KPI accounting. Disabling switches GED to loading-based scaling.",
                readDependencies = listOfNotNull(timerPath, loadingBasePath),
                reader = Reader { access ->
                    val live = access.readMany(listOfNotNull(kpi, timerPath, loadingBasePath))
                    val kpiState = gedBool(live[kpi]) ?: return@Reader null
                    if (kpiState == "1") return@Reader "1"
                    val timerActive = timerPath?.let { gedBool(live[it]) }
                    val loadingForced = loadingBasePath?.let { forceLoadingBaseState(live[it]) }
                    if (timerActive == "0" || loadingForced == "0") "1" else "0"
                },
                writer = Writer { access, _, input ->
                    val enabled = input == "1" || input == "Y"
                    val target = if (enabled) "1" else "0"
                    val live = access.readMany(listOf(kpi, TIMER_BASED_EMU) + forceLoadingBase)
                    val canWrite = access.writable(live.keys.filter { live[it] != null })
                    val timer = TIMER_BASED_EMU.takeIf { it in canWrite && gedBool(live[it]) != null }
                    val loadingBase = forceLoadingBase.firstOrNull { it in canWrite && forceLoadingBaseState(live[it]) != null }
                    if (!enabled) {
                        if (loadingBase != null && forceLoadingBaseState(live[loadingBase]) == "0") {
                            val enableArg = forceLoadingBaseEnableInput(live[loadingBase])
                            if (enableArg != null) {
                                val res = verifiedWrite(access, loadingBase, enableArg, "1", parse = ::forceLoadingBaseState)
                                if (res !is WriteOutcome.Applied) return@Writer mapKpiCompanionOutcome(res, target)
                            }
                        }
                        if (timer != null && gedBool(live[timer]) != "1") {
                            val res = verifiedWrite(access, timer, "1", "1", parse = ::gedBool)
                            if (res !is WriteOutcome.Applied) return@Writer mapKpiCompanionOutcome(res, target)
                        }
                        verifiedWrite(access, kpi, "0", "0", parse = ::gedBool)
                    } else {
                        val kpiRes = verifiedWrite(access, kpi, "1", "1", parse = ::gedBool)
                        if (kpiRes !is WriteOutcome.Applied) return@Writer kpiRes
                        if (loadingBase != null && forceLoadingBaseState(live[loadingBase]) == "1") {
                            val res = verifiedWrite(access, loadingBase, "0", "0", parse = ::forceLoadingBaseState)
                            if (res !is WriteOutcome.Applied) return@Writer mapKpiCompanionOutcome(res, target)
                        }
                        if (timer != null && gedBool(live[timer]) == "1") {
                            val res = verifiedWrite(access, timer, "0", "0", parse = ::gedBool)
                            if (res !is WriteOutcome.Applied) return@Writer mapKpiCompanionOutcome(res, target)
                        }
                        WriteOutcome.Applied("1")
                    }
                })
        }
        if (FBT in writable && fbtState(raw[FBT]) != null) {
            specs += TunableSpec("mtk.fbt.ceiling", FBT, "FBT ceiling", ValueKind.BOOL, "FPSGO",
                note = "Controls the manual CPU ceiling flag. Other ceiling flags retain their kernel-managed state.",
                reader = Reader { fbtState(it.read(FBT)) },
                writer = Writer { access, _, input ->
                    val bit = if (input == "1" || input == "Y") "1" else "0"
                    verifiedWrite(access, FBT, bit, bit, parse = ::fbtState)
                })
        }
        val modes = mapOf("2" to "Automatic", "1" to "Forced on", "0" to "Forced off")
        fpsgo.firstOrNull { fpsgoMode(raw[it]) != null }?.let { path ->
            specs += TunableSpec("mtk.fpsgo.mode", path, "FPSGO mode", ValueKind.CHOICE, "FPSGO",
                staticChoices = modes.keys.toList(), valueLabels = modes, readOnly = path !in writable,
                note = "Automatic allows Android and vendor services to control FPSGO.",
                reader = Reader { fpsgoMode(it.read(path)) },
                writer = if (path !in writable) null else Writer { access, _, value ->
                    verifiedWrite(access, path, value, value, parse = ::fpsgoMode)
                })
        }
        specs
    }

    suspend fun ppmSpecs(io: KernelIo): List<TunableSpec> = io.batch {
        val raw = io.readMany(ppmPaths)
        val writable = io.writable(ppmPaths.filter { raw[it] != null })
        val specs = mutableListOf<TunableSpec>()
        if (ppmState(raw[PPM]) != null) {
            val canWrite = PPM in writable
            specs += TunableSpec("mtk.ppm.enabled", PPM, "Power Policy Manager", ValueKind.BOOL, "MediaTek PPM",
                note = "Manages thermal and power limits.", readOnly = !canWrite, allowBoot = false,
                reader = Reader { ppmState(it.read(PPM)) },
                writer = if (!canWrite) null else Writer { access, _, value ->
                    val mode = boolValue(value)
                    verifiedWrite(access, PPM, mode, mode, parse = ::ppmState)
                })
        }
        for ((name, rows) in policies(raw[POLICIES]).groupBy { it.name }) {
            val canWrite = POLICIES in writable && rows.size == 1 && policy(raw[POLICIES], name) != null
            specs += TunableSpec("mtk.ppm.$name", POLICIES, tunableLabel(name), ValueKind.BOOL, "MediaTek PPM",
                readOnly = !canWrite, allowBoot = false,
                reader = Reader { policy(it.read(POLICIES), name)?.enabled },
                writer = if (!canWrite) null else Writer { access, _, value ->
                    val current = policy(access.read(POLICIES), name)
                        ?: return@Writer WriteOutcome.Failed("PPM policy is unavailable")
                    val mode = boolValue(value)
                    verifiedWrite(access, POLICIES, "${current.index} $mode", mode) {
                        policy(it, name)?.takeIf { policy -> policy.index == current.index }?.enabled
                    }
                })
        }
        specs
    }

    private fun mapKpiCompanionOutcome(result: WriteOutcome, target: String): WriteOutcome =
        if (result is WriteOutcome.Overridden) WriteOutcome.Overridden(target, if (target == "0") "1" else "0") else result

    private fun fixedValueLabels(opps: Map<String, Long>, gpuOpps: Map<String, Long>, hasStack: Boolean): Map<String, String> {
        val duplicateFreqs = if (hasStack && gpuOpps.isNotEmpty()) {
            opps.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        } else emptySet()
        return opps.mapValues { (idx, khz) ->
            val base = Format.mhzFromKhz(khz)
            val gpuKhz = gpuOpps[idx]
            if (khz in duplicateFreqs && gpuKhz != null) "$base (GPU ${Format.mhzFromKhz(gpuKhz)})" else base
        }
    }

    private suspend fun writeV2FixedOpp(
        access: KernelIo, live: Map<String, String?>, value: String,
    ): WriteOutcome {
        val dual = live[FIX]?.contains("GPU/STACK") == true
        val gpuOpps = if (dual) orderedOpps(live[OPP]).filterKeys { it.length <= 2 } else emptyMap()
        if (dual && value != "-1" && gpuOpps.isNotEmpty() && value !in gpuOpps) {
            // Stack table has more working entries than GPU table; single-index would exceed opp_num_gpu.
            val gpuIdx = gpuOpps.keys.last()
            return verifiedWrite(access, FIX, "$gpuIdx $value", value, parse = ::fixedIndex)
        }
        val first = verifiedWrite(access, FIX, value, value, parse = ::fixedIndex)
        if (first is WriteOutcome.Applied || first is WriteOutcome.NoRoot || !dual) return first
        // Dual-buck gpufreqv2 drivers also accept "<gpu_oppidx> <stack_oppidx>" via CMD_FIX_DUAL_TARGET_OPPIDX.
        val dualInput = if (value == "-1") "-1 -1" else "$value $value"
        val fallback = verifiedWrite(access, FIX, dualInput, value, parse = ::fixedIndex)
        return if (fallback is WriteOutcome.Applied) fallback else first
    }

    private fun fixedSpec(raw: Map<String, String?>, writable: Set<String>): TunableSpec? {
        val path = when {
            FIX in writable && fixedIndex(raw[FIX]) != null -> FIX
            LEGACY_FIX in writable && legacyFixed(raw[LEGACY_FIX]) != null -> LEGACY_FIX
            else -> return null
        }
        val legacy = path == LEGACY_FIX
        val parse = if (legacy) ::legacyFixed else ::fixedIndex
        fun choices(values: Map<String, String?>): Map<String, Long> {
            val table = orderedOpps(if (legacy) values[LEGACY_OPP] else v2Table(values))
            return if (legacy) table.values.associateBy(Long::toString) else table.filterKeys { it.length <= 2 }
        }
        val opps = choices(raw)
        val current = parse(raw[path])
        if (opps.isEmpty() || (current != "-1" && current !in opps)) return null
        val labels = fixedValueLabels(opps, if (legacy) emptyMap() else orderedOpps(raw[OPP]), raw[STACK_OPP] != null)
        return TunableSpec("mtk.gpu.fixed", path, "Fixed GPU frequency", ValueKind.CHOICE, "MediaTek GPU",
            staticChoices = listOf("-1") + opps.keys, valueLabels = labels + ("-1" to "Automatic"),
            note = "Selects a fixed operating point while the GPU is active.",
            reader = Reader { parse(it.read(path)) },
            writer = Writer { access, _, value ->
                val live = access.readMany(frequencyNodes)
                val entries = choices(live)
                when {
                    parse(live[path]) == null || (value != "-1" && value !in entries) ->
                        WriteOutcome.Failed("GPU operating point is unavailable")
                    legacy -> {
                        val input = if (value == "-1") "0" else value
                        val result = verifiedWrite(access, path, input, value, parse = parse)
                        // Some legacy handlers clear the lock on 0 but return EFAULT.
                        if (value == "-1" && result is WriteOutcome.Failed &&
                            access.fresh { legacyFixed(access.read(path)) } == "-1") {
                            WriteOutcome.Applied("-1")
                        } else result
                    }
                    else -> writeV2FixedOpp(access, live, value)
                }
            })
    }

    private suspend fun powerPolicySpec(io: KernelIo): TunableSpec? {
        val policies = io.readGlob(listOf("/sys/class/misc/mali*/device/power_policy",
            "/sys/bus/platform/devices/*mali*/power_policy"), bounded = true)
        val writable = io.writable(policies.keys)
        val path = policies.keys.firstOrNull { path ->
            val (current, choices) = Parse.bracketChoice(policies[path])
            path in writable && current in choices && "always_on" in choices
        } ?: return null
        val (_, policiesForGpu) = Parse.bracketChoice(policies[path])
        val twoPolicies = policiesForGpu.size == 2
        return TunableSpec("mtk.gpu.power_policy", path, if (twoPolicies) "Keep GPU awake" else "GPU power policy",
            ValueKind.BRACKET, "GPU power", switchOnChoice = if (twoPolicies) "always_on" else null,
            note = "Always on can increase battery use with the screen off.",
            valueLabels = mapOf("coarse_demand" to "Coarse demand", "always_on" to "Always on"),
            writer = Writer { access, _, value ->
                val (_, choices) = Parse.bracketChoice(access.read(path))
                if (value !in choices) WriteOutcome.Failed("GPU power policy is unavailable")
                else verifiedWrite(access, path, value, value) { Parse.bracketChoice(it).first }
            })
    }

    private fun v2Table(values: Map<String, String?>): String? =
        values[STACK_OPP] ?: values[OPP].takeUnless { values[FIX]?.contains("GPU/STACK") == true }

    private fun orderedOpps(raw: String?): Map<String, Long> {
        val table = workingOpps(raw)
        val frequencies = (0 until table.size).map { table[it.toString()] ?: return emptyMap() }
        return if (frequencies.zipWithNext().all { (higher, lower) -> higher >= lower })
            frequencies.mapIndexed { index, frequency -> index.toString() to frequency }.toMap() else emptyMap()
    }

    // MT6768 exposes segment-relative indices, VSram and power in this OPP dump.
    // Its floor has a real store handler, so let the privileged open report its error.
    private val segmentOppRow = Regex("""\[\d+] freq = \d+, volt = \d+, vsram = \d+, gpufreq_power = \d+""")

    private fun hasSegmentIndexedFloor(values: Map<String, String?>, i: Int): Boolean {
        if (i != 0 || v2Table(values) != null) return false
        val rows = values[LEGACY_OPP].orEmpty().lineSequence().filter { it.isNotBlank() }.toList()
        return rows.isNotEmpty() && rows.all { segmentOppRow.matches(it.trim()) }
    }

    private fun gedTable(values: Map<String, String?>, i: Int): Map<String, Long> {
        val modern = v2Table(values)
        val table = orderedOpps(modern ?: values[LEGACY_OPP])
        if (table.isEmpty() || values[counts[i]]?.toIntOrNull() != table.size) return emptyMap()
        if (modern != null) return table
        // Legacy GED may number levels from either end. Match its live kHz values to the OPP table.
        val observed = listOf(floors[i] to FLOOR_KHZ, caps[i] to CAP_KHZ).mapNotNull { (levelPath, khzPath) ->
            val level = gedIndex(values[levelPath]) ?: return@mapNotNull null
            val khz = values[khzPath]?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            level to khz
        }
        if (hasSegmentIndexedFloor(values, i)) {
            return table.takeIf { observed.all { (level, khz) -> it[level] == khz } }.orEmpty()
        }
        if (observed.isEmpty()) return emptyMap()
        val reversed = table.values.reversed().mapIndexed { index, khz -> index.toString() to khz }.toMap()
        return listOf(table, reversed).distinct().singleOrNull { mapping ->
            observed.all { (level, khz) -> mapping[level] == khz }
        }.orEmpty()
    }

    private fun floorTable(values: Map<String, String?>, i: Int): Map<String, Long> =
        gedTable(values, i).takeIf { table ->
            gedIndex(values[floors[i]]) in table && gedIndex(values[caps[i]]) in table
        }.orEmpty()

    private fun bottomFloorKey(raw: String?, table: Map<String, Long>): String? {
        if (table.isEmpty() || table.values.distinct().size != table.size) return null
        val khz = raw?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return table.entries.singleOrNull { it.value == khz }?.key
    }

    private data class Limiter(
        val id: Int, val name: String, val priority: Int, val ceiling: Int, val floor: Int,
        val ceilingOn: Boolean, val floorOn: Boolean,
    )

    private val limitHeader = listOf("[id]", "[name]", "[priority]", "[ceiling]", "[floor]", "[c_enable]", "[f_enable]")
    private val limitRow = Regex("""^(\d+)\s+(\S+)\s+(\d+)\s+(-?\d+)\s+(-?\d+)\s+([01])\s+([01])$""")
    private const val KEEP_GPU_LIMIT = -3
    private const val RESET_GPU_LIMIT = -2
    private val protectiveLimits = setOf("THERMAL_AP", "THERMAL_EB", "SRAMRC", "BATT_OC", "BATT_PERCENT", "LOW_BATT")

    private fun limiters(raw: String?): List<Limiter> = raw.orEmpty().lineSequence().mapNotNull {
        val match = limitRow.matchEntire(it.trim()) ?: return@mapNotNull null
        val (id, name, priority, ceiling, floor, ceilingOn, floorOn) = match.destructured
        Limiter(id.toIntOrNull() ?: return@mapNotNull null, name, priority.toIntOrNull() ?: return@mapNotNull null,
            ceiling.toIntOrNull() ?: return@mapNotNull null, floor.toIntOrNull() ?: return@mapNotNull null,
            ceilingOn == "1", floorOn == "1")
    }.toList()

    private fun gpuFreqLimits(raw: String?): List<Limiter> {
        val lines = raw.orEmpty().lineSequence().filter(String::isNotBlank).toList()
        if (Parse.words(lines.firstOrNull()) != limitHeader) return emptyList()
        return limiters(raw).takeIf { rows ->
            rows.size == lines.size - 1 && rows.distinctBy { it.id }.size == rows.size &&
                rows.distinctBy { it.name }.size == rows.size
        }.orEmpty()
    }

    // This proc entry formats the limiter requests from shared memory. gpufreq_status
    // also calls the GPU firmware, so the floor editor does not use it for verification.
    private suspend fun readLimiters(io: KernelIo): List<Limiter> =
        gpuFreqLimits(io.readMany(listOf(LIMIT_TABLE), bounded = true)[LIMIT_TABLE])

    private fun List<Limiter>.manualFloor(table: Map<String, Long>): Limiter? {
        if (table.isEmpty()) return null
        val segment = singleOrNull { it.name == "SEGMENT" } ?: return null
        val powerHal = powerHal() ?: return null
        val manual = singleOrNull { it.name == "FIXCMD" } ?: return null
        val last = table.keys.last().toInt()
        val protection = filter { it.name in protectiveLimits }
        if (segment.ceiling !in -1..0 || segment.floor !in setOf(-1, last) || !segment.ceilingOn || !segment.floorOn ||
            manual.id !in 0..99 || !manual.floorOn || manual.priority != powerHal.priority ||
            protection.size != protectiveLimits.size || protection.any { it.priority <= manual.priority } ||
            any { it.ceiling !in -1..last || it.floor !in -1..last }) return null
        return manual
    }

    private fun modernFloorSpec(table: Map<String, Long>, stack: Boolean, writable: Boolean): TunableSpec {
        val label = if (stack) "Stack min freq" else "Min freq"
        val released = table.keys.last()
        fun requested(row: Limiter): String = if (row.floor < 0) released else row.floor.toString()
        return TunableSpec("mtk.ged.floor", LIMIT_TABLE, label, ValueKind.CHOICE, "MediaTek GPU",
            staticChoices = table.keys.toList(), valueLabels = table.mapValues { Format.mhzFromKhz(it.value) },
            allowBoot = false, readOnly = !writable,
            note = "Select the lowest operating point to clear the limit. Thermal and electrical limits still apply.",
            reader = Reader { access -> readLimiters(access).manualFloor(table)?.let(::requested) },
            writer = if (writable) Writer { access, _, value ->
                val live = access.readMany(listOf(OPP, STACK_OPP, FIX))
                val available = orderedOpps(v2Table(live))
                val before = readLimiters(access)
                val manual = before.manualFloor(available)
                    ?: return@Writer WriteOutcome.Failed("Could not verify the minimum GPU frequency")
                val floor = value.toIntOrNull()
                if (floor == null || available[value] == null || available[value] != table[value])
                    return@Writer WriteOutcome.Failed("GPU operating point is unavailable")
                val release = value == available.keys.last()
                if (!release) {
                    fixedOppConflict(live)?.let { return@Writer it }
                    if (before.any { it.ceilingOn && it.ceiling > floor })
                        return@Writer WriteOutcome.Overridden(value, requested(manual))
                }
                if (LIMIT_TABLE !in access.writable(listOf(LIMIT_TABLE)))
                    return@Writer WriteOutcome.Failed("Root cannot write the GPUFREQ limiter table")
                val input = "set ${manual.id} $KEEP_GPU_LIMIT ${if (release) RESET_GPU_LIMIT else floor}"
                val write = access.write(LIMIT_TABLE, input)
                val raw = when (write) {
                    is WriteOutcome.Applied -> write.effective
                    is WriteOutcome.Overridden -> write.effective
                    else -> return@Writer write
                }
                val after = gpuFreqLimits(raw)
                val retained = after.manualFloor(available)?.takeIf { it.id == manual.id }
                    ?: return@Writer WriteOutcome.Failed("Could not verify the minimum GPU frequency after writing")
                when {
                    !release && after.any { it.ceilingOn && it.ceiling > floor } -> WriteOutcome.Overridden(value, null)
                    requested(retained) != value -> WriteOutcome.Overridden(value, requested(retained))
                    else -> WriteOutcome.Applied(value)
                }
            } else null)
    }

    private fun List<Limiter>.powerHal() = singleOrNull { it.name == "POWERHAL" }
    // The Goya driver publishes both of these slots. Older GPUFREQv2 releases have
    // different limiter layouts, so retain their existing GED readback path.
    private fun List<Limiter>.hasGoyaLimiters() = powerHal() != null && any { it.name == "FIXCMD" }

    private suspend fun writeGedFloor(
        io: KernelIo, path: String, value: String, table: Map<String, Long>, modern: Boolean, segmentIndexed: Boolean,
    ): WriteOutcome {
        val before = if (modern) limiters(io.read(LIMIT_TABLE)) else emptyList()
        val knownModern = before.hasGoyaLimiters()
        val adjustMode = path == floors.first() && (segmentIndexed || knownModern)
        val result = verifiedWrite(io, path, value, value, adjustGedFloorMode = adjustMode, parse = ::gedIndex)
        if (result !is WriteOutcome.Applied || !modern) return result

        if (knownModern) {
            // Read the shared-memory limiter table once after the vendor service has
            // had a chance to run. gpufreq_status also performs a synchronous GPUEB call.
            delay(1200)
            val after = io.fresh { limiters(io.read(LIMIT_TABLE)) }
            return verifyPowerHalFloor(after, value, table)
        }
        val previous = before.powerHal() ?: return result
        val immediate = io.fresh { limiters(io.read(LIMIT_TABLE)).powerHal() } ?: return result
        val requested = value.toInt()
        if (immediate.floor != requested || !immediate.floorOn) {
            if (previous.floor != requested || !previous.floorOn) return result
            return WriteOutcome.Overridden(value, immediate.floor.toString().takeIf { it in table && immediate.floorOn })
        }
        delay(1200)
        val after = io.fresh { limiters(io.read(LIMIT_TABLE)).powerHal() } ?: return result
        return if (after.floor == requested && after.floorOn) result
        else WriteOutcome.Overridden(value, after.floor.toString().takeIf { it in table && after.floorOn })
    }

    private fun verifyPowerHalFloor(limits: List<Limiter>, value: String, table: Map<String, Long>): WriteOutcome {
        val powerHal = limits.powerHal() ?: return WriteOutcome.Failed("Could not verify the minimum GPU frequency")
        val requested = value.toInt()
        val released = value == table.keys.last()
        val retained = (powerHal.floorOn && powerHal.floor == requested) || (released && powerHal.floor < 0)
        // A lower-frequency vendor/thermal ceiling can constrain the floor even
        // when POWERHAL still contains the requested index. Do not override it.
        if (!released && limits.any { it.ceilingOn && it.ceiling > requested }) {
            return WriteOutcome.Overridden(value, null)
        }
        if (retained) return WriteOutcome.Applied(value)
        return WriteOutcome.Overridden(value, powerHal.floor.toString().takeIf { it in table && powerHal.floorOn })
    }

    private fun boolValue(value: String) = if (value == "1" || value == "Y") "1" else "0"

    private fun policy(raw: String?, name: String): Policy? {
        val rows = policies(raw)
        val row = rows.singleOrNull { it.name == name } ?: return null
        return row.takeIf { rows.count { other -> other.index == row.index } == 1 }
    }

    private suspend fun verifiedWrite(
        io: KernelIo, path: String, input: String, expected: String,
        adjustGedFloorMode: Boolean = false, parse: (String?) -> String?,
    ): WriteOutcome {
        val write = if (adjustGedFloorMode) io.writeGedFloorIndex(input) else io.write(path, input)
        return when (write) {
            is WriteOutcome.Applied, is WriteOutcome.Overridden -> {
                val raw = when (write) {
                    is WriteOutcome.Applied -> write.effective
                    is WriteOutcome.Overridden -> write.effective
                }
                val actual = parse(raw) ?: return WriteOutcome.Failed("Kernel did not provide a verifiable value")
                if (actual == expected) WriteOutcome.Applied(actual) else WriteOutcome.Overridden(expected, actual)
            }
            else -> write
        }
    }
}
