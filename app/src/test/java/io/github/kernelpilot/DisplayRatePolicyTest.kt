package io.github.kernelpilot

import io.github.kernelpilot.data.DisplayPanelMode
import io.github.kernelpilot.data.DisplayPanelModes
import io.github.kernelpilot.data.DisplayRateController
import io.github.kernelpilot.data.DisplayRatePolicy
import io.github.kernelpilot.data.OemDisplayHints
import io.github.kernelpilot.data.OemDisplayRates
import io.github.kernelpilot.data.OemSettingKey
import io.github.kernelpilot.data.settingsQuery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayRatePolicyTest {
    @Test fun settingsMenuReadsOnlyRequestedKeysAndDetectsFailedTables() = runTest {
        val script = settingsQuery("settings --user current", "system",
            mapOf("min_refresh_rate" to "min", "peak_refresh_rate" to "peak"))
        val shell = HostShell {
            "settings() { echo min_refresh_rate=Infinity; echo unrelated=123; echo peak_refresh_rate=120.0; }; $it"
        }
        assertEquals(listOf("min=Infinity", "peak=120.0", "__kp_ok"), shell.run(script).out)
        assertTrue(HostShell { "settings() { return 1; }; $it" }.run(script).out.isEmpty())
    }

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

    @Test fun hyperOsAndMiuiAlwaysDisableSmartFpsFirstAndTargetVersionAppropriateKeys() {
        // Fresh HyperOS install where is_smart_fps is absent (treated as 1 by Mirim/PowerKeeper).
        val hyperFresh60 = OemDisplayRates.targetOverrides(
            60f, force = false, highest = 120f,
            current = emptyMap(),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 36),
        )
        assertEquals(
            listOf(
                OemSettingKey.SMART_FPS_SYSTEM to "0",
                OemSettingKey.USER_SECURE to "60",
                OemSettingKey.MIUI_SECURE to "60",
            ),
            hyperFresh60.entries.map { it.key to it.value },
        )

        // Forced highest rate disables smart FPS; unforced highest re-enables smart FPS.
        val hyperForced120 = OemDisplayRates.targetOverrides(
            120f, force = true, highest = 120f,
            current = emptyMap(),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 36),
        )
        assertEquals("0", hyperForced120[OemSettingKey.SMART_FPS_SYSTEM])
        val hyperAdaptive120 = OemDisplayRates.targetOverrides(
            120f, force = false, highest = 120f,
            current = emptyMap(),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 36),
        )
        assertEquals("1", hyperAdaptive120[OemSettingKey.SMART_FPS_SYSTEM])

        // MIUI 14 (Android 13+) targets secure user_refresh_rate + miui_refresh_rate + is_smart_fps.
        val miui14 = OemDisplayRates.targetOverrides(
            60f, force = false, highest = 120f,
            current = emptyMap(),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = false, sdkInt = 33),
        )
        assertEquals(
            listOf(
                OemSettingKey.SMART_FPS_SYSTEM to "0",
                OemSettingKey.USER_SECURE to "60",
                OemSettingKey.MIUI_SECURE to "60",
            ),
            miui14.entries.map { it.key to it.value },
        )

        // Legacy MIUI 12/13 (Android 11-12) targets system user_refresh_rate instead of secure.
        val miui12 = OemDisplayRates.targetOverrides(
            60f, force = false, highest = 120f,
            current = emptyMap(),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = false, sdkInt = 31),
        )
        assertEquals(
            listOf(
                OemSettingKey.SMART_FPS_SYSTEM to "0",
                OemSettingKey.USER_SYSTEM to "60",
                OemSettingKey.MIUI_SECURE to "60",
            ),
            miui12.entries.map { it.key to it.value },
        )

        // Legacy MIUI with a pre-existing secure user_refresh_rate keeps both tables aligned.
        val miuiHybrid = OemDisplayRates.targetOverrides(
            60f, force = true, highest = 120f,
            current = mapOf(OemSettingKey.USER_SECURE to "120"),
            hints = OemDisplayHints(isXiaomi = true, isHyperOs = false, sdkInt = 31),
        )
        assertEquals(
            listOf(
                OemSettingKey.SMART_FPS_SYSTEM to "0",
                OemSettingKey.USER_SECURE to "60",
                OemSettingKey.USER_SYSTEM to "60",
                OemSettingKey.MIUI_SECURE to "60",
            ),
            miuiHybrid.entries.map { it.key to it.value },
        )

        // ROM property detection covers HyperOS 1-4 (OS*, V816, version code) and MIUI.
        assertEquals(
            OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 36),
            OemDisplayHints.fromProperties(mapOf("hyper" to "OS4.0", "miui" to "V816"), sdkInt = 36),
        )
        assertEquals(
            OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 35),
            OemDisplayHints.fromProperties(mapOf("miui" to "V816"), sdkInt = 35),
        )
        assertEquals(
            OemDisplayHints(isXiaomi = true, isHyperOs = false, sdkInt = 33),
            OemDisplayHints.fromProperties(mapOf("miui" to "V140", "miuicode" to "14"), sdkInt = 33),
        )
    }

    @Test fun xiaomiVendorSwitchRequiresAReadableLevelAndNonDefaultFpsSwitch() {
        val props = mapOf("hyper" to "OS2.0")
        for (flag in listOf("", "false", "0")) {
            val hints = OemDisplayHints.fromProperties(props + ("fpsswitch" to flag))
            assertEquals(120, hints.dfpsLevel("120"))
            for (missing in listOf(null, "", "0", "1", "unknown")) assertNull(hints.dfpsLevel(missing))
        }
        for (flag in listOf("true", "1")) {
            assertNull(OemDisplayHints.fromProperties(props + ("fpsswitch" to flag)).dfpsLevel("120"))
        }
        assertNull(OemDisplayHints().dfpsLevel("120"))
        assertEquals(60, OemDisplayHints.fromProperties(mapOf("miui" to "V140")).dfpsLevel("60"))
    }

    @Test fun xiaomiSettingsReadbackCannotMaskAStale120HzPanel() {
        val hints = OemDisplayHints.fromProperties(mapOf("hyper" to "OS2.0"))
        val stock = DisplayRatePolicy("0.0", "120.00001", mapOf(
            OemSettingKey.USER_SECURE to "60", OemSettingKey.SMART_FPS_SYSTEM to "0",
            OemSettingKey.MIUI_SECURE to "120",
        ), dfps = 60)
        assertEquals(60f, stock.limitAt(120f))
        assertFalse(stock.forcedAt(120f))
        val baseline = DisplayRateController.Baseline(stock, "null")
        assertEquals(baseline, DisplayRateController.Baseline.decode(baseline.encode()) { it })
        fun panel(rate: String) = DisplayPanelModes.activeRate(listOf(
            "mPhysicalDisplayId=11",
            "mActiveSfDisplayMode=DisplayMode{id=0, width=1080, height=2400, peakRefreshRate=60.0}",
            "mPhysicalDisplayId=22",
            "mActiveSfDisplayMode=DisplayMode{id=1, width=1080, height=2400, peakRefreshRate=$rate, vsyncRate=$rate}",
            "mDesiredDisplayModeSpecs={baseModeId=1 primary=physical: (0.0 Infinity) render: (0.0 60.0)}",
            "mBaseDisplayInfo=DisplayInfo{displayId 0, uniqueId \"local:22\"}",
        ))
        for (force in listOf(true, false)) {
            val target = stock.target(60.000004f, force, 120.00001f, hints)
            assertEquals(60, target.dfps)
            val stale = target.copy(dfps = 120)
            assertFalse(stale.matches(target))
            assertEquals(120f, stale.limitAt(120f))
            assertFalse(target.acceptsPanelRate(panel("120.00001")))
            assertFalse(target.acceptsPanelRate(null))
            assertTrue(target.acceptsPanelRate(panel("60.000004")))
            assertEquals(!force, target.acceptsPanelRate(panel("30.0")))
            assertEquals(120, target.target(120.00001f, force, 120.00001f, hints).dfps)
        }
    }

    @Test fun xiaomiWriteOrderDisablesSmartFpsBeforeUserRateAndCommitsMiuiRefreshRateLast() {
        val cmd = "settings --user current"
        val before = DisplayRatePolicy("null", "null", mapOf(OemSettingKey.MIUI_SECURE to "120"))
        val target = DisplayRatePolicy.forRate(
            60f, force = false,
            oem = OemDisplayRates.targetOverrides(
                60f, force = false, highest = 120f,
                current = before.oem,
                hints = OemDisplayHints(isXiaomi = true, isHyperOs = true, sdkInt = 36),
            ),
        )
        assertEquals(
            listOf(
                "$cmd put system is_smart_fps '0'",
                "(sleep 0.05 2>/dev/null || true)",
                "$cmd put secure user_refresh_rate '60'",
                "$cmd put system peak_refresh_rate '60.0'",
                "$cmd put system min_refresh_rate '0.0'",
                "$cmd put secure miui_refresh_rate '60'",
            ),
            OemDisplayRates.buildWriteCommands(cmd, before, target),
        )

        // Even if miui_refresh_rate was already 60 while is_smart_fps was unset, re-commit it last.
        val staleBefore = DisplayRatePolicy("0.0", "60.0", mapOf(OemSettingKey.USER_SECURE to "60", OemSettingKey.MIUI_SECURE to "60"))
        val staleCommands = OemDisplayRates.buildWriteCommands(cmd, staleBefore, target)
        assertEquals("$cmd put system is_smart_fps '0'", staleCommands.first())
        assertEquals("$cmd put secure miui_refresh_rate '60'", staleCommands.last())

        // Restore deletes previously absent Xiaomi keys in the same safe order.
        val restore = DisplayRatePolicy(
            "null", "null",
            mapOf(
                OemSettingKey.SMART_FPS_SYSTEM to "null",
                OemSettingKey.USER_SECURE to "null",
                OemSettingKey.MIUI_SECURE to "120",
            ),
        )
        assertEquals(
            listOf(
                "$cmd delete system is_smart_fps",
                "(sleep 0.05 2>/dev/null || true)",
                "$cmd delete secure user_refresh_rate",
                "$cmd delete system peak_refresh_rate",
                "$cmd delete system min_refresh_rate",
                "$cmd put secure miui_refresh_rate '120'",
            ),
            OemDisplayRates.buildWriteCommands(cmd, target, restore),
        )

        // Non-Xiaomi ColorOS writes remain unchanged without Xiaomi sleep/reordering.
        val colorBefore = DisplayRatePolicy("0.0", "120.0", mapOf(OemSettingKey.OPLUS_SECURE to "3"))
        val colorTarget = DisplayRatePolicy.forRate(60f, force = false, oem = mapOf(OemSettingKey.OPLUS_SECURE to "2"))
        assertEquals(
            listOf(
                "$cmd put system peak_refresh_rate '60.0'",
                "$cmd put system min_refresh_rate '0.0'",
                "$cmd put secure oplus_customize_screen_refresh_rate '2'",
            ),
            OemDisplayRates.buildWriteCommands(cmd, colorBefore, colorTarget),
        )
    }
}
