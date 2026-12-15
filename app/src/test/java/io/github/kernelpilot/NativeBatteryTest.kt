package io.github.kernelpilot

import io.github.kernelpilot.monitor.NativeBattery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files

/** Load a host build of battery_monitor.cpp via java.library.path for JNI coverage. */
class NativeBatteryTest {
    @Before fun requireNative() {
        if (java.lang.Boolean.getBoolean("kernelpilot.test.batteryJni")) assertTrue(NativeBattery.loaded)
        else assumeTrue(NativeBattery.loaded)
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
}
