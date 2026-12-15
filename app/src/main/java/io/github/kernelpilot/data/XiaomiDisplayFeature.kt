package io.github.kernelpilot.data

import androidx.annotation.Keep
import kotlin.system.exitProcess

/** Entry point for app_process in the privileged shell. Xiaomi's framework owns the HAL call. */
@Keep
internal object XiaomiDisplayFeature {
    @JvmStatic
    fun main(args: Array<String>) {
        val hz = args.singleOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: exitProcess(1)
        try {
            val type = Class.forName("miui.hardware.display.DisplayFeatureManager")
            val manager = type.getMethod("getInstance").invoke(null) ?: exitProcess(1)
            // MODE_SCREEN_FPS_DYNAMIC_ACCOMMODATION, as used by MISettings.
            type.getMethod("setScreenEffect", Integer.TYPE, Integer.TYPE).invoke(manager, 24, hz)
        } catch (_: ReflectiveOperationException) {
            exitProcess(1)
        }
    }
}
