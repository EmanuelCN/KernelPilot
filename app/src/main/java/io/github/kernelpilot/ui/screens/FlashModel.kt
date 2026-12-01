package io.github.kernelpilot.ui.screens

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.Ak3Check
import io.github.kernelpilot.flash.Ak3Info
import io.github.kernelpilot.flash.AnyKernel
import io.github.kernelpilot.flash.Check
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.ImageInfo
import io.github.kernelpilot.flash.Images
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** A downloaded update handed from the Flasher screen to the manual flasher. */
object PendingFlash { @Volatile var file: File? = null }

sealed interface Picked {
    data class Image(val file: File, val name: String, val info: ImageInfo, val partitions: List<String>) : Picked {
        fun targets(layout: PartitionLayout?) =
            layout?.partitions?.filter { it.name in partitions }.orEmpty()

        fun defaultTarget(layout: PartitionLayout?): Partition? {
            val targets = targets(layout)
            // Recovery and boot can share a header. Require a deliberate choice when recovery is offered.
            return targets.takeUnless { it.any { target -> target.name == "recovery" } }
                ?.firstOrNull { it.slot == layout?.activeSlot }
        }
    }
    data class Ak3(val file: File, val name: String, val info: Ak3Info, val deviceOk: Boolean) : Picked
    data class Invalid(val reason: String) : Picked
}

enum class Phase { PICK, INSPECTING, READY, PREFLIGHT, CONFIRM, RUNNING, DONE, FAILED }

data class FlashUi(
    val phase: Phase = Phase.PICK,
    val layout: PartitionLayout? = null,
    val layoutError: Boolean = false,
    val picked: Picked? = null,
    val target: Partition? = null,
    val checks: List<Check> = emptyList(),
    val message: String? = null,
    val recoveryFlashed: Boolean = false,
)

/**
 * Manual flasher flow: pick -> inspect -> choose exact target -> preflight -> explicit
 * confirmation -> verified backup -> write -> readback verification. Any failed check stops it.
 */
class FlashViewModel : ViewModel() {
    val flasher = graph.flasher
    private val _ui = MutableStateFlow(FlashUi())
    val ui: StateFlow<FlashUi> = _ui.asStateFlow()
    private val _log = MutableStateFlow(FlashLog(flasher.logsDir))
    val log: StateFlow<FlashLog> = _log.asStateFlow()

    init {
        viewModelScope.launch {
            val l = Partitions.discover(graph.priv)
            _ui.value = _ui.value.copy(layout = l, layoutError = l == null)
            PendingFlash.file?.let { f -> PendingFlash.file = null; inspect(f, f.name, manual = false) }
        }
        // Re-attach to a flash that kept running while this screen was gone.
        viewModelScope.launch {
            graph.flashOps.current.collect { op ->
                if (op == null || op.kind != KIND) return@collect
                _log.value = op.log
                _ui.value = _ui.value.copy(
                    phase = when { op.running -> Phase.RUNNING; op.ok == true -> Phase.DONE; else -> Phase.FAILED },
                    message = op.message,
                    recoveryFlashed = op.ok == true && op.recoveryImage,
                )
            }
        }
    }

    fun pick(uri: Uri, name: String) = viewModelScope.launch {
        _ui.value = _ui.value.copy(phase = Phase.INSPECTING, picked = null, target = null, checks = emptyList())
        val f = withContext(Dispatchers.IO) {
            val dest = File(graph.app.filesDir, "flash/input").apply { parentFile?.mkdirs(); delete() }
            graph.app.contentResolver.openInputStream(uri)?.use { i -> dest.outputStream().use { i.copyTo(it) } }
            dest.takeIf { it.exists() && it.length() > 0 }
        }
        if (f == null) { _ui.value = _ui.value.copy(phase = Phase.READY, picked = Picked.Invalid("Could not read the file")); return@launch }
        inspect(f, name, manual = true)
    }

    private suspend fun inspect(f: File, name: String, manual: Boolean) {
        _ui.value = _ui.value.copy(phase = Phase.INSPECTING)
        val picked = withContext(Dispatchers.IO) {
            val head = f.inputStream().use { i -> ByteArray(4).also { i.read(it) } }
            if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
                when (val c = AnyKernel.inspect(f)) {
                    is Ak3Check.Invalid -> Picked.Invalid(c.reason)
                    is Ak3Check.Valid -> {
                        val names = listOf("ro.product.device", "ro.build.product", "ro.product.vendor.device", "ro.product.name").map(Partitions::prop).filter { it.isNotBlank() }
                        Picked.Ak3(f, name, c.info, AnyKernel.deviceMatches(c.info, names))
                    }
                }
            } else {
                val info = Images.parseFile(f)
                val partitions = if (manual) Images.manualPartitions(info, name) else info.kind.partitions
                when {
                    partitions.isNotEmpty() -> Picked.Image(f, name, info, partitions)
                    manual && Images.isRecoveryName(name) ->
                        Picked.Invalid("Recovery requires an Android boot-format image containing a ramdisk.")
                    else -> Picked.Invalid("Unsupported image (${info.kind}). Select an image for a supported partition.")
                }
            }
        }
        val defaultTarget = (picked as? Picked.Image)?.defaultTarget(_ui.value.layout)
        _ui.value = _ui.value.copy(phase = Phase.READY, picked = picked, target = defaultTarget)
    }

    fun choose(p: Partition) {
        val s = _ui.value
        if (s.phase == Phase.READY && p in (s.picked as? Picked.Image)?.targets(s.layout).orEmpty()) {
            _ui.value = s.copy(target = p, checks = emptyList())
        }
    }

    fun preflight() = viewModelScope.launch {
        val s = _ui.value
        when (val p = s.picked) {
            is Picked.Image -> {
                val t = s.target ?: return@launch
                _ui.value = s.copy(phase = Phase.PREFLIGHT)
                val checks = flasher.preflight(p.file, p.info, t)
                _ui.value = _ui.value.copy(phase = Phase.CONFIRM, checks = checks)
            }
            is Picked.Ak3 -> {
                val checks = listOf(
                    Check("AnyKernel3 package", true, p.info.kernelString ?: p.name),
                    Check("Device check", p.deviceOk, if (p.info.deviceCheck) "Supports: ${p.info.devices.joinToString()}" else "Package does not restrict devices"),
                    Check("Root", graph.priv.ensure(), "Required to run the installer"),
                    Check("Partitions found", s.layout != null, s.layout?.byNameDir ?: "Partition layout unavailable"),
                )
                _ui.value = s.copy(phase = Phase.CONFIRM, checks = checks)
            }
            else -> {}
        }
    }

    fun cancel() { _ui.value = _ui.value.copy(phase = Phase.READY, checks = emptyList()) }

    /**
     * Runs after explicit confirmation only. Backs up first; aborts if the backup fails. The work
     * runs in the process scope ([io.github.kernelpilot.flash.FlashOps]), not in this ViewModel.
     */
    fun run() {
        val s = _ui.value
        if (s.checks.any { !it.ok }) return
        val layout = s.layout ?: return
        val kernel = System.getProperty("os.version")
        val started = graph.flashOps.launch(
            KIND, graph.app.getString(io.github.kernelpilot.R.string.nav_flasher),
            recoveryImage = s.picked is Picked.Image && s.target?.name == "recovery",
        ) { log ->
            when (val p = s.picked) {
                is Picked.Image -> {
                    val t = s.target!!
                    flasher.backup(t, kernel, log)
                    flasher.flashImage(p.file, t, log)
                }
                is Picked.Ak3 -> {
                    // AK3 can touch boot, init_boot, vendor_boot or dtbo of the active slot: back up all present.
                    layout.partitions.filter { it.slot == layout.activeSlot && it.name in setOf("boot", "init_boot", "vendor_boot", "dtbo") }
                        .forEach { flasher.backup(it, kernel, log) }
                    if (!flasher.flashAk3(p.file, log)) throw io.github.kernelpilot.flash.FlashException("AnyKernel3 installer failed")
                }
                else -> throw io.github.kernelpilot.flash.FlashException("Nothing to flash")
            }
        }
        if (!started) _ui.value = s.copy(phase = Phase.FAILED, message = graph.app.getString(io.github.kernelpilot.R.string.flash_busy))
    }

    fun reset() {
        graph.flashOps.acknowledge()
        _ui.value = FlashUi(layout = _ui.value.layout, layoutError = _ui.value.layoutError)
    }

    companion object { const val KIND = "flash" }

    suspend fun showLogs() = graph.settings.get(Settings.flashShowLogs)
}
