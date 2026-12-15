package io.github.kernelpilot

import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.monitor.ChargeReading
import io.github.kernelpilot.monitor.DischargeMeter
import io.github.kernelpilot.monitor.NativeBattery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import kotlin.random.Random

/** Load a host build of battery_monitor.cpp via java.library.path for JNI coverage. */
class NativeBatteryTest {
    @Before fun requireNative() {
        if (java.lang.Boolean.getBoolean("kernelpilot.test.batteryJni")) assertTrue(NativeBattery.loaded)
        else assumeTrue(NativeBattery.loaded)
    }

    private val meter = DischargeMeter()
    private var s = BatterySession()
    private fun sample(t: Long, on: Boolean, charge: Long?, level: Int = 80, plugged: Boolean = false,
        source: String = "android", full: Long? = 5_000_000L, current: Int = 0) {
        s = meter.checkpoint(s, t, t, level.toFloat(), on, plugged, !plugged,
            charge?.let { ChargeReading(it, full, source, current) })
    }

    @Test fun descriptorRereadsAndRejectsBadValues() {
        val file = Files.createTempFile("charge_counter", ".txt").toFile()
        file.writeText("4000000\n")
        val fd = NativeBattery.openNode(file.absolutePath)
        assertTrue(fd >= 0)
        try {
            assertEquals(4_000_000L, NativeBattery.readNode(fd))
            file.writeText("3998000\n")
            assertEquals(3_998_000L, NativeBattery.readNode(fd))
            for (bad in listOf("", " ", "-1", "3000foo", "3000\n4000", "999999999999999999999999")) {
                file.writeText(bad)
                assertTrue(NativeBattery.readNode(fd) < 0)
            }
        } finally {
            NativeBattery.closeNode(fd)
            file.delete()
        }
    }

    @Test fun continuousCounterTracksBothStatesBeforeAnyWholeDrop() {
        sample(1_000, false, 4_000_000, full = null)
        sample(181_000, true, 3_975_000, full = null)
        assertEquals(.5f, s.screenOffDrain, .0001f)
        sample(201_000, false, 3_955_000)
        assertEquals(.4f, s.screenOnDrain, .0001f)
        sample(241_000, true, 3_950_000, 79)
        assertEquals(.6f, s.screenOffDrain, .0001f)
        assertEquals(.4f, s.screenOnDrain, .0001f)
        assertTrue(meter.measuring)
        sample(271_000, true, 3_945_000, 79)
        assertEquals(.5f, s.screenOnDrain, .0001f)
        sample(276_000, true, 3_945_000, 79, plugged = true)
        sample(306_000, true, 3_900_000, 78, plugged = true)
        sample(366_000, false, 4_000_000, 80)
        assertEquals(.5f, s.screenOnDrain, .0001f)
        assertEquals(.6f, s.screenOffDrain, .0001f)
        assertEquals(275_000L, s.screenOnDrainMs + s.screenOffDrainMs)
        sample(426_000, false, 3_990_000, 80)
        assertEquals(.8f, s.screenOffDrain, .0001f)
    }

    @Test fun coarseCounterAndBrokenEdgesUseTheLevelEstimateWithoutDoubleCounting() {
        sample(1_000, true, 4_000_000)
        sample(301_000, false, 4_000_000)
        sample(302_000, false, 3_950_000, 79)
        assertFalse(meter.measuring)
        assertEquals(1f, s.screenOnDrain, .0001f)
        sample(901_000, true, 3_925_000, 79)
        assertEquals(.5f, s.screenOffDrain, .0001f)
        sample(906_000, false, null, 79)
        sample(1_206_000, true, 3_900_000, 78)
        assertEquals(2f, s.screenOnDrain + s.screenOffDrain, .0001f)
        sample(1_211_000, true, 900_000, 78)
        assertFalse(meter.measuring)
        assertEquals(2f, s.screenOnDrain + s.screenOffDrain, .0001f)
    }

    @Test fun sourceChangesAndRestartDoNotInventChargeLoss() {
        sample(1_000, false, 4_000_000)
        sample(61_000, false, 3_980_000)
        sample(62_000, true, 1_990_000, source = "root/BMS", full = 2_500_000)
        assertEquals(.4f, s.screenOffDrain, .0001f)
        sample(122_000, false, 1_985_000, source = "root/BMS", full = 2_500_000)
        assertEquals(.2f, s.screenOnDrain, .0001f)
        s = s.copy(lastElapsed = 0)
        sample(222_000, false, 3_900_000, 78)
        assertEquals(.6f, s.screenOnDrain + s.screenOffDrain, .0001f)
        assertEquals(121_000L, s.screenOnDrainMs + s.screenOffDrainMs)
    }

    @Test fun counterCatchingUpAfterLevelFallbackDoesNotDuplicateTheDrop() {
        sample(1_000, true, 4_000_000)
        sample(101_000, true, 4_000_000, 79)
        sample(106_000, true, 3_950_000, 79)
        sample(111_000, true, 3_945_000, 79)
        assertEquals(1.1f, s.screenOnDrain, .0001f)
    }

    @Test fun aCounterReboundDoesNotDoubleCountCharge() {
        sample(1_000, false, 4_000_000)
        sample(61_000, true, 3_975_000)
        sample(66_000, true, 4_000_000)
        assertEquals(0f, s.screenOnDrain + s.screenOffDrain, .0001f)
        sample(71_000, true, 3_975_000)
        assertEquals(.5f, s.screenOnDrain, .0001f)
        assertEquals(0f, s.screenOffDrain, .0001f)
    }

    @Test fun coarseCounterUsesOnlyShortCalibratedActiveIntervals() {
        // 1.8 A for 10 seconds consumes 5 mAh, or 0.1% of a 5 Ah pack.
        sample(1_000, false, 4_000_000)
        sample(3_601_000, true, 4_000_000, current = -1_800_000)
        sample(3_606_000, true, 4_000_000, current = -1_800_000)
        sample(3_611_000, true, 3_950_000, 79, current = -1_800_000)
        assertEquals(.1f, s.screenOnDrain, .0001f)
        assertEquals(.9f, s.screenOffDrain, .0001f)
        sample(3_616_000, true, 3_950_000, 79, current = -1_800_000)
        sample(3_621_000, false, 3_950_000, 79, current = -1_800_000)
        sample(4_621_000, false, 3_900_000, 78)
        assertEquals(.2f, s.screenOnDrain, .0001f)
        assertEquals(1.8f, s.screenOffDrain, .0001f)
        sample(4_631_000, true, 3_900_000, 78, current = -1_800_000)
        sample(4_661_000, true, 3_850_000, 77, current = -1_800_000)
        assertEquals(1.2f, s.screenOnDrain, .0001f)
    }

    @Test fun lowLevelDoesNotValidateAnUnrelatedCellOrPackCapacity() {
        for (capacity in listOf(2_500_000L, 5_000_000L)) {
            for (level in listOf(5, 6, 10, 12, 80)) {
                for (reported in listOf(capacity, 7_500_000L - capacity)) {
                    s = BatterySession()
                    val start = capacity * level / 100
                    sample(1_000, false, start, level, full = reported)
                    sample(61_000, true, start - capacity / 500, level, full = reported)
                    if (reported != capacity && level < 10) {
                        assertFalse(meter.measuring)
                        sample(301_000, true, start - capacity / 100, level - 1, full = reported)
                        assertEquals(1f, s.screenOnDrain + s.screenOffDrain, .0001f)
                    } else {
                        assertTrue(meter.measuring)
                        assertEquals(.2f, s.screenOffDrain, .0001f)
                    }
                }
            }
        }
    }

    @Test fun splitCatchUpReplacesTheProvisionalDropEvenAcrossWake() {
        for (parts in listOf(2, 4, 10)) {
            s = BatterySession()
            sample(1_000, false, 4_000_000)
            sample(301_000, true, 4_000_000, 79)
            assertEquals(1f, s.screenOffDrain, .0001f)
            for (i in 1..parts) {
                sample(301_000L + i * 5_000, true, 4_000_000L - i * 50_000L / parts, 79)
                assertEquals(1f, s.screenOnDrain + s.screenOffDrain, .0001f)
            }
            assertEquals(1f, s.screenOffDrain, .0001f)
            assertEquals(0f, s.screenOnDrain, .0001f)
            sample(501_000, true, 3_900_000, 78)
            assertEquals(1f, s.screenOnDrain, .0001f)
            assertEquals(1f, s.screenOffDrain, .0001f)
        }
    }

    @Test fun multipleStaleLevelsKeepTheOriginalBaselineUntilTheGaugeCatchesUp() {
        sample(1_000, false, 4_000_000)
        sample(121_000, true, 4_000_000, 79)
        sample(241_000, true, 4_000_000, 78)
        for (i in 1..4) {
            sample(241_000L + i * 5_000, true, 4_000_000L - i * 25_000L, 78)
            assertEquals(1f, s.screenOnDrain, .0001f)
            assertEquals(1f, s.screenOffDrain, .0001f)
        }
        sample(301_000, true, 3_895_000, 78)
        assertEquals(1.1f, s.screenOnDrain, .0001f)
        assertEquals(1f, s.screenOffDrain, .0001f)
    }

    @Test fun delayedLevelJustAfterWakeRetainsItsIdleAttributionDuringCatchUp() {
        sample(1_000, false, 4_000_000)
        sample(601_000, true, 4_000_000)
        sample(602_000, true, 4_000_000, 79)
        sample(607_000, true, 3_975_000, 79)
        sample(612_000, true, 3_945_000, 79)
        assertEquals(1f, s.screenOffDrain, .0001f)
        assertEquals(.1f, s.screenOnDrain, .0001f)
    }

    @Test fun staleLevelTransitionCannotRedefineTheStartOfDischarge() {
        sample(1_000, true, 4_000_000)
        sample(6_000, true, 3_998_500)
        sample(121_000, true, 3_998_500, 79)
        sample(126_000, true, 3_975_000, 79)
        sample(131_000, true, 3_950_000, 79)
        sample(241_000, true, null, 78)
        assertEquals(2f, s.screenOnDrain, .0001f)
    }

    @Test fun counterLeadingTheLevelDoesNotLoseTheFirstDrop() {
        sample(1_000, false, 4_000_000)
        sample(601_000, true, 3_950_000)
        sample(606_000, true, 3_950_000, 79)
        sample(611_000, true, 3_945_000, 79)
        assertEquals(1f, s.screenOffDrain, .0001f)
        assertEquals(.1f, s.screenOnDrain, .0001f)
    }

    @Test fun coarseSplitCannotRepeatADropAlreadyCoveredByAMissingSample() {
        sample(1_000, false, 4_000_000)
        sample(601_000, true, 4_000_000, current = -1_800_000)
        sample(606_000, true, 4_000_000, current = -1_800_000)
        sample(609_000, true, null, 79)
        sample(611_000, true, 3_950_000, 79, current = -1_800_000)
        assertEquals(1f, s.screenOnDrain + s.screenOffDrain, .0001f)
        assertTrue(s.discharge!!.lastOnShare.isFinite())
    }

    @Test fun firstFractionAtALevelBoundaryIsReconciledOnceResolutionIsKnown() {
        sample(1_000, false, 3_975_500)
        sample(61_000, true, 3_974_000, 79)
        sample(66_000, true, 3_972_500, 79)
        assertTrue(meter.measuring)
        assertEquals(.03f, s.screenOffDrain, .0001f)
        assertEquals(.03f, s.screenOnDrain, .0001f)
        // A later failure must not restore the already-corrected first point.
        sample(366_000, true, null, 78)
        assertEquals(1f, s.screenOnDrain, .0001f)
        assertEquals(.03f, s.screenOffDrain, .0001f)
        sample(371_000, true, 3_922_500, 78)
        assertEquals(1.03f, s.screenOnDrain, .0001f)
    }

    @Test fun fallbackOnlyDistributesTheUnmeasuredRemainder() {
        for (on in listOf(true, false)) for (switch in listOf(true, false)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000)
            sample(601_000, !on, 3_955_000)
            if (switch) sample(611_000, !on, 1_975_000, 79, source = "root/BMS", full = 2_500_000)
            else sample(611_000, !on, null, 79)
            assertEquals(if (on) .9f else .1f, s.screenOnDrain, .0001f)
            assertEquals(if (on) .1f else .9f, s.screenOffDrain, .0001f)
            if (switch) sample(616_000, !on, 1_970_000, 79, source = "root/BMS", full = 2_500_000)
            else sample(616_000, !on, 3_940_000, 79)
            assertEquals(if (on) .9f else .3f, s.screenOnDrain, .0001f)
            assertEquals(if (on) .3f else .9f, s.screenOffDrain, .0001f)
        }
    }

    @Test fun aMissedScreenEdgePreservesNetChargeAcrossMatchingReadings() {
        sample(1_000, true, 4_000_000)
        sample(61_000, true, 3_975_000)
        sample(91_000, false, null)
        sample(121_000, false, 3_965_000)
        assertEquals(.7f, s.screenOnDrain + s.screenOffDrain, .0001f)
        assertEquals(90_000L, s.screenOnDrainMs)
        assertEquals(30_000L, s.screenOffDrainMs)
    }

    @Test fun fineCounterRetainsDelayedLevelAttributionOnEitherScreenEdge() {
        for (on in listOf(false, true)) for (miss in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000)
            sample(61_000, on, 3_998_500)
            sample(3_601_000, !on, 3_998_500)
            sample(3_602_000, !on, if (miss) null else 3_998_500, 79)
            assertEquals(1f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
            sample(3_607_000, !on, 3_950_000, 79)
            sample(3_612_000, !on, 3_948_500, 79)
            assertEquals(if (on) 1f else .03f, s.screenOnDrain, .0001f)
            assertEquals(if (on) .03f else 1f, s.screenOffDrain, .0001f)
            assertEquals(3_611_000L, s.screenOnDrainMs + s.screenOffDrainMs)
        }
    }

    @Test fun lateGaugeOnlyMovesTheOutstandingPartBackAcrossAnEdge() {
        for (used in listOf(1_500L, 3_000L, 5_000L, 25_000L, 45_000L)) {
            for (missing in listOf(false, true)) {
                s = BatterySession()
                sample(1_000, false, 4_000_000)
                sample(61_000, false, 4_000_000 - used)
                sample(3_601_000, true, 4_000_000 - used)
                sample(3_602_000, true, if (missing) null else 4_000_000 - used, 79)
                sample(3_607_000, true, 3_945_000, 79)
                assertEquals(.1f, s.screenOnDrain, .0001f)
                sample(3_612_000, true, 3_943_500, 79)
                assertEquals(1f, s.screenOffDrain, .0001f)
                assertEquals(.13f, s.screenOnDrain, .0001f)
            }
        }
    }

    @Test fun partialFirstPointIsExcludedFromLaterPendingCharge() {
        sample(1_000, false, 3_975_500)
        sample(61_000, true, 3_974_000, 79)
        sample(66_000, true, 3_972_500, 79)
        sample(366_000, true, 3_972_500, 78)
        sample(371_000, true, 3_922_500, 78)
        sample(376_000, true, 3_921_000, 78)
        assertTrue(meter.measuring)
        assertEquals(.03f, s.screenOffDrain, .0001f)
        assertEquals(1.06f, s.screenOnDrain, .0001f)
    }

    @Test fun initialMissAndLaterMissCannotReinstateTheFirstWholePoint() {
        sample(1_000, false, 3_975_500)
        sample(61_000, true, null, 79)
        sample(66_000, true, 3_974_000, 79)
        sample(71_000, true, 3_972_500, 79)
        assertEquals(.06f, s.screenOnDrain + s.screenOffDrain, .0001f)
        assertEquals(80f, s.discharge!!.startLevel, 0f)
        sample(371_000, true, null, 78)
        assertEquals(1.03f, s.screenOnDrain + s.screenOffDrain, .0001f)
    }

    @Test fun missingIdleTimerDoesNotInvalidateLaterCalibratedActiveReadings() {
        sample(1_000, false, 4_000_000)
        sample(61_000, false, null)
        sample(3_601_000, true, 4_000_000, current = -1_800_000)
        sample(3_606_000, true, 4_000_000, current = -1_800_000)
        sample(3_611_000, true, 3_950_000, 79, current = -1_800_000)
        assertEquals(.9f, s.screenOffDrain, .0001f)
        assertEquals(.1f, s.screenOnDrain, .0001f)
    }

    @Test fun firstLevelAfterFineReadingsCannotChangeTheUnplugBaseline() {
        for (charge in listOf(3_974_500L, 3_950_000L, 3_926_000L)) {
            s = BatterySession()
            sample(1_000, false, 4_000_000, source = "app/BATTERY")
            sample(61_000, false, 3_998_500, source = "app/BATTERY")
            sample(3_601_000, true, charge, 79, source = "app/BATTERY")
            val idle = (4_000_000 - charge) / 50_000f
            assertEquals(idle, s.screenOffDrain, .0001f)
            assertEquals(80f, s.discharge!!.startLevel, 0f)
            sample(3_901_000, true, 3_900_000, 78, full = null)
            assertEquals(idle, s.screenOffDrain, .0001f)
            assertEquals(2f - idle, s.screenOnDrain, .0001f)
            sample(3_906_000, true, 3_895_000, 78, full = null)
            assertEquals(2.1f, s.screenOnDrain + s.screenOffDrain, .0001f)
        }
    }

    @Test fun temporaryAndroidFallbackCannotRepeatPendingKernelLoss() {
        for (scale in listOf(1, 2)) {
            s = BatterySession()
            sample(1_000, false, 4_000_000, source = "app/BATTERY")
            sample(3_601_000, true, 4_000_000, 79, source = "app/BATTERY")
            sample(3_606_000, true, 3_975_000L / scale, 79, full = null)
            sample(3_611_000, true, 3_975_000, 79, source = "app/BATTERY")
            sample(3_616_000, true, 3_950_000, 79, source = "app/BATTERY")
            assertEquals(1f, s.screenOffDrain, .0001f)
            assertEquals(0f, s.screenOnDrain, .0001f)
            sample(3_621_000, true, 3_945_000, 79, source = "app/BATTERY")
            assertEquals(.1f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun pendingLossExpiresAtTheNextLevelOrEndOfDischarge() {
        for (plug in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, false, 4_000_000, source = "app/BATTERY")
            sample(3_601_000, true, 4_000_000, 79, source = "app/BATTERY")
            sample(3_606_000, true, 1_987_500, 79, full = null)
            sample(3_611_000, true, 1_975_000, 79, full = null)
            assertEquals(1f, s.screenOffDrain, .0001f)
            assertEquals(0f, s.screenOnDrain, .0001f)
            if (plug) sample(3_616_000, true, 1_975_000, 79, plugged = true, full = null)
            sample(3_901_000, true, 1_950_000, 78, full = null)
            sample(3_906_000, true, 1_947_500, 78, full = null)
            assertEquals(1f, s.screenOffDrain, .0001f)
            assertEquals(if (plug) .1f else 1.1f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun calibratedSplitCannotDiscardTheFirstFractionAfterSleep() {
        sample(1_000, false, 4_000_000)
        sample(3_601_000, true, 4_000_000, current = -1_800_000)
        sample(3_606_000, true, 4_000_000, current = -1_800_000)
        sample(3_611_000, true, 3_940_000, 79, current = -1_800_000)
        assertEquals(.1f, s.screenOnDrain, .0001f)
        assertEquals(.9f, s.screenOffDrain, .0001f)
        sample(3_616_000, true, 3_938_500, 79, current = -1_800_000)
        assertEquals(.13f, s.screenOnDrain, .0001f)
        assertEquals(1.1f, s.screenOffDrain, .0001f)
    }

    @Test fun longFirstIntervalSurvivesUntilCounterResolutionIsKnown() {
        for (capacity in listOf(2_500_000L, 5_000_000L)) for (loss in listOf(120, 148, 180, 220)) {
            s = BatterySession()
            val start = capacity * 80 / 100
            val end = start - capacity * loss / 10_000
            val level = 80 - (loss + 50) / 100
            sample(1_000, false, start, full = capacity)
            sample(3_601_000, true, end, level, full = capacity)
            sample(3_606_000, true, end - capacity * 3 / 10_000, level, full = capacity)
            assertTrue(meter.measuring)
            assertEquals(loss / 100f, s.screenOffDrain, .0001f)
            assertEquals(.03f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun delayedRoundedLevelCannotClaimSubsequentFineDrainAcrossEitherScreenEdge() {
        for (scale in listOf(1, 2)) for (on in listOf(false, true)) {
            for (lag in listOf(1L, 1_000L, 4_999L, 5_000L, 5_001L)) {
                s = BatterySession()
                fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                    sample(t, screen, q / scale, level, full = 5_000_000L / scale)
                read(1_000, on, 4_000_000)
                read(61_000, on, 3_998_500)
                read(3_601_000, !on, 3_974_000)
                val late = 3_601_000 + lag
                read(late, !on, 3_974_000, 79)
                assertEquals(.52f, s.screenOnDrain + s.screenOffDrain, .0001f)
                for (i in 1..60) read(late + 5_000 * i, !on, 3_974_000 - 400L * i, 79)
                assertEquals(if (on) .52f else .48f, s.screenOnDrain, .0001f)
                assertEquals(if (on) .48f else .52f, s.screenOffDrain, .0001f)
                read(late + 900_000, !on, 3_900_000, 78)
                assertEquals(.52f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
                assertEquals(2f, s.screenOnDrain + s.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun roundedLossSurvivesAChangeBeforeTheScreenEdgeRegardlessOfAge() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) for (known in listOf(false, true)) {
            for (age in listOf(0L, 3_999L, 4_000L, 4_001L, 5_000L, 60_000L, 3_540_000L)) {
                s = BatterySession()
                fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                    sample(t, screen, q / scale, level, full = if (known) 5_000_000L / scale else null)
                read(1_000, on, 4_000_000)
                val edge = 3_601_000L
                if (age > 0) read(edge - age, on, 3_974_000)
                read(edge, !on, 3_974_000)
                read(edge + 1_000, !on, 3_974_000, 79)
                assertTrue(meter.measuring)
                assertEquals(.52f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
                assertEquals(0f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
                repeat(60) { i ->
                    read(edge + 1_000 + (i + 1) * 5_000, !on, 3_974_000 - (i + 1) * 400L, 79)
                    assertEquals(.52f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
                    assertEquals(.008f * (i + 1), if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
                }
                assertEquals(3_600_000L, if (on) s.screenOnDrainMs else s.screenOffDrainMs)
                assertEquals(301_000L, if (on) s.screenOffDrainMs else s.screenOnDrainMs)
            }
        }
    }

    @Test fun delayedFirstFractionDoesNotTurnIntoAWholePoint() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) {
            s = BatterySession()
            fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                sample(t, screen, q / scale, level, full = 5_000_000L / scale)
            read(1_000, on, 3_975_500)
            read(91_000, on, 3_974_000)
            read(96_000, !on, 3_974_000)
            read(97_000, !on, 3_974_000, 79)
            read(102_000, !on, 3_972_500, 79)
            assertEquals(.03f, s.screenOnDrain, .0001f)
            assertEquals(.03f, s.screenOffDrain, .0001f)
            sample(402_000, !on, null, 78)
            assertEquals(1.03f, s.screenOnDrain + s.screenOffDrain, .0001f)
        }
    }

    @Test fun aMissOrTemporarySwitchOnTheRoundedLevelPreservesTheLastMeasuredSplit() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) for (switch in listOf(false, true)) {
            for (start in listOf(4_000_000L, 3_975_500L)) {
                s = BatterySession()
                fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                    sample(t, screen, q / scale, level, source = "app/BATTERY", full = 5_000_000L / scale)
                read(1_000, on, start)
                read(61_000, on, 3_974_000)
                read(66_000, !on, 3_974_000)
                sample(67_000, !on, if (switch) 3_974_000L / (3 - scale) else null, 79, full = null)
                val before = (start - 3_974_000) / 50_000f
                assertEquals(before, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
                assertEquals(0f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
                read(72_000, !on, 3_973_200, 79)
                read(77_000, !on, 3_972_800, 79)
                assertTrue(meter.measuring)
                assertEquals(before, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
                assertEquals(.024f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
            }
        }
    }

    @Test fun offsetBetweenChargeAndReportedLevelCannotProveAPartialFirstPoint() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) {
            s = BatterySession()
            // The gauge already reads below 80.5% when the display says 81%.
            val full = 4_003_000L / scale
            val start = 3_194_794L / scale
            fun read(t: Long, screen: Boolean, used: Int, level: Int = 81) =
                sample(t, screen, start - full * used / 10_000, level, full = full)
            read(1_000, on, 0)
            read(61_000, on, 3)
            read(3_601_000, !on, 3)
            read(3_602_000, !on, 3, 80)
            read(3_607_000, !on, 100, 80)
            read(3_612_000, !on, 103, 80)
            assertEquals(1f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
            assertEquals(.03f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
        }
    }

    @Test fun longPlateauFollowedByASingleCatchUpKeepsOnlyTheOutstandingPart() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) for (miss in listOf(false, true)) {
            s = BatterySession()
            fun read(t: Long, screen: Boolean, q: Long?, level: Int = 80) =
                sample(t, screen, q?.div(scale), level, full = 5_000_000L / scale)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_974_000)
            read(3_601_000, !on, 3_974_000)
            read(3_602_000, !on, if (miss) null else 3_974_000, 79)
            read(3_607_000, !on, 3_945_000, 79)
            assertEquals(1f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
            assertEquals(.1f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
        }
    }

    @Test fun anOverduePollCannotFlipTheWholeSplitOrClaimALaterDischarge() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) {
            for (lag in listOf(4_999L, 5_000L, 5_001L, 60_000L)) {
                s = BatterySession()
                fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                    sample(t, screen, q / scale, level, full = 5_000_000L / scale)
                read(1_000, on, 4_000_000)
                read(61_000, on, 3_974_000)
                read(3_601_000, !on, 3_974_000)
                read(3_602_000, !on, 3_974_000, 79)
                read(3_602_000 + lag, !on, 3_945_000, 79)
                assertEquals(if (lag == 60_000L) .52f else 1f,
                    if (on) s.screenOnDrain else s.screenOffDrain, .001f)
                assertEquals(1.1f, s.screenOnDrain + s.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun batchedGaugeRefreshJustAfterWakeDoesNotBecomeInstantaneousActiveDrain() {
        for ((dt, used) in listOf(57L to 7_000L, 63L to 9_000L)) for (scale in listOf(1, 2)) {
            s = BatterySession()
            fun read(t: Long, on: Boolean, q: Long) =
                sample(t, on, q / scale, 81, full = 4_003_000L / scale)
            read(1_000, false, 3_203_000)
            read(601_000, true, 3_203_000)
            read(601_000 + dt, true, 3_203_000 - used)
            read(606_000 + dt, true, 3_202_000 - used)
            assertEquals(used / 40_030f, s.screenOffDrain, .0001f)
            assertEquals(1_000 / 40_030f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun roundingAtTheFirstScreenEdgeNeedsEvidenceOfTheFraction() {
        // The same 0.03% movement can cross a real rounding threshold,
        // or it can leave almost an entire stale point outstanding.
        for (start in listOf(3_975_500L, 4_000_000L)) {
            s = BatterySession()
            sample(1_000, false, start)
            sample(61_000, false, start - 500)
            sample(3_601_000, true, start - 1_500)
            sample(3_602_000, true, start - 1_500, 79)
            if (start == 3_975_500L) {
                sample(3_607_000, true, 3_972_500, 79)
                assertEquals(.03f, s.screenOnDrain, .0001f)
                assertEquals(.03f, s.screenOffDrain, .0001f)
            } else {
                sample(3_607_000, true, 3_950_000, 79)
                assertEquals(0f, s.screenOnDrain, .0001f)
                assertEquals(1f, s.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun aPartialFirstPointIsStillFractionalWhenStartingNearTheMiddleOfALevel() {
        sample(1_000, false, 3_995_000)
        sample(61_000, false, 3_990_000)
        sample(601_000, true, 3_974_000, 79)
        sample(901_000, true, null, 78)
        assertEquals(.42f, s.screenOffDrain, .0001f)
        assertEquals(1f, s.screenOnDrain, .0001f)
    }

    @Test fun simultaneousHandoffOutsideTheEdgeWindowKeepsTheComparableGauge() {
        sample(1_000, false, 4_000_000, source = "app/BATTERY")
        sample(61_000, false, 3_999_500, source = "app/BATTERY")
        sample(3_601_000, true, 3_999_500, source = "app/BATTERY")
        sample(3_611_000, true, 1_999_750, 79, full = null)
        sample(3_616_000, true, 3_975_000, 79, source = "app/BATTERY")
        sample(3_621_000, true, 3_950_000, 79, source = "app/BATTERY")
        assertEquals(1f, s.screenOnDrain + s.screenOffDrain, .0001f)
        assertEquals(.01f, s.screenOffDrain, .0001f)
    }

    @Test fun firstFractionSurvivesEarlierFineMovementMissingCapacityAndGaugeHandoffs() {
        for (scale in listOf(1, 2)) for (known in listOf(false, true)) for (fine in listOf(false, true)) {
            for (switched in listOf(false, true)) {
                s = BatterySession()
                val full = if (known) 5_000_000L / scale else null
                fun read(t: Long, screen: Boolean, q: Long, level: Int) =
                    sample(t, screen, q / scale, level, full = full)
                read(1_000, false, 3_975_500, 80)
                if (fine) read(31_000, false, 3_975_100, 80)
                read(61_000, true, 3_974_000, 79)
                read(66_000, true, 3_972_500, 79)
                if (!known && fine) {
                    // Without charge_full this simultaneous wake and drop
                    // reserved the outstanding idle loss. The small update
                    // may be only the first piece of the pending charge.
                    assertFalse(meter.measuring)
                    split(false, 1f, 0f)
                    if (switched) sample(366_000, true, 3_924_500, 78, source = "app/BATTERY")
                    else sample(366_000, true, null, 78, plugged = true)
                    split(false, 1f, 1f)
                    continue
                }
                assertTrue(meter.measuring)
                if (switched) {
                    sample(366_000, true, 3_924_500, 78, source = "app/BATTERY")
                    sample(371_000, true, 3_923_000, 78, source = "app/BATTERY")
                    assertEquals(1.05f, s.screenOnDrain + s.screenOffDrain, .02f)
                } else {
                    sample(366_000, true, null, 78, plugged = true)
                    assertEquals(1.03f, s.screenOnDrain + s.screenOffDrain, .001f)
                }
                assertEquals(.03f, s.screenOffDrain, .001f)
            }
        }
    }

    @Test fun sourceChangeOnTheLevelDropCannotRepeatTheOriginalGaugesCatchUp() {
        for (scale in listOf(1, 2)) for (on in listOf(false, true)) for (atEdge in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000, source = "app/BATTERY")
            if (!atEdge) sample(3_601_000, !on, 4_000_000, source = "app/BATTERY")
            sample(3_602_000, !on, 4_000_000L / scale, 79, full = null)
            sample(3_607_000, !on, 3_975_000, 79, source = "app/BATTERY")
            sample(3_612_000, !on, 3_950_000, 79, source = "app/BATTERY")
            assertEquals(1f, if (on) s.screenOnDrain else s.screenOffDrain, .0001f)
            assertEquals(0f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
            sample(3_617_000, !on, 3_948_500, 79, source = "app/BATTERY")
            assertEquals(.03f, if (on) s.screenOffDrain else s.screenOnDrain, .0001f)
            sample(4_112_000, !on, 3_900_000, 78, source = "app/BATTERY")
            assertEquals(2f, s.screenOnDrain + s.screenOffDrain, .0001f)
        }
    }

    // Exercise both owners at each edge, including a gauge reporting
    // charge and full capacity per cell and an Android-only estimate.
    private inline fun transitions(run: (Boolean, Long, Long?) -> Unit) {
        for (on in listOf(false, true)) for (scale in listOf(1L, 2L)) for (known in listOf(false, true)) {
            s = BatterySession()
            run(on, scale, if (known) 5_000_000L / scale else null)
        }
    }

    private fun split(before: Boolean, prior: Float, after: Float) {
        assertEquals(prior, if (before) s.screenOnDrain else s.screenOffDrain, .0001f)
        assertEquals(after, if (before) s.screenOffDrain else s.screenOnDrain, .0001f)
    }

    @Test fun delayedBatchSurvivesExtraObservationsAndSplitUpdates() {
        for (extra in listOf(null, 0L, 1L, 12_000L, 23_999L, 24_000L)) transitions { on, scale, full ->
            fun read(t: Long, screen: Boolean, q: Long?, level: Int = 80) =
                sample(t, screen, q?.div(scale), level, full = full)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_974_000)
            read(3_601_000, !on, 3_974_000)
            read(3_602_000, !on, 3_974_000, 79)
            read(3_602_250, !on, extra?.let { 3_974_000 - it }, 79)
            read(3_607_000, !on, 3_945_000, 79)
            split(on, 1f, .1f)
            read(3_612_000, !on, 3_943_500, 79)
            split(on, 1f, .13f)
        }
    }

    @Test fun severalPiecesCanConfirmABurstWithoutBorrowingOrdinaryConsumption() {
        for (pieces in listOf(2, 4, 10)) for (burst in listOf(false, true)) transitions { on, scale, full ->
            fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                sample(t, screen, q / scale, level, full = full)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_974_000)
            read(3_601_000, !on, 3_974_000)
            read(3_602_000, !on, 3_974_000, 79)
            for (i in 1..pieces) {
                val used = (if (burst) 24_000L else 2_000L) * i / pieces
                read(3_602_000 + i * 5_000L / pieces, !on, 3_974_000 - used, 79)
                if (!burst) split(on, .52f, used / 50_000f)
            }
            if (burst) split(on, 1f, 0f)
        }
    }

    @Test fun aRoundedDropCanCoincideWithTheScreenChangeOrPrecedeAFallback() {
        for (together in listOf(false, true)) for (fallback in listOf(false, true)) transitions { on, scale, full ->
            fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                sample(t, screen, q / scale, level, full = full)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_956_000)
            if (!together) read(3_600_000, !on, 3_956_000)
            read(3_601_000, !on, 3_956_000, 79)
            if (fallback) sample(3_601_250, !on, 3_956_000 / (3 - scale), 79, source = "app/BATTERY")
            repeat(10) { i -> read(3_601_500 + i * 500L, !on, 3_956_000 - (i + 1) * 750L, 79) }
            split(on, 1f, .03f)
        }
    }

    @Test fun aReboundOrAnotherDischargeCannotInheritAnUncertainBatch() {
        for (plug in listOf(false, true)) transitions { on, scale, full ->
            sample(1_000, on, 4_000_000 / scale, full = full)
            sample(61_000, on, 3_974_000 / scale, full = full)
            sample(3_601_000, !on, 3_974_000 / scale, full = full)
            sample(3_602_000, !on, 3_974_000 / scale, 79, full = full)
            if (plug) {
                sample(3_603_000, !on, 3_974_000 / scale, 79, plugged = true, full = full)
                // Align the fresh 79% baseline for both estimated and known capacity.
                sample(3_603_500, !on, 3_950_000 / scale, 79, full = full)
                sample(3_607_000, !on, 3_925_000 / scale, 79, full = full)
                split(on, .52f, .5f)
            } else {
                sample(3_603_000, !on, 3_975_000 / scale, 79, full = full)
                sample(3_607_000, !on, 3_950_000 / scale, 79, full = full)
                split(on, .5f, .5f)
            }
        }
    }

    @Test fun oneCounterUnitCannotFlipTheRoundedSplit() {
        for (error in -1L..1L) transitions { on, scale, full ->
            sample(1_000, on, 4_000_000 / scale, full = full)
            sample(61_000, on, 3_956_000 / scale, full = full)
            sample(3_601_000, !on, 3_956_000 / scale, full = full)
            sample(3_602_000, !on, 3_956_000 / scale, 79, full = full)
            sample(3_607_000, !on, 3_950_000 / scale + error, 79, full = full)
            assertEquals(1f, if (on) s.screenOnDrain else s.screenOffDrain, .0002f)
            assertEquals(1f - error * scale / 50_000f, s.screenOnDrain + s.screenOffDrain, .00001f)
        }
    }

    @Test fun expiredCorrectionUsesObservedScreenAndSuspendTime() {
        transitions { on, scale, full ->
            sample(1_000, on, 4_000_000 / scale, full = full)
            sample(61_000, on, 3_974_000 / scale, full = full)
            sample(3_601_000, !on, 3_974_000 / scale, full = full)
            sample(3_602_000, !on, 3_974_000 / scale, 79, full = full)
            s = meter.checkpoint(s, 7_202_000, 3_612_000, 79f, on, false, true,
                ChargeReading(3_945_000 / scale, full, "android"))
            val active = if (on) 0f else .58f / 360
            split(on, .52f + if (on) 0f else .58f - active, if (on) .58f else active)
            assertEquals(3_590_000L, s.dischargeDeepSleepMs)
            assertEquals(7_201_000L, s.screenOnDrainMs + s.screenOffDrainMs)
        }
    }

    @Test fun aRoundedLevelHandoffReconcilesOnlyTheOutstandingLoss() {
        for (temporary in listOf(false, true)) for (stale in listOf(false, true)) transitions { on, scale, full ->
            fun kernel(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                sample(t, screen, q / scale, level, source = "app/BATTERY", full = full)
            fun fallback(t: Long, q: Long, level: Int) =
                sample(t, !on, q / (3 - scale), level, full = null)
            kernel(1_000, on, 4_000_000)
            kernel(61_000, on, 3_974_000)
            kernel(3_601_000, !on, 3_974_000)
            fallback(3_602_000, if (stale) 3_974_000 else 3_950_000, 79)
            split(on, .52f, 0f)
            if (temporary) {
                kernel(3_607_000, !on, 3_945_000, 79)
                split(on, 1f, .1f)
            } else {
                fallback(3_607_000, 3_948_500, 79)
                fallback(4_102_000, 3_900_000, 78)
                fallback(4_107_000, 3_898_500, 78)
                split(on, 1f, 1.03f)
            }
        }
    }

    @Test fun simultaneousLevelAndBatchedCounterHaveTheSameOwnerInEitherOrder() {
        for (order in 0..2) transitions { on, scale, full ->
            fun read(t: Long, screen: Boolean, q: Long, level: Int = 80) =
                sample(t, screen, q / scale, level, full = full)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_998_500)
            read(3_601_000, !on, 3_998_500)
            if (order == 1) read(3_601_062, !on, 3_950_000)
            if (order == 2) read(3_601_062, !on, 3_998_500, 79)
            read(3_601_063, !on, 3_950_000, 79)
            read(3_606_063, !on, 3_948_500, 79)
            split(on, 1f, .03f)
        }
    }

    @Test fun stablePeriodAfterRapidTogglesQualifiesForBatchDetectionAgain() {
        for (stable in listOf(1_000L, 3_479_000L)) transitions { on, scale, full ->
            fun read(t: Long, screen: Boolean, q: Long) =
                sample(t, screen, q / scale, full = full)
            read(1_000, on, 4_000_000)
            read(61_000, on, 3_998_500)
            read(121_000, !on, 3_998_500)
            read(122_000, on, 3_998_500)
            read(122_000 + stable, !on, 3_998_500)
            read(122_063 + stable, !on, 3_990_000)
            read(127_063 + stable, !on, 3_988_500)
            if (stable == 1_000L) split(on, .03f, .20f) else split(on, .20f, .03f)
        }
    }

    @Test fun aMovingOffsetGaugeCannotCreateAFalseFirstFraction() {
        for (on in listOf(false, true)) for (scale in listOf(1L, 2L)) for (move in listOf(1L, 600L)) {
            s = BatterySession()
            val full = 4_003_000L / scale
            fun read(t: Long, screen: Boolean, used: Long, level: Int = 81) =
                sample(t, screen, 3_194_794L / scale - used, level, full = full)
            read(1_000, on, 0)
            read(61_000, on, 1_200 / scale)
            read(3_601_000, !on, 1_200 / scale)
            read(3_602_000, !on, 1_200 / scale + move, 80)
            read(3_607_000, !on, 40_030 / scale, 80)
            read(3_612_000, !on, 41_230 / scale, 80)
            split(on, 1f, .03f)
            sample(3_912_000, !on, null, 79)
            split(on, 1f, 1f)
        }
    }

    @Test fun arbitraryDisplayTransitionsMatchCumulativeGaugeLoss() {
        val random = Random(749)
        repeat(1_000) {
            s = BatterySession()
            var on = random.nextBoolean()
            var charge = 4_000_000L
            var active = 0L
            var idle = 0L
            sample(1_000, on, charge)
            repeat(80) { n ->
                val delta = random.nextLong(100, 4_000)
                if (on) active += delta else idle += delta
                charge -= delta
                on = random.nextBoolean()
                sample(1_000L + (n + 1) * 30_000L, on, charge, 80 - ((active + idle) / 50_000).toInt())
                assertEquals(active / 50_000f, s.screenOnDrain, .0001f)
                assertEquals(idle / 50_000f, s.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun smallCapacityErrorsDoNotRebaseOrDisableALongDischarge() {
        for ((full, used) in listOf(5_000_000L to 48_000L, 4_800_000L to 50_000L)) {
            s = BatterySession()
            sample(1_000, true, 5_000_000, 100, full = full)
            for (i in 1..90) {
                val at = i * 120_000L
                val q = 5_000_000L - i * used
                sample(at, true, q + used / 2, 101 - i, full = full)
                sample(at + 60_000, true, q, 100 - i, full = full)
                assertTrue("capacity=$full point=$i", meter.measuring)
                assertEquals(i * used * 100f / full, s.screenOnDrain, .0001f)
                assertEquals(0f, s.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun reboundAcrossARebasedSourceCancelsItsOldDrain() {
        for (miss in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, true, 4_000_000)
            sample(121_000, true, 3_950_000, 79)
            sample(126_000, false, 1_975_000, 79, source = "root/BMS", full = 2_500_000)
            sample(186_000, false, if (miss) null else 2_000_000, source = "root/BMS", full = 2_500_000)
            sample(191_000, false, 1_999_500, source = "root/BMS", full = 2_500_000)
            assertEquals(0f, s.screenOnDrain, .0001f)
            assertTrue(s.screenOffDrain <= .021f)
            sample(311_000, false, 1_975_000, 79, source = "root/BMS", full = 2_500_000)
            assertEquals(0f, s.screenOnDrain, .0001f)
            assertEquals(1f, s.screenOffDrain, .0001f)
        }
    }

    @Test fun aCatchUpOrReboundInvalidatesAnUnconfirmedFirstFraction() {
        for (rebound in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, true, 4_000_000, full = null)
            sample(61_000, true, 3_998_500, 79, full = null)
            if (rebound) sample(66_000, true, 4_000_000, full = null)
            sample(71_000, true, 3_950_000, 79, full = null)
            sample(76_000, true, 3_948_500, 79, full = null)
            sample(196_000, true, null, 78)
            assertEquals(2f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun firstFractionSurvivesAMissingBoundaryEvenAtImmediatePlugIn() {
        for (start in listOf(3_975_500L, 4_000_500L, 3_950_500L)) {
            s = BatterySession()
            sample(1_000, true, start)
            sample(61_000, true, start - 1_500)
            sample(62_000, true, null, 79)
            assertEquals(.03f, s.screenOnDrain, .0001f)
            sample(63_000, true, null, 79, plugged = true)
            assertEquals(.03f, s.screenOnDrain, .0001f)
        }
    }

    @Test fun aContinuouslyMovingOffsetGaugeCanConfirmAPartialFirstPoint() {
        sample(1_000, false, 3_910_000)
        sample(61_000, false, 3_908_500, 79)
        sample(66_000, false, 3_907_000, 79)
        sample(186_000, false, null, 78)
        assertEquals(1.03f, s.screenOffDrain, .0001f)
    }

    @Test fun simultaneousLevelAndScreenChangesRetainTheOutstandingOwner() {
        for (on in listOf(true, false)) for (step in listOf(0L, 1_000L)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000)
            sample(61_000, on, 3_985_000)
            sample(3_601_000, !on, 3_985_000 - step, 79)
            sample(3_606_000, !on, 3_950_000, 79)
            split(on, 1f, 0f)
            sample(3_611_000, !on, 3_948_500, 79)
            split(on, 1f, .03f)
        }
    }

    @Test fun fallbackUsesOnlyTheRemainingDrainInEitherDirection() {
        for (on in listOf(true, false)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000)
            sample(601_000, !on, 3_974_000)
            sample(602_000, !on, null, 79)
            split(on, .52f, 0f)
            sample(902_000, !on, null, 78)
            split(on, .52f, 1.48f)
        }
    }

    @Test fun consecutiveMissesKeepBothOwnersUntilTheChargeCatchesUp() {
        for (on in listOf(true, false)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000)
            sample(61_000, on, 3_985_000)
            sample(3_601_000, !on, 3_985_000)
            sample(3_602_000, !on, null, 79)
            sample(3_902_000, !on, null, 78)
            sample(3_907_000, !on, 3_900_000, 78)
            split(on, 1f, 1f)
        }
    }

    @Test fun aSuspendedBurstPieceCannotTransferUnrelatedEarlierCharge() {
        sample(1_000, true, 4_000_000)
        sample(61_000, true, 3_975_000)
        sample(121_000, false, 3_950_000, 79)
        sample(181_000, false, 3_924_000, 79)
        sample(3_601_000, true, 3_924_000, 79)
        sample(3_602_000, true, 3_924_000, 78)
        s = meter.checkpoint(s, 3_604_000, 3_602_000, 78f, true, false, true,
            ChargeReading(3_922_000, 5_000_000, "android"))
        s = meter.checkpoint(s, 3_607_000, 3_605_000, 78f, true, false, true,
            ChargeReading(3_900_000, 5_000_000, "android"))
        split(true, 1f, 1f)
    }

    @Test fun aRisePastUnplugDoesNotCreateAnotherDischargeBaseline() {
        sample(1_000, false, 4_000_000)
        sample(61_000, false, 4_050_000, 81)
        sample(121_000, false, 4_030_000, 81)
        sample(181_000, true, 4_000_000)
        assertEquals(0f, s.screenOffDrain, .0001f)
        sample(241_000, true, 3_975_000)
        sample(301_000, true, 3_950_000, 79)
        split(true, 1f, 0f)
    }

    @Test fun aPlugInRiseCannotRemoveMeasuredChargeAtAnUnchangedLevel() {
        sample(1_000, true, 4_000_000)
        sample(61_000, true, 3_990_000)
        sample(121_000, true, 3_950_000, 79)
        sample(122_000, true, 3_960_000, 79, plugged = true)
        split(true, 1f, 0f)
    }

    @Test fun aSmallStepCanConfirmAnOffsetFractionOnlyWithoutPendingCharge() {
        for (capacity in listOf(null, 5_000_000L)) for (used in listOf(1_500L, 4_000L)) {
            s = BatterySession()
            sample(1_000, true, 3_910_000, full = capacity)
            sample(61_000, true, 3_910_000 - used, full = capacity)
            sample(62_000, true, 3_910_000 - used, 79, full = capacity)
            sample(66_000, true, 3_908_500 - used, 79, full = capacity)
            val pending = used == 1_500L
            assertEquals(!pending, meter.measuring)
            sample(186_000, true, null, 78, full = capacity)
            val perPoint = capacity?.div(100f) ?: (3_910_000f / 80)
            assertEquals(if (pending) 2f else 1 + used / perPoint, s.screenOnDrain, .0001f)
        }
    }

    @Test fun movingAndroidCounterAtASimultaneousEdgeKeepsTheOriginalOwner() {
        sample(1_000, false, 4_000_000, full = null)
        sample(60_000, false, 3_985_000, full = null)
        sample(61_000, true, 3_984_000, 79, full = null)
        sample(66_000, true, 3_950_000, 79, full = null)
        split(false, 1f, 0f)
    }

    @Test fun anEdgeLateInDischargeDoesNotReserveAccumulatedCapacityDrift() {
        for (lag in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, false, 5_000_000, 100)
            for (i in 1..50) {
                val at = i * 120_000L
                val q = 5_000_000L - i * 48_000L
                sample(at, false, q + 24_000, 101 - i)
                sample(at + 60_000, false, q, 100 - i)
            }
            sample(6_120_000, false, 2_595_000, 50)
            sample(6_300_000, true, if (lag) 2_595_000 else 2_552_000, 49)
            sample(6_305_000, true, 2_550_000, 49)
            assertTrue(meter.measuring)
            split(false, 48.96f, .04f)
        }
    }

    @Test fun crossingAnIntegerCannotClaimADelayedFirstLevel() {
        for (on in listOf(false, true)) for (start in listOf(4_000_001L, 4_001_000L, 3_950_500L)) {
            s = BatterySession()
            val fine = start - 2_000
            sample(1_000, on, start)
            sample(61_000, on, fine)
            sample(3_601_000, !on, fine)
            sample(3_602_000, !on, fine, 79)
            sample(3_607_000, !on, start - 50_000, 79)
            split(on, 1f, 0f)
            sample(3_907_000, !on, null, 78)
            split(on, 1f, 1f)
        }
    }

    @Test fun aPartialCatchUpCannotCancelAnOutstandingFirstLevel() {
        for (wake in listOf(false, true)) for (full in listOf(null, 5_000_000L)) {
            s = BatterySession()
            val route = if (full == null) "android" else "app/BATTERY"
            fun read(time: Long, on: Boolean, q: Long?, level: Int = 80) =
                sample(time, on, q, level, source = route, full = full)
            read(1_000, !wake, 4_000_000)
            read(61_000, !wake, 3_998_500)
            read(661_000, !wake, 3_998_500, 79)
            if (wake) read(662_000, true, 3_998_500, 79)
            for (part in 1..4) {
                read(662_000L + 1_000L * part, true, 3_998_500 - 12_125L * part, 79)
                split(!wake, 1f, 0f)
            }
            assertTrue(meter.measuring)
            read(966_000, true, null, 78)
            assertEquals(2f, s.screenOnDrain + s.screenOffDrain, .0001f)
        }
    }

    @Test fun chargeArrivingAfterEachLevelStillTeachesTheSettledCapacity() {
        for (perPoint in listOf(48_000L, 52_000L)) {
            s = BatterySession()
            var q = 5_000_000L
            sample(1_000, false, q, 100)
            sample(6_000, false, q - 1_000, 100)
            q -= 1_000
            for (i in 1..40) {
                val at = i * 120_000L
                sample(at, false, q, 100 - i)
                q = 5_000_000L - i * perPoint
                sample(at + 5_000, false, q, 100 - i)
            }
            sample(5_001_000, true, q, 60)
            sample(5_002_000, true, q, 59)
            sample(5_007_000, true, q - perPoint - 2_000, 59)
            assertTrue("perPoint=$perPoint", meter.measuring)
            split(false, 41 * perPoint / 50_000f, .04f)
        }
    }

    @Test fun aMissingReadNearAnIntegerDoesNotPermanentlyCorrectTheFirstLevel() {
        sample(1_000, true, 4_000_500)
        sample(61_000, true, 3_999_000)
        sample(62_000, true, null, 79)
        assertEquals(.03f, s.screenOnDrain, .0001f)
        sample(67_000, true, 3_950_500, 79)
        sample(367_000, true, null, 78)
        assertEquals(2f, s.screenOnDrain, .0001f)
    }

    @Test fun learnedDriftCannotCarryThePreviousScreensShareIntoTheNextDrop() {
        // At 45 mAh per point the 6% learning limit leaves 18 mAh
        // genuinely outstanding from the first nine levels.
        for (on in listOf(false, true)) for (perPoint in listOf(48_000L, 45_000L)) {
            val settled = maxOf(47_000L, perPoint)
            s = BatterySession()
            sample(1_000, on, 5_000_000, 100)
            var q = 4_999_000L
            sample(6_000, on, q, 100)
            for (i in 1..9) {
                val at = i * 120_000L
                sample(at, on, q, 100 - i)
                q = 5_000_000L - i * perPoint
                sample(at + 5_000, on, q, 100 - i)
            }
            sample(1_140_000, !on, q, 91)
            sample(1_200_000, !on, q, 90)
            sample(1_205_000, !on, 5_000_000L - 10 * settled, 90)
            split(on, 9 * settled / 50_000f, settled / 50_000f)
            assertTrue(meter.measuring)
        }
    }

    @Test fun driftSettlesBeforeNewScreenDrainRegardlessOfLevelTiming() {
        for (on in listOf(false, true)) for (fine in listOf(false, true)) {
            for (lag in listOf(false, true)) for (toggle in listOf(false, true)) {
                s = BatterySession()
                sample(1_000, on, 5_000_000, 100)
                var q = 4_999_000L
                sample(6_000, on, q, 100)
                for (i in 1..9) {
                    val at = i * 120_000L
                    sample(at, on, q, 100 - i)
                    q = 5_000_000L - i * 48_000
                    sample(at + 5_000, on, q, 100 - i)
                }
                sample(1_140_000, !on, q, 91)
                if (toggle) {
                    sample(1_145_000, on, q, 91)
                    sample(1_150_000, !on, q, 91)
                }
                if (fine) {
                    sample(1_160_000, !on, q - 8_000, 91)
                    split(on, 8.64f, .16f)
                }
                if (lag) sample(1_200_000, !on, if (fine) q - 8_000 else q, 90)
                sample(1_205_000, !on, q - 48_000, 90)
                assertTrue(meter.measuring)
                split(on, 8.64f, .96f)
            }
        }
    }

    @Test fun aRealPartialNinthUpdateStillBelongsToThePreviousScreen() {
        for (on in listOf(false, true)) for (combined in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, on, 5_000_000, 100)
            sample(6_000, on, 4_999_000, 100)
            for (i in 1..8) sample(i * 120_000L, on, 5_000_000L - i * 50_000, 100 - i)
            sample(1_080_000, on, 4_600_000, 91)
            sample(1_081_000, on, 4_568_000, 91)
            sample(1_082_000, !on, 4_568_000, 91)
            if (!combined) sample(1_083_000, !on, 4_550_000, 91)
            sample(1_200_000, !on, 4_500_000, 90)
            split(on, 9f, 1f)
        }
    }

    @Test fun aTinyMovementAtTheFirstDropCannotHideAFullCatchUp() {
        for (on in listOf(false, true)) for (full in listOf(null, 5_000_000L)) {
            s = BatterySession()
            sample(1_000, on, 4_000_000, full = full)
            sample(61_000, on, 3_998_500, full = full)
            sample(661_000, on, 3_998_499, 79, full = full)
            for (part in 1..4) sample(661_000L + part * 1_000L, on, 3_998_500 - 12_125L * part, 79, full = full)
            split(on, 1f, 0f)
            sample(966_000, on, null, 78, full = full)
            split(on, 2f, 0f)
        }
    }

    @Test fun aKnownHalfPointCrossingSurvivesFurtherDrainAtTheSameLevel() {
        for (fineBefore in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, true, 3_976_000)
            if (fineBefore) sample(31_000, true, 3_975_500)
            sample(61_000, true, 3_974_500, 79)
            sample(66_000, true, 3_973_000, 79)
            sample(361_000, true, 3_926_000, 79)
            sample(661_000, true, null, 78)
            split(true, 1.03f, 0f)
        }
    }

    @Test fun ordinaryDrainCannotRevokeAConfirmedFirstFraction() {
        for (on in listOf(false, true)) for ((start, first, full) in listOf(
            Triple(3_976_000L, 1_500L, null),        // Android estimates capacity.
            Triple(3_910_000L, 1_500L, 5_000_000L), // Offset gauge.
            Triple(3_975_600L, 400L, 5_000_000L),   // Crosses half a point one tick late.
        )) {
            s = BatterySession()
            fun read(t: Long, screen: Boolean, used: Long, level: Int) =
                sample(t, screen, start - used, level, full = full)
            read(1_000, on, 0, 80)
            read(61_000, on, first, 79)
            read(66_000, on, first + 1_500, 79)
            read(358_000, !on, 46_000, 79)
            read(359_000, on, 46_000, 79)
            read(361_000, on, 50_000, 79)
            sample(661_000, on, null, 78)
            val unit = full?.div(100f) ?: (start / 80f)
            split(on, 1f + first / unit, 0f)
        }
    }

    @Test fun aLaggingSecondLevelCannotTakeTheNewScreensDrainOnAndroid() {
        for (on in listOf(false, true)) {
            s = BatterySession()
            fun read(t: Long, screen: Boolean, used: Long, level: Int) =
                sample(t, screen, 3_976_000L - used, level, full = null)
            read(1_000, on, 0, 80)
            read(61_000, on, 1_500, 79)
            read(66_000, on, 3_000, 79)
            read(361_000, !on, 50_000, 79)
            read(362_000, !on, 50_000, 78)
            assertTrue(meter.measuring)
            read(367_000, !on, 51_500, 78)
            read(661_000, !on, 100_000, 78)
            split(on, 50_000f / 49_700, 50_000f / 49_700)
        }
    }

    @Test fun androidFirstFractionKeepsLaterCapacityCalibrationAccurate() {
        fun read(t: Long, on: Boolean, used: Long, level: Int) =
            sample(t, on, 3_976_000L - used, level, full = null)
        read(1_000, true, 0, 80)
        read(61_000, true, 1_500, 79)
        read(66_000, true, 3_000, 79)
        for (i in 1..9) {
            read(300_000L * i, true, 50_000L * i, 80 - i)
            read(300_000L * i + 10_000, true, 50_000L * i + 1_500, 79 - i)
        }
        read(3_000_000, false, 451_500, 70)
        read(3_001_000, false, 451_500, 69)
        read(3_006_000, false, 502_500, 69)
        assertTrue(meter.measuring)
        split(true, 501_500f / 49_700, 1_000f / 49_700)
    }

    @Test fun twoLateLevelsWithoutMovementCannotTeachASmallerCapacity() {
        for (partial in listOf(false, true)) {
            s = BatterySession()
            sample(1_000, false, 5_000_000, 100)
            sample(61_000, false, 4_980_000, 100)
            sample(3_601_000, false, 3_000_000, 60)
            sample(3_901_000, false, 3_000_000, 59)
            sample(4_201_000, true, 3_000_000, 58)
            if (partial) sample(4_205_000, true, 2_918_000, 58)
            sample(4_206_000, true, 2_900_000, 58)
            split(false, 42f, 0f)
        }
    }
}
