package io.github.kernelpilot

import io.github.kernelpilot.data.DisplayRatePolicy
import io.github.kernelpilot.data.DisplayPanelMode
import io.github.kernelpilot.data.DisplayPanelModes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRatePolicyTest {
    @Test fun acceptsAospInfinityAndPreservesNumericDeviceDefaults() {
        val policy = DisplayRatePolicy.parse(listOf(" Infinity ", "-1.0"))
        assertEquals(DisplayRatePolicy("Infinity", "-1.0"), policy)
        assertEquals(Float.POSITIVE_INFINITY, policy?.minHz)
        assertTrue(policy?.matches(DisplayRatePolicy("Infinity", "-1")) == true)
        assertEquals(DisplayRatePolicy("null", "120.0"), DisplayRatePolicy.parse(listOf("null", "120.0")))
    }

    @Test fun rejectsMalformedSettingsOutput() {
        assertNull(DisplayRatePolicy.parse(listOf("60")))
        assertNull(DisplayRatePolicy.parse(listOf("Error while accessing settings", "120")))
        assertNull(DisplayRatePolicy.parse(listOf("NaN", "120")))
    }

    @Test fun forcing60ReplacesTheDeveloperOptionsFloorAndPeak() {
        for (min in listOf("Infinity", "120.0")) {
            val prior = DisplayRatePolicy(min, "120.0")
            assertEquals(120f, prior.limitAt(120f))
            assertTrue(prior.forcedAt(120f))
        }
        val forced = DisplayRatePolicy.forRate(60f, force = true)
        assertEquals(DisplayRatePolicy("60.0", "60.0"), forced)
        assertEquals(60f, forced.limitAt(120f))
        assertTrue(forced.forcedAt(120f))
        assertEquals(DisplayRatePolicy("0.0", "60.0"), DisplayRatePolicy.forRate(60f, force = false))
    }

    @Test fun findsPrimaryPanelRatesBeyondAppModesAndPrefersItsCurrentResolution() {
        val full = DisplayPanelMode(1080, 2400, 60f)
        val system = DisplayPanelModes.parse("""
            mPhysicalDisplayId=9876543210
            mSfDisplayModes=
              DisplayMode{id=1, width=1080, height=2400, peakRefreshRate=60.0, vsyncRate=60.0}
              DisplayMode{id=2, width=720, height=1600, peakRefreshRate=185.0, vsyncRate=370.0}
            mActiveSfDisplayMode=DisplayMode{id=1}
            mPhysicalDisplayId=11
            mSfDisplayModes=
              DisplayMode{id=3, width=1920, height=1080, peakRefreshRate=240.0}
            mActiveSfDisplayMode=DisplayMode{id=3}
            mBaseDisplayInfo=DisplayInfo{"Panel", displayId 0, supportedModes [{id=1, width=1080, height=2400, fps=60.0}, {id=2, width=1080, height=2400, fps=120.0, alternativeRefreshRates=[60.0]}], appsSupportedModes [{id=1, width=1080, height=2400, fps=60.0}], uniqueId "local:9876543210"}
            mBaseDisplayInfo=DisplayInfo{"External", displayId 1, supportedModes [{id=3, width=1920, height=1080, fps=240.0}], uniqueId "local:11"}
        """.trimIndent().lines())
        val otherResolutionAt60 = DisplayPanelMode(1440, 3200, 60f)
        val choices = DisplayPanelModes.choices(full, system + listOf(otherResolutionAt60, full))
        assertEquals(listOf(full, DisplayPanelMode(1080, 2400, 120f), DisplayPanelMode(720, 1600, 185f)), choices)
        val profileChoices = DisplayPanelModes.profileChoices(full, system + listOf(otherResolutionAt60, full))
        assertEquals(listOf(full, DisplayPanelMode(1080, 2400, 120f)), profileChoices)
    }

    @Test fun readsTheFrameworkDefaultSeparatelyFromThePeak() {
        val info = DisplayPanelModes.panelInfo(listOf(
            "  mDefaultRefreshRate: 120.0",
            "  mDefaultPeakRefreshRate: 144.0",
        ))
        assertEquals(120f, info.frameworkDefaultRate)
        assertNull(DisplayPanelModes.panelInfo(listOf("  mDefaultPeakRefreshRate: 144.0")).frameworkDefaultRate)
        assertNull(DisplayPanelModes.panelInfo(listOf("  mDefaultRefreshRate: 0.0")).frameworkDefaultRate)
    }
}
