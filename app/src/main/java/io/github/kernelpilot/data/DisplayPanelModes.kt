package io.github.kernelpilot.data

import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import kotlin.math.abs

internal data class DisplayPanelMode(val width: Int, val height: Int, val rate: Float) {
    fun sameResolution(other: DisplayPanelMode) = width == other.width && height == other.height
}

internal data class DisplayPanelInfo(
    val modes: List<DisplayPanelMode> = emptyList(),
    val frameworkDefaultRate: Float? = null,
)

internal data class DisplayRates(val active: DisplayPanelMode, val reportedRate: Float, val modes: List<DisplayPanelMode>)

internal fun DisplayManager.refreshRates(): DisplayRates? {
    val display = getDisplay(Display.DEFAULT_DISPLAY) ?: return null
    val mode = display.mode
    val active = DisplayPanelMode(mode.physicalWidth, mode.physicalHeight, mode.refreshRate)
    val modes = buildList {
        add(active)
        for (supported in display.supportedModes) {
            val option = DisplayPanelMode(supported.physicalWidth, supported.physicalHeight, supported.refreshRate)
            add(option)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                for (rate in supported.alternativeRefreshRates) add(option.copy(rate = rate))
            }
        }
    }
    return DisplayRates(active, display.refreshRate, modes)
}

internal fun Float?.matchesDisplayRate(rate: Float?): Boolean =
    this != null && rate != null && abs(this - rate) < 0.01f

/** DisplayManager lists system modes separately from the modes published to apps. */
internal object DisplayPanelModes {
    // Android's ICU engine requires literal closing delimiters to be escaped outside classes.
    private val primary = Regex("""\bdisplayId[= ]+0[,\s}]""")
    private val localId = Regex("\\buniqueId\\s+\"local:(-?\\d+)\"")
    private val supported = Regex("""[,\s]supportedModes\s*=?\s*\[((?:\s*\{[^}]*\}\s*,?)+)\]""")
    private val dimensions = Regex("""\bwidth=(\d+),\s*height=(\d+)""")
    private val rate = Regex("""\b(?:fps|peakRefreshRate|refreshRate)=(\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""")

    fun panelInfo(lines: List<String>): DisplayPanelInfo {
        val defaultPrefix = "mDefaultRefreshRate:"
        val defaultRate = lines.asSequence().map(String::trim)
            .filter { it.startsWith(defaultPrefix) }.singleOrNull()
            ?.removePrefix(defaultPrefix)?.trim()?.toFloatOrNull()
            ?.takeIf { it.isFinite() && it > 0f }
        return DisplayPanelInfo(parse(lines), defaultRate)
    }

    private fun primaryInfo(lines: List<String>) =
        lines.firstOrNull { it.trimStart().startsWith("mBaseDisplayInfo=") && primary.containsMatchIn(it) }

    fun activeRate(lines: List<String>): Float? {
        val builtIn = primaryInfo(lines)?.let { localId.find(it)?.groupValues?.get(1) }
        var physicalId: String? = null
        val active = lines.mapNotNull { line ->
            val field = line.trimStart()
            if (field.startsWith("mPhysicalDisplayId=")) physicalId = field.substringAfter('=').trim()
            if (field.startsWith("mActiveSfDisplayMode=") && (builtIn == null || physicalId == builtIn)) {
                parseMode(field)
            } else null
        }
        return active.singleOrNull()?.rate
    }

    fun parse(lines: List<String>): List<DisplayPanelMode> {
        val info = primaryInfo(lines) ?: return emptyList()
        val logicalModes = supported.find(info)?.groupValues?.get(1).orEmpty().split('}').mapNotNull(::parseMode)
        val builtIn = localId.find(info)?.groupValues?.get(1) ?: return logicalModes
        val physicalStart = lines.indexOfFirst { it.trim() == "mPhysicalDisplayId=$builtIn" }
        if (physicalStart < 0) return logicalModes
        val physicalModes = lines.asSequence().drop(physicalStart + 1)
            .takeWhile { !it.trimStart().startsWith("mPhysicalDisplayId=") }
            .dropWhile { it.trim() != "mSfDisplayModes=" }.drop(1)
            .takeWhile { it.trimStart().startsWith("DisplayMode{") }
            .mapNotNull(::parseMode)
            .toList()
        return (logicalModes + physicalModes).distinct()
    }

    private fun parseMode(text: String): DisplayPanelMode? {
        val (w, h) = dimensions.find(text)?.destructured ?: return null
        val width = w.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val height = h.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val hz = rate.find(text)?.groupValues?.get(1)?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0 } ?: return null
        return DisplayPanelMode(width, height, hz)
    }

    /** Prefer the current resolution when multiple modes provide the same rate. */
    fun choices(active: DisplayPanelMode, modes: List<DisplayPanelMode>): List<DisplayPanelMode> {
        val sorted = modes.filter { it.rate.isFinite() && it.rate > 0f }
            .sortedWith(compareByDescending<DisplayPanelMode> { it.sameResolution(active) }
                .thenByDescending { it.width.toLong() * it.height })
        return buildList<DisplayPanelMode> {
            for (mode in sorted) {
                if (none { it.rate.matchesDisplayRate(mode.rate) }) add(mode)
            }
        }.sortedBy { it.rate }
    }

    fun profileChoices(active: DisplayPanelMode, modes: List<DisplayPanelMode>): List<DisplayPanelMode> =
        choices(active, modes.filter { it.sameResolution(active) })
}
