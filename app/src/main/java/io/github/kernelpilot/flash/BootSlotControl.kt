package io.github.kernelpilot.flash

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.SHELL_PRINT_LINE
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

enum class BootSlot(val index: Int, val letter: String, val suffix: String) {
    A(0, "A", "_a"),
    B(1, "B", "_b");

    val other: BootSlot get() = if (this == A) B else A

    companion object {
        fun fromIndex(raw: String?): BootSlot? = when (raw?.trim()) {
            "0" -> A
            "1" -> B
            else -> null
        }

        fun fromSuffix(raw: String?): BootSlot? = when (raw?.trim()?.lowercase()?.removePrefix("_")) {
            "a" -> A
            "b" -> B
            else -> null
        }
    }
}

enum class SlotFlag { TRUE, FALSE, UNSUPPORTED, UNKNOWN }

data class BootSlotInfo(
    val slot: BootSlot,
    val bootable: SlotFlag = SlotFlag.UNKNOWN,
    val markedSuccessful: SlotFlag = SlotFlag.UNKNOWN,
)

enum class SnapshotMergeStatus {
    NONE,
    CANCELLED,
    SNAPSHOTTED,
    MERGING,
    UNKNOWN,
    UNSUPPORTED,
    ERROR,
}

enum class NextBootAvailability {
    KNOWN,
    UNSUPPORTED,
    UNAVAILABLE,
}

enum class BootSlotVisibility {
    LOADING,
    HIDDEN,
    VISIBLE,
}

sealed interface BootSlotRestriction {
    data object RootRequired : BootSlotRestriction
    data object RootDenied : BootSlotRestriction
    data object BootctlMissing : BootSlotRestriction
    data class HalUnavailable(val detail: String? = null) : BootSlotRestriction
    data object FlashInProgress : BootSlotRestriction
    data object SnapshotMerging : BootSlotRestriction
    data object SnapshotPending : BootSlotRestriction
    data object VirtualAbStatusUnverifiable : BootSlotRestriction
    data object OtaInProgress : BootSlotRestriction
    data object OtaPendingReboot : BootSlotRestriction
}

data class BootSlotsState(
    val visibility: BootSlotVisibility = BootSlotVisibility.LOADING,
    val virtualAb: Boolean = false,
    val runningSlot: BootSlot? = null,
    val nextBootSlot: BootSlot? = null,
    val nextBootAvailability: NextBootAvailability = NextBootAvailability.UNAVAILABLE,
    val slots: Map<BootSlot, BootSlotInfo> = defaultSlotMap(),
    val mergeStatus: SnapshotMergeStatus = SnapshotMergeStatus.UNKNOWN,
    val restriction: BootSlotRestriction? = null,
    val loading: Boolean = false,
    val switchingTo: BootSlot? = null,
) {
    val rebootPending: Boolean
        get() = runningSlot != null && nextBootSlot != null && nextBootSlot != runningSlot

    val canSwitch: Boolean
        get() = visibility == BootSlotVisibility.VISIBLE && restriction == null && switchingTo == null

    fun info(slot: BootSlot): BootSlotInfo = slots[slot] ?: BootSlotInfo(slot)

    fun defaultSelection(): BootSlot = when {
        nextBootSlot != null -> nextBootSlot.other
        runningSlot != null -> runningSlot.other
        else -> BootSlot.A
    }

    companion object {
        fun defaultSlotMap(): Map<BootSlot, BootSlotInfo> = mapOf(
            BootSlot.A to BootSlotInfo(BootSlot.A),
            BootSlot.B to BootSlotInfo(BootSlot.B),
        )
    }
}

sealed interface SwitchOutcome {
    data class Verified(val slot: BootSlot, val state: BootSlotsState) : SwitchOutcome
    data class Unverified(val slot: BootSlot, val state: BootSlotsState) : SwitchOutcome
    data class VerificationMismatch(val requested: BootSlot, val observed: BootSlot?, val state: BootSlotsState) : SwitchOutcome
    data class Blocked(val restriction: BootSlotRestriction, val state: BootSlotsState) : SwitchOutcome
    data class ConfirmationRequired(val slot: BootSlot, val state: BootSlotsState) : SwitchOutcome
    data class AlreadySelected(val slot: BootSlot, val state: BootSlotsState) : SwitchOutcome
    data class Failed(val message: String, val state: BootSlotsState) : SwitchOutcome
    data object Busy : SwitchOutcome
}

/**
 * Native Android A/B boot slot control via the Boot Control HAL (`bootctl`).
 *
 * Read-only boot properties and static HAL/binary capabilities are cached per boot/root session,
 * while mutable slot, bootability, snapshot-merge and OTA states are queried freshly on demand.
 * Switching never reboots automatically, never modifies partition data or misc metadata directly,
 * and always rechecks safety conditions before calling `set-active-boot-slot` and verifying
 * by readback.
 */
class BootSlotControl(
    private val priv: Privileged,
    private val propReader: (String) -> String = Partitions::prop,
    private val flashBusy: () -> Boolean = { false },
    private val sysRoot: String = "",
    private val aidlHelperPath: String? = null,
) {
    private data class StaticProps(
        val propRunningSlot: BootSlot?,
        val abUpdate: Boolean,
        val virtualAb: Boolean,
    ) {
        val indicatesAb: Boolean get() = propRunningSlot != null || abUpdate || virtualAb
    }

    internal data class CmdOutput(
        val code: Int,
        val out: List<String>,
        val err: List<String>,
    )

    internal data class ParsedBatch(
        val bootctlMissing: Boolean,
        val bootctlPath: String?,
        val commands: Map<String, CmdOutput>,
        val bootId: String?,
        val otaCompletedBootId: String?,
        val otaNextOperation: Long?,
    )

    private val _state = MutableStateFlow(BootSlotsState())
    val state: StateFlow<BootSlotsState> = _state.asStateFlow()

    private val opMutex = Mutex()
    private val switchInFlight = AtomicBoolean(false)
    private val refreshLock = Any()
    private var activeRefresh: CompletableDeferred<BootSlotsState>? = null

    @Volatile private var staticProps: StaticProps? = null
    @Volatile private var cachedBootctlPath: String? = null
    @Volatile private var cachedSlotCount: Int? = null
    @Volatile private var cachedSupportsActiveBootSlot: Boolean? = null
    @Volatile private var cachedSupportsMergeStatus: Boolean? = null

    /** Clears root-dependent cached capabilities when root authorization changes. */
    fun invalidateCapabilities() {
        cachedBootctlPath = null
        cachedSlotCount = null
        cachedSupportsActiveBootSlot = null
        cachedSupportsMergeStatus = null
    }

    /** Refreshes mutable boot slot and OTA safety state, coalescing concurrent refresh requests. */
    suspend fun refresh(requestRoot: Boolean = false): BootSlotsState {
        if (switchInFlight.get()) return _state.value

        var existing: CompletableDeferred<BootSlotsState>? = null
        var owned: CompletableDeferred<BootSlotsState>? = null
        synchronized(refreshLock) {
            if (!requestRoot) {
                existing = activeRefresh
            }
            if (existing == null) {
                owned = CompletableDeferred<BootSlotsState>().also { activeRefresh = it }
            }
        }
        existing?.let { return it.await() }

        val deferred = owned!!
        return try {
            val updated = opMutex.withLock {
                if (switchInFlight.get()) return@withLock _state.value
                _state.update { it.copy(loading = true) }
                onLane(Lane.DISCOVERY) {
                    queryState(explicitRootRequest = requestRoot)
                }.also { next ->
                    _state.value = next
                }
            }
            deferred.complete(updated)
            updated
        } catch (t: Throwable) {
            _state.update { it.copy(loading = false) }
            deferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(refreshLock) {
                if (activeRefresh === deferred) activeRefresh = null
            }
        }
    }

    /**
     * Switches the next boot slot via `bootctl set-active-boot-slot`.
     *
     * Safety conditions are rechecked immediately before executing. Selecting a slot marked
     * unbootable requires [confirmUnbootable] = true. Authoritative readback is always performed
     * afterward before reporting [SwitchOutcome.Verified].
     */
    suspend fun switchSlot(target: BootSlot, confirmUnbootable: Boolean = false): SwitchOutcome {
        if (!switchInFlight.compareAndSet(false, true)) return SwitchOutcome.Busy
        return try {
            opMutex.withLock {
                _state.update { it.copy(switchingTo = target, loading = false) }
                onLane(Lane.INTERACTIVE) {
                    val precheck = queryState(explicitRootRequest = false)
                    if (precheck.visibility != BootSlotVisibility.VISIBLE) {
                        val finalState = precheck.copy(switchingTo = null)
                        _state.value = finalState
                        return@onLane SwitchOutcome.Failed("Boot slot switching is not supported on this device.", finalState)
                    }
                    precheck.restriction?.let { restriction ->
                        val finalState = precheck.copy(switchingTo = null)
                        _state.value = finalState
                        return@onLane SwitchOutcome.Blocked(restriction, finalState)
                    }
                    if (precheck.nextBootAvailability == NextBootAvailability.KNOWN && precheck.nextBootSlot == target) {
                        val finalState = precheck.copy(switchingTo = null)
                        _state.value = finalState
                        return@onLane SwitchOutcome.AlreadySelected(target, finalState)
                    }
                    if (precheck.info(target).bootable == SlotFlag.FALSE && !confirmUnbootable) {
                        val finalState = precheck.copy(switchingTo = null)
                        _state.value = finalState
                        return@onLane SwitchOutcome.ConfirmationRequired(target, finalState)
                    }
                    val bootctl = cachedBootctlPath
                    if (bootctl.isNullOrBlank()) {
                        val finalState = precheck.copy(
                            restriction = BootSlotRestriction.BootctlMissing,
                            switchingTo = null,
                        )
                        _state.value = finalState
                        return@onLane SwitchOutcome.Blocked(BootSlotRestriction.BootctlMissing, finalState)
                    }

                    // Keep switchingTo visible while set-active-boot-slot and authoritative readback run.
                    _state.value = precheck.copy(switchingTo = target, loading = false)

                    val setResult = priv.run("${q(bootctl)} set-active-boot-slot ${target.index}", timeoutMs = COMMAND_TIMEOUT_MS)
                    if (setResult.code == 127) {
                        cachedBootctlPath = null
                    }

                    val readback = queryState(explicitRootRequest = false).copy(switchingTo = null)
                    _state.value = readback

                    if (!setResult.ok) {
                        val detail = firstMeaningfulMessage(setResult.err, setResult.out) ?: setResult.error
                        return@onLane SwitchOutcome.Failed(detail, readback)
                    }

                    when (readback.nextBootAvailability) {
                        NextBootAvailability.KNOWN -> {
                            if (readback.nextBootSlot == target) {
                                SwitchOutcome.Verified(target, readback)
                            } else {
                                SwitchOutcome.VerificationMismatch(target, readback.nextBootSlot, readback)
                            }
                        }
                        NextBootAvailability.UNSUPPORTED -> SwitchOutcome.Unverified(target, readback)
                        NextBootAvailability.UNAVAILABLE -> SwitchOutcome.VerificationMismatch(target, null, readback)
                    }
                }
            }
        } finally {
            _state.update { if (it.switchingTo != null) it.copy(switchingTo = null) else it }
            switchInFlight.set(false)
        }
    }

    private suspend fun readStaticProps(): StaticProps {
        staticProps?.let { return it }
        return withContext(Dispatchers.IO) {
            val running = BootSlot.fromSuffix(propReader("ro.boot.slot_suffix"))
                ?: BootSlot.fromSuffix(propReader("ro.boot.slot"))
            val abUpdate = propReader("ro.build.ab_update") == "true"
            val virtualAb = propReader("ro.virtual_ab.enabled") == "true" ||
                propReader("ro.virtual_ab.retrofit") == "true" ||
                propReader("ro.virtual_ab.compression.enabled") == "true"
            StaticProps(running, abUpdate, virtualAb).also { staticProps = it }
        }
    }

    private suspend fun queryState(explicitRootRequest: Boolean): BootSlotsState {
        val props = readStaticProps()

        // Confirmed A-only by static system properties when root is not already active: avoid
        // prompting for root unnecessarily on A-only devices.
        if (!props.indicatesAb && !priv.isRoot && !explicitRootRequest) {
            return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
        }

        val hasRoot = if (explicitRootRequest) priv.request() else priv.ensure()
        if (!hasRoot) {
            if (!props.indicatesAb) {
                return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
            }
            val restriction = if (priv.state.value == RootState.DENIED) {
                BootSlotRestriction.RootDenied
            } else {
                BootSlotRestriction.RootRequired
            }
            return BootSlotsState(
                visibility = BootSlotVisibility.VISIBLE,
                virtualAb = props.virtualAb,
                runningSlot = props.propRunningSlot,
                nextBootSlot = null,
                nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                restriction = restriction,
            )
        }

        val script = buildQueryScript(
            cachedPath = cachedBootctlPath,
            aidlHelperPath = aidlHelperPath,
            querySlotCount = cachedSlotCount == null,
            queryActiveSlot = cachedSupportsActiveBootSlot != false,
            queryMergeStatus = cachedSupportsMergeStatus != false,
            sysRoot = sysRoot,
        )
        val result = priv.run(script, timeoutMs = COMMAND_TIMEOUT_MS)

        if (result.code < 0) {
            if (!props.indicatesAb && cachedSlotCount == null) {
                return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
            }
            val restriction = when (result.code) {
                ShellResult.NO_ROOT -> if (priv.state.value == RootState.DENIED) {
                    BootSlotRestriction.RootDenied
                } else {
                    BootSlotRestriction.RootRequired
                }
                else -> BootSlotRestriction.HalUnavailable(result.error)
            }
            return BootSlotsState(
                visibility = BootSlotVisibility.VISIBLE,
                virtualAb = props.virtualAb,
                runningSlot = props.propRunningSlot,
                nextBootSlot = null,
                nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                restriction = restriction,
            )
        }

        val parsed = parseBatch(result)
        if (parsed.bootctlMissing) {
            cachedBootctlPath = null
            if (!props.indicatesAb) {
                return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
            }
            return BootSlotsState(
                visibility = BootSlotVisibility.VISIBLE,
                virtualAb = props.virtualAb,
                runningSlot = props.propRunningSlot,
                nextBootSlot = null,
                nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                restriction = BootSlotRestriction.BootctlMissing,
            )
        }

        parsed.bootctlPath?.takeIf { it.isNotBlank() }?.let { cachedBootctlPath = it }

        val numCmd = parsed.commands["num_slots"]
        val slotCount = cachedSlotCount ?: numCmd?.takeIf { it.code == 0 }?.out?.firstOrNull()?.trim()?.toIntOrNull()
        if (slotCount != null) {
            cachedSlotCount = slotCount
            if (slotCount < 2) {
                if (!props.indicatesAb || props.propRunningSlot == null) {
                    return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
                }
                return BootSlotsState(
                    visibility = BootSlotVisibility.VISIBLE,
                    virtualAb = props.virtualAb,
                    runningSlot = props.propRunningSlot,
                    nextBootSlot = null,
                    nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                    restriction = BootSlotRestriction.HalUnavailable("Boot Control HAL reported $slotCount slot(s)"),
                )
            }
            if (slotCount > 2) {
                return BootSlotsState(
                    visibility = BootSlotVisibility.VISIBLE,
                    virtualAb = props.virtualAb,
                    runningSlot = props.propRunningSlot,
                    nextBootSlot = null,
                    nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                    restriction = BootSlotRestriction.HalUnavailable("Unsupported slot count ($slotCount)"),
                )
            }
        } else if (numCmd != null) {
            if (!props.indicatesAb) {
                return BootSlotsState(visibility = BootSlotVisibility.HIDDEN)
            }
            val detail = firstMeaningfulMessage(numCmd.err, numCmd.out) ?: "Exit code ${numCmd.code}"
            return BootSlotsState(
                visibility = BootSlotVisibility.VISIBLE,
                virtualAb = props.virtualAb,
                runningSlot = props.propRunningSlot,
                nextBootSlot = null,
                nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                restriction = BootSlotRestriction.HalUnavailable(detail),
            )
        }

        val currentCmd = parsed.commands["current_slot"]
        val halRunningSlot = currentCmd?.takeIf { it.code == 0 }?.out?.firstOrNull()?.let(BootSlot::fromIndex)
        val runningSlot = halRunningSlot ?: props.propRunningSlot

        // If the cached slotCount skipped get-number-slots and get-current-slot now fails with a
        // HAL/SELinux/binary error, clear cached backend so retry re-probes all candidates.
        if (currentCmd != null && halRunningSlot == null) {
            cachedBootctlPath = null
            cachedSlotCount = null
            if (currentCmd.code == 127) {
                return BootSlotsState(
                    visibility = BootSlotVisibility.VISIBLE,
                    virtualAb = props.virtualAb,
                    runningSlot = props.propRunningSlot,
                    nextBootSlot = null,
                    nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                    restriction = BootSlotRestriction.BootctlMissing,
                )
            }
            val detail = firstMeaningfulMessage(currentCmd.err, currentCmd.out) ?: "Exit code ${currentCmd.code}"
            return BootSlotsState(
                visibility = BootSlotVisibility.VISIBLE,
                virtualAb = props.virtualAb,
                runningSlot = runningSlot,
                nextBootSlot = null,
                nextBootAvailability = NextBootAvailability.UNAVAILABLE,
                restriction = BootSlotRestriction.HalUnavailable(detail),
            )
        }

        // Next boot slot: NEVER assume runningSlot when get-active-boot-slot cannot be queried.
        val (nextBootSlot, nextBootAvailability) = when {
            cachedSupportsActiveBootSlot == false -> null to NextBootAvailability.UNSUPPORTED
            else -> {
                val activeCmd = parsed.commands["active_slot"]
                val parsedSlot = activeCmd?.takeIf { it.code == 0 }?.out?.firstOrNull()?.let(BootSlot::fromIndex)
                when {
                    parsedSlot != null -> {
                        cachedSupportsActiveBootSlot = true
                        parsedSlot to NextBootAvailability.KNOWN
                    }
                    activeCmd != null && isUnsupportedError(
                        activeCmd.code,
                        activeCmd.err.joinToString("\n"),
                        activeCmd.out.joinToString("\n"),
                    ) -> {
                        cachedSupportsActiveBootSlot = false
                        null to NextBootAvailability.UNSUPPORTED
                    }
                    else -> null to NextBootAvailability.UNAVAILABLE
                }
            }
        }

        val slots = mapOf(
            BootSlot.A to BootSlotInfo(
                slot = BootSlot.A,
                bootable = parseSlotFlag(parsed.commands["bootable_0"]),
                markedSuccessful = parseSlotFlag(parsed.commands["success_0"]),
            ),
            BootSlot.B to BootSlotInfo(
                slot = BootSlot.B,
                bootable = parseSlotFlag(parsed.commands["bootable_1"]),
                markedSuccessful = parseSlotFlag(parsed.commands["success_1"]),
            ),
        )

        val mergeStatus = when {
            cachedSupportsMergeStatus == false -> SnapshotMergeStatus.UNSUPPORTED
            else -> {
                val mergeCmd = parsed.commands["merge_status"]
                val status = parseMergeStatus(mergeCmd)
                when (status) {
                    SnapshotMergeStatus.NONE,
                    SnapshotMergeStatus.CANCELLED,
                    SnapshotMergeStatus.SNAPSHOTTED,
                    SnapshotMergeStatus.MERGING,
                    -> cachedSupportsMergeStatus = true
                    SnapshotMergeStatus.UNSUPPORTED -> cachedSupportsMergeStatus = false
                    SnapshotMergeStatus.UNKNOWN,
                    SnapshotMergeStatus.ERROR,
                    -> Unit
                }
                status
            }
        }

        val restriction = evaluateSafetyRestriction(
            flashInProgress = flashBusy(),
            virtualAb = props.virtualAb,
            mergeStatus = mergeStatus,
            bootId = parsed.bootId,
            otaCompletedBootId = parsed.otaCompletedBootId,
            otaNextOperation = parsed.otaNextOperation,
        )

        return BootSlotsState(
            visibility = BootSlotVisibility.VISIBLE,
            virtualAb = props.virtualAb,
            runningSlot = runningSlot,
            nextBootSlot = nextBootSlot,
            nextBootAvailability = nextBootAvailability,
            slots = slots,
            mergeStatus = mergeStatus,
            restriction = restriction,
        )
    }

    companion object {
        private const val COMMAND_TIMEOUT_MS = 10_000L

        internal fun buildQueryScript(
            cachedPath: String?,
            aidlHelperPath: String? = null,
            querySlotCount: Boolean,
            queryActiveSlot: Boolean,
            queryMergeStatus: Boolean,
            sysRoot: String = "",
        ): String {
            val rootPrefix = sysRoot.trimEnd('/')
            val bootIdPath = q("$rootPrefix/proc/sys/kernel/random/boot_id")
            val otaCompletedPath = q("$rootPrefix/data/misc/update_engine/prefs/update-completed-on-boot-id")
            val otaNextOpPath = q("$rootPrefix/data/misc/update_engine/prefs/update-state-next-operation")

            return buildString {
                append(SHELL_PRINT_LINE)
                append("kp_run() {\n")
                append("  kp_tag=\$1; shift\n")
                append("  kp_line \"@@ERR_BEGIN \$kp_tag\" >&2\n")
                append("  kp_out=\$(\"\$@\")\n")
                append("  kp_rc=\$?\n")
                append("  kp_line \"@@ERR_END \$kp_tag\" >&2\n")
                append("  kp_line \"@@RC \$kp_tag \$kp_rc\"\n")
                append("  if [ -n \"\$kp_out\" ]; then\n")
                append("    kp_line \"@@OUT_BEGIN \$kp_tag\"\n")
                append("    kp_line \"\$kp_out\"\n")
                append("    kp_line \"@@OUT_END \$kp_tag\"\n")
                append("  fi\n")
                append("}\n")
                append("kp_b=\n")
                append("kp_probed_slots=\n")
                if (!cachedPath.isNullOrBlank()) {
                    append("if [ -x ${q(cachedPath)} ]; then kp_b=${q(cachedPath)}; fi\n")
                }
                append("if [ -z \"\$kp_b\" ]; then\n")
                append("  kp_seen=\n")
                append("  kp_tried=0\n")
                append("  kp_last_cand=\n")
                append("  kp_try_cand() {\n")
                append("    kp_c=\$1\n")
                append("    [ -n \"\$kp_c\" ] && [ -x \"\$kp_c\" ] || return 1\n")
                append("    case \":\$kp_seen:\" in *\":\$kp_c:\"*) return 1 ;; esac\n")
                append("    kp_seen=\"\$kp_seen:\$kp_c\"\n")
                append("    kp_tried=1\n")
                append("    kp_out=\$(\"\$kp_c\" get-number-slots 2>/dev/null)\n")
                append("    kp_rc=\$?\n")
                append("    if [ \"\$kp_rc\" -eq 0 ]; then\n")
                append("      case \"\$kp_out\" in\n")
                append("        [0-9]|[0-9][0-9])\n")
                append("          kp_b=\$kp_c\n")
                append("          kp_probed_slots=\$kp_out\n")
                append("          return 0\n")
                append("          ;;\n")
                append("      esac\n")
                append("    fi\n")
                append("    kp_last_cand=\$kp_c\n")
                append("    return 1\n")
                append("  }\n")
                // Prefer the bundled native AIDL Boot Control HAL helper first (exits immediately
                // on HIDL-only devices), then probe every standard and PATH bootctl binary so an
                // outdated HIDL v1.0 binary in one location cannot mask a working binary elsewhere.
                if (!aidlHelperPath.isNullOrBlank()) {
                    append("  kp_try_cand ${q(aidlHelperPath)}\n")
                }
                append("  if [ -z \"\$kp_b\" ]; then\n")
                append("    for kp_p in /system/bin/bootctl /system_ext/bin/bootctl /product/bin/bootctl /vendor/bin/bootctl /odm/bin/bootctl; do\n")
                append("      kp_try_cand \"\$kp_p\" && break\n")
                append("    done\n")
                append("  fi\n")
                append("  if [ -z \"\$kp_b\" ]; then\n")
                append("    kp_old_ifs=\$IFS; IFS=:\n")
                append("    for kp_d in \$PATH; do\n")
                append("      IFS=\$kp_old_ifs\n")
                append("      [ -n \"\$kp_d\" ] && kp_try_cand \"\$kp_d/bootctl\" && break\n")
                append("    done\n")
                append("    IFS=\$kp_old_ifs\n")
                append("  fi\n")
                append("  if [ -z \"\$kp_b\" ]; then\n")
                append("    if [ \"\$kp_tried\" -eq 0 ]; then\n")
                append("      kp_line \"@@BOOTCTL_MISSING\"\n")
                append("    elif [ -n \"\$kp_last_cand\" ]; then\n")
                append("      kp_run num_slots \"\$kp_last_cand\" get-number-slots\n")
                append("    else\n")
                append("      kp_line \"@@BOOTCTL_MISSING\"\n")
                append("    fi\n")
                append("    exit 0\n")
                append("  fi\n")
                append("fi\n")
                append("kp_line \"@@BOOTCTL \$kp_b\"\n")
                if (querySlotCount) {
                    append("if [ -n \"\$kp_probed_slots\" ]; then\n")
                    append("  kp_line \"@@RC num_slots 0\"\n")
                    append("  kp_line \"@@OUT_BEGIN num_slots\"\n")
                    append("  kp_line \"\$kp_probed_slots\"\n")
                    append("  kp_line \"@@OUT_END num_slots\"\n")
                    append("  kp_rc=0; kp_out=\$kp_probed_slots\n")
                    append("else\n")
                    append("  kp_run num_slots \"\$kp_b\" get-number-slots\n")
                    append("fi\n")
                    append("if [ \"\$kp_rc\" -ne 0 ] || [ \"\$kp_out\" != \"2\" ]; then exit 0; fi\n")
                }
                append("kp_run current_slot \"\$kp_b\" get-current-slot\n")
                if (queryActiveSlot) {
                    append("kp_run active_slot \"\$kp_b\" get-active-boot-slot\n")
                }
                append("kp_run bootable_0 \"\$kp_b\" is-slot-bootable 0\n")
                append("kp_run bootable_1 \"\$kp_b\" is-slot-bootable 1\n")
                append("kp_run success_0 \"\$kp_b\" is-slot-marked-successful 0\n")
                append("kp_run success_1 \"\$kp_b\" is-slot-marked-successful 1\n")
                if (queryMergeStatus) {
                    append("kp_run merge_status \"\$kp_b\" get-snapshot-merge-status\n")
                }
                append("if [ -r $bootIdPath ]; then\n")
                append("  IFS= read -r kp_bid < $bootIdPath 2>/dev/null\n")
                append("  kp_line \"@@BOOT_ID \$kp_bid\"\n")
                append("fi\n")
                append("if [ -r $otaCompletedPath ]; then\n")
                append("  IFS= read -r kp_ucid < $otaCompletedPath 2>/dev/null\n")
                append("  kp_line \"@@OTA_COMPLETED_BOOT_ID \$kp_ucid\"\n")
                append("fi\n")
                append("if [ -r $otaNextOpPath ]; then\n")
                append("  IFS= read -r kp_uop < $otaNextOpPath 2>/dev/null\n")
                append("  kp_line \"@@OTA_NEXT_OP \$kp_uop\"\n")
                append("fi\n")
                append("true\n")
            }
        }

        internal fun parseBatch(result: ShellResult): ParsedBatch {
            var bootctlMissing = false
            var bootctlPath: String? = null
            var bootId: String? = null
            var otaCompletedBootId: String? = null
            var otaNextOperation: Long? = null

            val codes = LinkedHashMap<String, Int>()
            val outs = LinkedHashMap<String, MutableList<String>>()
            val errs = LinkedHashMap<String, MutableList<String>>()

            var currentOutTag: String? = null
            for (line in result.out) {
                if (currentOutTag != null) {
                    if (line == "@@OUT_END $currentOutTag") {
                        currentOutTag = null
                    } else {
                        outs.getOrPut(currentOutTag) { mutableListOf() }.add(line)
                    }
                    continue
                }
                when {
                    line == "@@BOOTCTL_MISSING" -> bootctlMissing = true
                    line.startsWith("@@BOOTCTL ") -> bootctlPath = line.removePrefix("@@BOOTCTL ").trim()
                    line.startsWith("@@RC ") -> {
                        val parts = line.removePrefix("@@RC ").trim().split(' ')
                        val tag = parts.getOrNull(0)
                        val rc = parts.getOrNull(1)?.toIntOrNull()
                        if (tag != null && rc != null) codes[tag] = rc
                    }
                    line.startsWith("@@OUT_BEGIN ") -> {
                        currentOutTag = line.removePrefix("@@OUT_BEGIN ").trim()
                        outs.getOrPut(currentOutTag) { mutableListOf() }
                    }
                    line.startsWith("@@BOOT_ID ") -> bootId = line.removePrefix("@@BOOT_ID ").trim().takeIf { it.isNotEmpty() }
                    line.startsWith("@@OTA_COMPLETED_BOOT_ID ") ->
                        otaCompletedBootId = line.removePrefix("@@OTA_COMPLETED_BOOT_ID ").trim().takeIf { it.isNotEmpty() }
                    line.startsWith("@@OTA_NEXT_OP ") ->
                        otaNextOperation = line.removePrefix("@@OTA_NEXT_OP ").trim().toLongOrNull()
                }
            }

            var currentErrTag: String? = null
            for (line in result.err) {
                if (currentErrTag != null) {
                    if (line == "@@ERR_END $currentErrTag") {
                        currentErrTag = null
                    } else if (line.isNotBlank()) {
                        errs.getOrPut(currentErrTag) { mutableListOf() }.add(line)
                    }
                    continue
                }
                if (line.startsWith("@@ERR_BEGIN ")) {
                    currentErrTag = line.removePrefix("@@ERR_BEGIN ").trim()
                    errs.getOrPut(currentErrTag) { mutableListOf() }
                }
            }

            val commands = codes.mapValues { (tag, code) ->
                CmdOutput(code, outs[tag].orEmpty(), errs[tag].orEmpty())
            }
            return ParsedBatch(
                bootctlMissing = bootctlMissing,
                bootctlPath = bootctlPath,
                commands = commands,
                bootId = bootId,
                otaCompletedBootId = otaCompletedBootId,
                otaNextOperation = otaNextOperation,
            )
        }

        internal fun isUnsupportedError(code: Int, err: String, out: String = ""): Boolean {
            if (code == 0) return false
            val combined = "$err\n$out".lowercase()
            if ("permission denied" in combined || "avc:" in combined || "selinux" in combined ||
                "operation not permitted" in combined) {
                return false
            }
            if (code == 64 || code == 69) return true // EX_USAGE, EX_UNAVAILABLE
            return "hal does not support" in combined ||
                "does not support" in combined ||
                "unsupported" in combined ||
                "unknown command" in combined ||
                "unrecognized" in combined ||
                "usage:" in combined ||
                "not implemented" in combined
        }

        internal fun parseSlotFlag(cmd: CmdOutput?): SlotFlag {
            if (cmd == null) return SlotFlag.UNKNOWN
            val out = cmd.out.joinToString("\n").trim()
            val err = cmd.err.joinToString("\n").trim()
            val lowerOut = out.lowercase()
            if (isUnsupportedError(cmd.code, err, out)) return SlotFlag.UNSUPPORTED
            if (cmd.code == 0) {
                return when (lowerOut) {
                    "", "1", "true" -> SlotFlag.TRUE
                    "0", "false" -> SlotFlag.FALSE
                    else -> SlotFlag.UNKNOWN
                }
            }
            // AOSP bootctl.cpp returns EX_SOFTWARE (70) — or 1 on some vendor forks — with empty
            // stderr and empty/"0"/"false" stdout for a genuine negative result. Any stderr message
            // or other exit code indicates a command or HAL failure rather than FALSE.
            if (err.isEmpty() && (cmd.code == 70 || cmd.code == 1)) {
                if (lowerOut.isEmpty() || lowerOut == "0" || lowerOut == "false") {
                    return SlotFlag.FALSE
                }
            }
            return SlotFlag.UNKNOWN
        }

        internal fun parseMergeStatus(cmd: CmdOutput?): SnapshotMergeStatus {
            if (cmd == null) return SnapshotMergeStatus.ERROR
            val out = cmd.out.joinToString("\n").trim()
            val err = cmd.err.joinToString("\n").trim()
            if (isUnsupportedError(cmd.code, err, out)) return SnapshotMergeStatus.UNSUPPORTED
            if (cmd.code != 0) return SnapshotMergeStatus.ERROR
            return when (out.lowercase()) {
                "none" -> SnapshotMergeStatus.NONE
                "cancelled", "canceled" -> SnapshotMergeStatus.CANCELLED
                "snapshotted" -> SnapshotMergeStatus.SNAPSHOTTED
                "merging" -> SnapshotMergeStatus.MERGING
                "unknown" -> SnapshotMergeStatus.UNKNOWN
                else -> SnapshotMergeStatus.ERROR
            }
        }

        internal fun evaluateSafetyRestriction(
            flashInProgress: Boolean,
            virtualAb: Boolean,
            mergeStatus: SnapshotMergeStatus,
            bootId: String?,
            otaCompletedBootId: String?,
            otaNextOperation: Long?,
        ): BootSlotRestriction? {
            if (flashInProgress) return BootSlotRestriction.FlashInProgress
            when (mergeStatus) {
                SnapshotMergeStatus.MERGING -> return BootSlotRestriction.SnapshotMerging
                SnapshotMergeStatus.SNAPSHOTTED -> return BootSlotRestriction.SnapshotPending
                SnapshotMergeStatus.UNKNOWN,
                SnapshotMergeStatus.UNSUPPORTED,
                SnapshotMergeStatus.ERROR,
                -> if (virtualAb) return BootSlotRestriction.VirtualAbStatusUnverifiable
                SnapshotMergeStatus.NONE,
                SnapshotMergeStatus.CANCELLED,
                -> Unit
            }
            if (otaNextOperation != null && otaNextOperation > 0L) return BootSlotRestriction.OtaInProgress
            if (!bootId.isNullOrBlank() && bootId == otaCompletedBootId) return BootSlotRestriction.OtaPendingReboot
            return null
        }

        private fun firstMeaningfulMessage(err: List<String>, out: List<String>): String? =
            err.firstOrNull { it.isNotBlank() }?.trim()
                ?: out.firstOrNull { it.isNotBlank() }?.trim()
    }
}
