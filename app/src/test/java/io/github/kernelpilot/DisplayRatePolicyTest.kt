package io.github.kernelpilot

import io.github.kernelpilot.data.DisplayPanelMode
import io.github.kernelpilot.data.DisplayPanelModes
import io.github.kernelpilot.data.DisplayRateController
import io.github.kernelpilot.data.DisplayRatePolicy
import io.github.kernelpilot.data.OemDisplayHints
import io.github.kernelpilot.data.OemDisplayRates
import io.github.kernelpilot.data.OemSettingKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun colorOsUpdatesOplusRefreshRateModeAndClearsConflictingUserRate() {
        val current = mapOf(
            OemSettingKey.OPLUS_SECURE to "3",
            OemSettingKey.USER_SYSTEM to "1",
        )
        assertEquals(
            mapOf(OemSettingKey.OPLUS_SECURE to "2", OemSettingKey.USER_SYSTEM to "60"),
            OemDisplayRates.targetOverrides(60f, force = true, highest = 120f, current = current),
        )
        assertEquals(
            mapOf(OemSettingKey.OPLUS_SECURE to "1", OemSettingKey.USER_SYSTEM to "90"),
            OemDisplayRates.targetOverrides(90f, force = false, highest = 120f, current = current),
        )
        assertEquals(
            mapOf(OemSettingKey.OPLUS_SECURE to "3", OemSettingKey.USER_SYSTEM to "120"),
            OemDisplayRates.targetOverrides(120f, force = true, highest = 120f, current = current),
        )
        assertEquals(
            mapOf(OemSettingKey.OPLUS_SECURE to "4", OemSettingKey.USER_SYSTEM to "144"),
            OemDisplayRates.targetOverrides(144f, force = true, highest = 144f, current = current),
        )
        // Fresh ColorOS install before Display Settings was touched still targets OPLUS_SECURE via ROM hints.
        assertEquals(
            mapOf(OemSettingKey.OPLUS_SECURE to "2"),
            OemDisplayRates.targetOverrides(60f, force = false, highest = 120f, current = emptyMap(), hints = OemDisplayHints(isOplus = true)),
        )
        // A stale min/peak=60 with OPLUS_SECURE=3 must not short-circuit as matching.
        val staleColorOs = DisplayRatePolicy("60.0", "60.0", mapOf(OemSettingKey.OPLUS_SECURE to "3"))
        val target60 = DisplayRatePolicy.forRate(60f, force = true, oem = mapOf(OemSettingKey.OPLUS_SECURE to "2"))
        assertFalse(staleColorOs.matches(target60))
        // When AOSP min/peak are unset, infer active limit from ColorOS mode.
        assertEquals(60f, DisplayRatePolicy("null", "null", mapOf(OemSettingKey.OPLUS_SECURE to "2")).limitAt(120f))
        assertEquals(120f, DisplayRatePolicy("null", "null", mapOf(OemSettingKey.OPLUS_SECURE to "3")).limitAt(120f))
    }

    @Test fun multiOemAdaptersTargetOnlyApplicableVendorKeys() {
        // Pure AOSP touches no vendor keys.
        assertTrue(OemDisplayRates.targetOverrides(60f, force = true, highest = 120f, current = emptyMap()).isEmpty())

        // Xiaomi HyperOS / MIUI
        val hyperOs = OemDisplayRates.targetOverrides(
            60f, force = true, highest = 120f,
            current = mapOf(OemSettingKey.MIUI_SECURE to "120", OemSettingKey.SMART_FPS_SYSTEM to "1"),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = true),
        )
        assertEquals(
            mapOf(
                OemSettingKey.USER_SECURE to "60",
                OemSettingKey.MIUI_SECURE to "60",
                OemSettingKey.SMART_FPS_SYSTEM to "0",
            ),
            hyperOs,
        )
        val hyperAdaptiveMax = OemDisplayRates.targetOverrides(
            120f, force = false, highest = 120f,
            current = mapOf(OemSettingKey.MIUI_SECURE to "60", OemSettingKey.SMART_FPS_SYSTEM to "0"),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = true),
        )
        assertEquals("1", hyperAdaptiveMax[OemSettingKey.SMART_FPS_SYSTEM])

        // Samsung One UI
        assertEquals(
            mapOf(OemSettingKey.SAMSUNG_MODE to "0", OemSettingKey.SAMSUNG_COVER_MODE to "0"),
            OemDisplayRates.targetOverrides(
                60f, force = false, highest = 120f,
                current = mapOf(OemSettingKey.SAMSUNG_MODE to "1", OemSettingKey.SAMSUNG_COVER_MODE to "1"),
                hints = OemDisplayHints(isSamsung = true),
            ),
        )
        assertEquals(
            mapOf(OemSettingKey.SAMSUNG_MODE to "1"),
            OemDisplayRates.targetOverrides(120f, force = false, highest = 120f, current = emptyMap(), hints = OemDisplayHints(isSamsung = true)),
        )

        // Vivo OriginOS / FuntouchOS
        assertEquals(
            mapOf(OemSettingKey.VIVO_GLOBAL to "60"),
            OemDisplayRates.targetOverrides(60f, force = true, highest = 120f, current = emptyMap(), hints = OemDisplayHints(isVivo = true)),
        )
        assertEquals(
            mapOf(OemSettingKey.VIVO_GLOBAL to "1"),
            OemDisplayRates.targetOverrides(120f, force = false, highest = 120f, current = emptyMap(), hints = OemDisplayHints(isVivo = true)),
        )

        // Legacy OnePlus OxygenOS
        assertEquals(
            mapOf(OemSettingKey.ONEPLUS_GLOBAL to "1"),
            OemDisplayRates.targetOverrides(60f, force = false, highest = 120f, current = mapOf(OemSettingKey.ONEPLUS_GLOBAL to "2")),
        )
        assertEquals(
            mapOf(OemSettingKey.ONEPLUS_GLOBAL to "0"),
            OemDisplayRates.targetOverrides(120f, force = true, highest = 120f, current = mapOf(OemSettingKey.ONEPLUS_GLOBAL to "2")),
        )
    }

    @Test fun baselineSerializationPreservesLegacyFormatAndRestoresNullOemKeys() {
        val parseMode: (String) -> String? = { it }
        val legacy = DisplayRateController.Baseline.decode("0.0 120.0", parseMode)
        assertEquals(DisplayRateController.Baseline(DisplayRatePolicy("0.0", "120.0")), legacy)
        assertEquals("0.0 120.0", legacy?.encode())

        val legacyWithMode = DisplayRateController.Baseline.decode("0.0 120.0|1080 2400 60.0", parseMode)
        assertEquals(DisplayRateController.Baseline(DisplayRatePolicy("0.0", "120.0"), "1080 2400 60.0"), legacyWithMode)
        assertEquals("0.0 120.0|1080 2400 60.0", legacyWithMode?.encode())

        val colorOsBaseline = DisplayRateController.Baseline(
            DisplayRatePolicy("null", "null", mapOf(OemSettingKey.OPLUS_SECURE to "3", OemSettingKey.USER_SYSTEM to "null")),
            preferredMode = "null",
        )
        val encoded = colorOsBaseline.encode()
        assertEquals(colorOsBaseline, DisplayRateController.Baseline.decode(encoded, parseMode))
        // Empty OEM map in readback matches expected "null" when an OEM key was deleted on Restore.
        assertTrue(DisplayRatePolicy("null", "null").matches(DisplayRatePolicy("null", "null", mapOf(OemSettingKey.USER_SYSTEM to "null"))))
    }
}
