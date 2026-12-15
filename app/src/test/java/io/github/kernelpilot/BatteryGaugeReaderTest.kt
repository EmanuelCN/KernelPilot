package io.github.kernelpilot

import io.github.kernelpilot.monitor.BatteryGaugeReader
import io.github.kernelpilot.monitor.ChargeIo
import io.github.kernelpilot.monitor.ChargePath
import io.github.kernelpilot.monitor.DeviceChargeIo
import io.github.kernelpilot.monitor.NativeBattery
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryGaugeReaderTest {
    private class Gauge : ChargeIo {
        var time = 0L
        override var rooted = false
        var androidValue: Long? = 4_000_000L
        var androidReads = 0
        val nodes = mutableMapOf<Pair<String, Boolean>, Long>()
        val reads = mutableListOf<Pair<String, Boolean>>()
        val saved = mutableMapOf<Boolean, String>()
        fun reader() = BatteryGaugeReader(this, saved::get, { root, route -> saved[root] = route }, { time })
        override fun android(): Long? { androidReads++; return androidValue }
        override suspend fun read(path: String, root: Boolean, keep: Boolean): Long {
            reads += path to root
            return nodes[path to root] ?: -1L
        }
        override fun close() {}
    }

    @Test fun grantedReadsAcceptMissingNewlinesAndStopOnRevocation() = runTest {
        val priv = HostShell()
        val file = Files.createTempFile("charge counter", ".txt").toFile()
        try {
            val io = DeviceChargeIo(priv) { 2_500_000L }
            file.writeText("4000000\n")
            assertEquals(4_000_000L, io.read(file.path, true, true))
            file.writeText("3995000")
            assertEquals(3_995_000L, io.read(file.path, true, true))
            priv.revoke()
            assertEquals(-2L, io.read(file.path, true, true))
            assertEquals(2, priv.log.size)
            assertEquals(2_500_000L, io.android())
        } finally {
            file.delete()
        }
    }

    @Test fun missingNodesStayOnAndroidAcrossRestartsAndRootChangesSelectTheirOwnRoute() = runTest {
        val io = Gauge()
        io.reader().use { assertEquals("android", it.read(80f).source) }
        assertEquals(ChargePath.entries.size, io.reads.size)
        io.reads.clear()
        val reader = io.reader()
        repeat(50) { assertEquals(4_000_000L, reader.read(80f).uah) }
        assertEquals(0, io.reads.size)
        io.rooted = true
        val path = ChargePath.BMS
        io.nodes[path.path to true] = 3_999_000L
        io.nodes[path.full to true] = 5_000_000L
        val root = reader.read(80f)
        assertEquals("root/BMS", root.source)
        assertEquals(5_000_000L, root.fullUah)
        io.reads.clear()
        io.reader().use { assertEquals(root, it.read(80f)) }
        assertEquals(listOf(path.path to true, path.full to true), io.reads)
        io.reads.clear()
        io.rooted = false
        assertEquals("android", reader.read(80f).source)
        assertEquals(0, io.reads.size)
    }

    @Test fun successfulRouteReusesJustOneNodeAndRecoversIfItDisappears() = runTest {
        val io = Gauge()
        val path = ChargePath.BATTERY
        io.nodes[path.path to false] = 4_000_000L
        val reader = io.reader()
        assertEquals("app/BATTERY", reader.read(80f).source)
        io.reads.clear()
        repeat(100) {
            io.nodes[path.path to false] = 4_000_000L - it
            assertEquals(4_000_000L - it, reader.read(80f).uah)
        }
        assertEquals(List(100) { path.path to false }, io.reads)
        assertEquals(0, io.androidReads)
        io.nodes.clear()
        assertEquals("android", reader.read(80f).source)
        io.nodes[ChargePath.BMS.path to false] = 3_999_000L
        assertEquals("app/BMS", reader.read(80f).source)
    }

    @Test fun aTimeoutNeverBecomesAPermanentNegativeAndInvalidChargeNowIsSkipped() = runTest {
        val io = Gauge()
        val path = ChargePath.BATTERY
        io.nodes[path.path to false] = -2
        io.nodes[ChargePath.BATTERY_NOW.path to false] = 1
        val reader = io.reader()
        assertEquals("android", reader.read(80f).source)
        assertNull(io.saved[false])
        io.reads.clear()
        repeat(100) { reader.read(80f) }
        assertEquals(0, io.reads.size)
        io.nodes[path.path to false] = 4_000_000
        io.time += 900_000
        assertEquals("app/BATTERY", reader.read(80f).source)
        io.nodes[path.path to false] = -2
        assertEquals("android", reader.read(80f).source)
        io.nodes[path.path to false] = 3_997_000
        assertEquals(3_997_000L, reader.read(80f).uah)
    }

    @Test fun lowBatteryDoesNotMaskMismatchedFullCapacity() = runTest {
        val path = ChargePath.BATTERY
        for (capacity in listOf(2_500_000L, 5_000_000L)) {
            val io = Gauge()
            io.nodes[path.path to false] = capacity / 20
            io.nodes[path.full to false] = 7_500_000L - capacity
            io.reader().use { assertNull(it.read(5f).fullUah) }
            io.nodes[path.full to false] = capacity
            io.reader().use { assertEquals(capacity, it.read(5f).fullUah) }
        }
    }

    @Test fun frozenCounterSwitchesOnceToAWorkingAndroidSource() = runTest {
        val io = Gauge()
        io.nodes[ChargePath.BATTERY.path to false] = 4_000_000
        val reader = io.reader()
        assertEquals("app/BATTERY", reader.read(80f).source)
        assertEquals("app/BATTERY", reader.read(79f).source)
        io.androidValue = 3_900_000
        assertEquals("android", reader.read(78f).source)
        io.reads.clear()
        io.reader().use { assertEquals("android", it.read(78f).source) }
        assertEquals(0, io.reads.size)
    }

    @Test fun unsupportedAndroidPropertyBacksOffAndRecoversWithoutKernelDiscovery() = runTest {
        val io = Gauge()
        io.androidValue = null
        val reader = io.reader()
        repeat(50) { assertNull(reader.read(80f).uah) }
        assertEquals(3, io.androidReads)
        io.reads.clear()
        io.time += 900_000
        io.androidValue = 3_999_000
        assertEquals(3_999_000L, reader.read(80f).uah)
        assertEquals(0, io.reads.size)
    }

    @Test fun nearEmptyDiscoveryNeverPoisonsTheRouteOrPinsAnUnvalidatedCapacity() = runTest {
        for (path in listOf(ChargePath.BATTERY, ChargePath.BATTERY_NOW)) {
            val io = Gauge()
            val reader = io.reader()
            io.nodes[path.full to false] = 5_000_000L
            io.nodes[path.path to false] = 0
            assertEquals("android", reader.read(0f).source)
            assertNull(io.saved[false])
            io.nodes[path.path to false] = 600_000L
            assertEquals(5_000_000L, reader.read(12f).fullUah)
            for ((level, charge) in listOf(1f to 70_000L, 4f to 265_000L)) {
                io.nodes[path.path to false] = charge
                io.reader().use { assertEquals(5_000_000L, it.read(level).fullUah) }
            }
            io.nodes[path.path to false] = 350_000L
            io.reader().use {
                assertNull(it.read(4f).fullUah)
                io.nodes[path.path to false] = 750_000L
                assertEquals(5_000_000L, it.read(15f).fullUah)
            }
        }
    }

    @Test fun retainedDescriptorsFollowTheRequestedPath() = runTest {
        if (!NativeBattery.loaded) return@runTest
        val first = Files.createTempFile("gauge", ".txt").toFile()
        val second = Files.createTempFile("gauge", ".txt").toFile()
        try {
            first.writeText("4000000")
            second.writeText("2000000")
            DeviceChargeIo(HostShell()) { null }.use {
                assertEquals(4_000_000L, it.read(first.path, false, true))
                assertEquals(2_000_000L, it.read(second.path, false, true))
            }
        } finally {
            first.delete()
            second.delete()
        }
    }
}
