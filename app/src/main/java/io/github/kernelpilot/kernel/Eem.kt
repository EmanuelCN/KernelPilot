package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q

/** MediaTek adaptive voltage telemetry and offset requests. */
object Eem {
    private val legacyBanks = Regex("(?:EEM|EEMG)_DET_(?:L|B|BL|CCI|GPU|VPU|MDLA)(?:_HI)?")
    private val firmwareBank = Regex("/proc/eem/EEM_DET_[A-Z][A-Z0-9_]*")
    private const val FIRMWARE_OFFSET_SUFFIX = "/eem_offset"
    private val firmwareDebug = Regex("""\[[^]]+]\s+(enable|disabled)""")
    private val firmwareBankStatus = Regex("""^bank = \d+, feature:0x[0-9a-f]+, T\(""", RegexOption.IGNORE_CASE)
    private val debugState = Regex("""\[[^]]+]\s+(enable|disabled)\s+\((-?\d+)\)""")
    private val firmwareStatus = Regex("""\bfeature:0x[0-9a-f]+""", RegexOption.IGNORE_CASE)
    private val apVoltage = Regex("""(?m)^policy:\s*\d+,\s*addExtra:""")
    private val oppVoltage = Regex("""(?m)^\[(\d+)],.*\bvolt\s*=\s*\[(\d+)]""")
    private val firmwareFlags = mapOf(
        "/proc/eem/eem_en" to "Firmware EEM status",
        "/proc/eem/eem_sn_en" to "Firmware sensor status",
    )
    private val firmwareMarkers = firmwareFlags.keys.toList() + "/proc/eem/eem_aging_dump"
    private val offsetRange = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
    private val firmwareOffsetId = Regex("eem:/proc/eem/EEM_DET_[A-Z][A-Z0-9_]*:offset")
    private val roots = listOf("/proc/eem" to "eem", "/proc/eemg" to "eemg")
    private val bankPatterns = roots.flatMap { (root, name) ->
        listOf("debug", "status", "cur_volt", "offset").map { "$root/*/${name}_$it" }
    } + "/proc/eem_lite/eem_cur_volt" + firmwareMarkers

    suspend fun available(io: KernelIo): Boolean = io.scan(bankPatterns, limit = 1).isNotEmpty()

    internal fun isFirmwareOffsetId(id: String): Boolean = firmwareOffsetId.matches(id)

    internal fun isOffsetPath(path: String): Boolean {
        val dir = path.substringBeforeLast('/')
        return firmwareBank.matches(dir) && path.endsWith(FIRMWARE_OFFSET_SUFFIX) ||
            dir.startsWith("/proc/eemg/") && legacyBanks.matches(dir.substringAfterLast('/')) &&
            path.endsWith("/eemg_offset")
    }

    /** Resolve only opted-in firmware offsets, without opening voltage diagnostics at boot. */
    suspend fun bootSpecs(io: KernelIo, ids: Set<String>): List<TunableSpec> = io.batch {
        val dirs = ids.filter(::isFirmwareOffsetId).map { it.removePrefix("eem:").removeSuffix(":offset") }
        if (dirs.isEmpty()) return@batch emptyList()
        val paths = io.scan(firmwareFlags.keys.toList() + dirs.flatMap { dir ->
            listOf("debug", "status", "offset").map { "$dir/eem_$it" }
        }).associateBy { it.path }
        if (!hasMt6833Firmware(io, paths)) return@batch emptyList()
        val raw = io.readMany(paths.values.filter { it.readable && it.path !in firmwareFlags }.map { it.path },
            bounded = true, classified = true)
        dirs.mapNotNull { firmwareOffset(it, raw) }
    }

    suspend fun specs(io: KernelIo): List<TunableSpec> = io.batch {
        val byPath = io.scan(bankPatterns).associateBy { it.path }
        val directories = byPath.keys.map { it.substringBeforeLast('/') }.filter {
            firmwareBank.matches(it) || legacyBanks.matches(it.substringAfterLast('/'))
        }.distinct()
        val mt6833Firmware = hasMt6833Firmware(io, byPath)
        val hasFirmwareMarkers = firmwareMarkers.any { it in byPath }
        val read = byPath.values.filter { it.path.substringBeforeLast('/') in directories && it.readable }
        val raw = io.readMany(read.filterNot { it.path.endsWith("_cur_volt") }.map { it.path },
            bounded = true, classified = true)
        // MT6833's voltage table getter sends a synchronous IPI. Legacy AP-side reads are cheap.
        val deferredVoltage = directories.filterTo(HashSet()) { dir ->
            firmwareBank.matches(dir) &&
                (hasFirmwareMarkers || firmwareStatus.containsMatchIn(raw["$dir/eem_status"].orEmpty()))
        }
        val voltages = io.readMany(read.filter {
            it.path.endsWith("_cur_volt") && it.path.substringBeforeLast('/') !in deferredVoltage
        }.map { it.path }, bounded = true, classified = true)
        buildList {
            for (dir in directories) {
                val name = if (dir.startsWith("/proc/eemg/")) "eemg" else "eem"
                val group = "Adaptive voltage · " + dir.substringAfter("_DET_")
                val debug = "$dir/${name}_debug"
                val status = "$dir/${name}_status"
                val voltage = "$dir/${name}_cur_volt"
                val offset = "$dir/${name}_offset"
                fun diagnostic(suffix: String, path: String, label: String, parse: (String) -> String?) {
                    if ((raw[path] ?: voltages[path])?.let(parse) != null) add(TunableSpec(
                        "eem:$dir:$suffix", path, label, ValueKind.TEXT, group,
                        readOnly = true, allowBoot = false, reader = Reader { it.read(path)?.let(parse) },
                    ))
                }
                diagnostic("calibration", debug, "Calibration status") { it.trim().take(160) }
                if (dir in deferredVoltage) {
                    if (byPath[voltage]?.readable == true) add(TunableSpec(
                        "eem:$dir:current", voltage, "Voltage diagnostics", ValueKind.TEXT, group,
                        readOnly = true, allowBoot = false, deferred = true,
                        note = "Reads the current voltage and OPP table on request.",
                    ))
                } else {
                    diagnostic("current", voltage, "Current voltage") { voltageText(it.lineSequence().firstOrNull()) }
                    diagnostic("opp", voltage, "Voltage table") { text ->
                        oppVoltage.findAll(text).take(32).map { match ->
                            "OPP ${match.groupValues[1]}: ${voltageText(match.groupValues[2])}"
                        }.joinToString("\n").takeIf { it.isNotEmpty() }
                    }
                }
                diagnostic("status", status, "Detector status") { it.trim().take(800) }

                if (mt6833Firmware && firmwareBank.matches(dir)) {
                    val firmware = firmwareOffset(dir, raw)
                    if (firmware != null) {
                        add(firmware)
                        continue
                    }
                }
                val steps = raw[offset]?.toLongOrNull() ?: continue
                val markerPresent = name == "eem" && hasFirmwareMarkers
                val localAp = !markerPresent && legacyBanks.matches(dir.substringAfterLast('/')) &&
                    localOffset(dir, raw[debug], raw[status], voltages[voltage])
                val writable = localAp && !dir.endsWith("_HI") && byPath[offset]?.writable == true
                add(TunableSpec("eem:$dir:offset", offset, if (localAp) "Voltage offset" else "Reported offset code",
                    ValueKind.INT, group, range = if (writable) offsetRange else null, readOnly = !writable, allowBoot = false,
                    note = if (writable) "1 step = 6.25 mV. Enter 0 to clear the offset. Experimental offsets may cause instability, crashes, bootloops or hardware damage."
                        else if (localAp) "1 step = 6.25 mV." else "Firmware-reported offset code.",
                    valueLabels = if (localAp) mapOf(steps.toString() to "$steps steps (${millivolts(steps * 625)} mV)") else emptyMap(),
                    writer = if (!writable) null else Writer { access, _, input ->
                        if (name == "eem" && access.scan(firmwareMarkers).isNotEmpty())
                            return@Writer WriteOutcome.Failed("The local calibration detector is unavailable")
                        val state = access.readMany(listOf(debug, status), bounded = true, classified = true)
                        if (firmwareStatus.containsMatchIn(state[status].orEmpty()))
                            return@Writer WriteOutcome.Failed("The local calibration detector is unavailable")
                        val live = state + access.readMany(listOf(voltage), bounded = true, classified = true)
                        if (!localOffset(dir, live[debug], live[status], live[voltage]) ||
                            debugState.matchEntire(live[debug].orEmpty())?.groupValues?.get(1) != "enable") {
                            WriteOutcome.Failed("The local calibration detector is unavailable or disabled")
                        } else when (val result = access.write(offset, input)) {
                            is WriteOutcome.Applied -> if (result.effective == input) result
                                else WriteOutcome.Failed("The kernel did not confirm the requested offset")
                            else -> result
                        }
                    }))
            }
            // EEMSN show callbacks can send an IPI to firmware. Only open them on request.
            for ((path, label) in firmwareFlags) {
                if (path !in byPath) continue
                add(TunableSpec("eem:$path", path, label, ValueKind.TEXT, "Adaptive voltage",
                    readOnly = true, allowBoot = false, deferred = true,
                    note = "Reports the kernel and firmware calibration states."))
            }
            val lite = "/proc/eem_lite/eem_cur_volt"
            if (lite in byPath) add(TunableSpec("eem:lite", lite, "Calibration voltage table", ValueKind.TEXT,
                "Adaptive voltage", readOnly = true, allowBoot = false, deferred = true,
                note = "Frequency is in MHz. Voltage codes are in units of 10 µV."))
        }
    }

    private suspend fun hasMt6833Firmware(io: KernelIo, paths: Map<String, KernelIo.Node>): Boolean {
        if (!io.priv.isRoot || firmwareFlags.keys.none(paths::containsKey)) return false
        val compatible = q(io.file("/proc/device-tree/compatible").path)
        val result = io.priv.run("""
            for key in ro.board.platform ro.mediatek.platform ro.vendor.mediatek.platform ro.soc.model; do
                getprop "${'$'}key"
            done
            if [ -r $compatible ]; then tr '\000' '\n' < $compatible; fi
        """.trimIndent())
        return result.ok && result.out.any {
            it.equals("mt6833", ignoreCase = true) || it.equals("mediatek,mt6833", ignoreCase = true)
        }
    }

    // create_procfs registers eem_offset with PROC_FOPS_RW for each detector on this
    // driver. The adjacent debug/status formats identify the detector ABI without a probe
    // write. Mode 0664 also appears on PROC_FOPS_RO entries and is only an access check.
    private fun firmwareOffset(dir: String, raw: Map<String, String?>): TunableSpec? {
        val path = "$dir$FIRMWARE_OFFSET_SUFFIX"
        val debug = "$dir/eem_debug"
        val state = firmwareDebug.matchEntire(raw[debug].orEmpty()) ?: return null
        if (!firmwareBankStatus.containsMatchIn(raw["$dir/eem_status"].orEmpty()) ||
            signedOffset(raw[path]) == null) return null
        val enabled = state.groupValues[1] == "enable"
        return TunableSpec("eem:$dir:offset", path, "Voltage offset request", ValueKind.INT,
            "Adaptive voltage · " + dir.substringAfter("_DET_"), range = offsetRange,
            readOnly = !enabled, requiresWritablePath = true,
            note = "The kernel reports the signed low byte of the offset request. Voltage changes can cause instability.",
            reader = Reader { signedOffset(it.read(path)) },
            writer = if (!enabled) null else Writer { access, _, value ->
                if (!access.priv.isRoot) return@Writer WriteOutcome.NoRoot
                val request = value.toIntOrNull()
                    ?: return@Writer WriteOutcome.Failed("Offset must be a signed 32-bit whole number")
                val live = access.readMany(listOf(path, debug), bounded = true, classified = true)
                if (signedOffset(live[path]) == null ||
                    firmwareDebug.matchEntire(live[debug].orEmpty())?.groupValues?.get(1) != "enable")
                    return@Writer WriteOutcome.Failed("The firmware calibration detector is unavailable or disabled")
                access.writeEemOffset(path, request.toString(), ::signedOffset)
            })
    }

    private fun signedOffset(raw: String?): String? =
        raw?.trim()?.toByteOrNull()?.toString()

    private fun localOffset(dir: String, debug: String?, status: String?, voltage: String?): Boolean {
        if (!debugState.matches(debug.orEmpty()) || firmwareStatus.containsMatchIn(status.orEmpty()) ||
            !status.orEmpty().startsWith("bank = ")) return false
        return dir.startsWith("/proc/eemg/EEMG_DET_GPU") || apVoltage.containsMatchIn(voltage.orEmpty())
    }

    private fun voltageText(value: String?): String? =
        value?.trim()?.toLongOrNull()?.takeIf { it in 1..250_000 }?.let { "${millivolts(it)} mV" }

    private fun millivolts(value: Long): String = java.math.BigDecimal.valueOf(value, 2).stripTrailingZeros().toPlainString()
}
