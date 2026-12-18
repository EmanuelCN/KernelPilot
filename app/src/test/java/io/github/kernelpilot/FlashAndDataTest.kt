package io.github.kernelpilot

import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.BootConfig
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.flash.Ak3Check
import io.github.kernelpilot.flash.AnyKernel
import io.github.kernelpilot.flash.FlashException
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.FlashStep
import io.github.kernelpilot.flash.ImageKind
import io.github.kernelpilot.flash.Images
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.kernel.Props
import io.github.kernelpilot.monitor.BatteryAccounting
import io.github.kernelpilot.monitor.BatteryStatsParser
import io.github.kernelpilot.monitor.BatteryUsage
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.profiles.SpecialSettings
import io.github.kernelpilot.ui.screens.Picked
import io.github.kernelpilot.ui.screens.stagedInput
import io.github.kernelpilot.ui.validCustomPath
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FlashAndDataTest {
    @Test fun batteryUsageReadsVendorReportsLargerThanOneShellArgument() = runTest {
        val report = File.createTempFile("battery-usage", ".txt")
        try {
            report.writeText("History: sample record\n".repeat(8_000) +
                "  Estimated power use (mAh):\n  UID u0a12: 12.5 fg: 2.0\n")
            val shell = HostShell { script ->
                """
                dumpsys() {
                    [ "$2" = "--charged" ] || return 1
                    cat ${q(report.absolutePath)}
                }
                printf() { /usr/bin/printf "$@"; }
                $script
                """.trimIndent()
            }
            val usage = BatteryUsage(shell, supportsUsageReport = true)
            val loaded = usage.get() as BatteryUsage.Load.Ok
            assertEquals(listOf(10012 to 12.5), loaded.result.perUid)
            assertEquals(loaded, usage.get())
            assertEquals(listOf("dumpsys batterystats --charged"), shell.log)
        } finally {
            report.delete()
        }
    }

    @Test fun batteryUsageAddsTheUsageReportWhenTheFullReportLacksIt() = runTest {
        val shell = HostShell { script ->
            when (script) {
                "dumpsys batterystats --charged" -> "printf '%s\\n' 'Statistics since last charge:' '  Time on battery: 1h 0m 0s 0ms (100.0%) realtime, 20m 0s 0ms (33.3%) uptime'"
                "dumpsys batterystats --usage" -> "printf '%s\\n' '  Estimated power use (mAh):' '    UID u0a12: 3.2'"
                else -> script
            }
        }
        val loaded = BatteryUsage(shell, supportsUsageReport = true).get() as BatteryUsage.Load.Ok
        assertEquals(listOf(10012 to 3.2), loaded.result.perUid)
        assertEquals(3_600_000L, loaded.result.onBatteryMs)
        assertEquals(1_200_000L, loaded.result.onBatteryUptimeMs)
        assertEquals(listOf("dumpsys batterystats --charged", "dumpsys batterystats --usage"), shell.log)
    }

    @Test fun batteryUsageWithoutRootOrAdbGrantReportsNoAccess() = runTest {
        val shell = HostShell(root = false)
        assertEquals(BatteryUsage.Load.NoAccess, BatteryUsage(shell, adb = { false }).get())
        assertTrue(shell.log.isEmpty())
    }

    private fun bootHeader(version: Int, kernel: Int, ramdisk: Int): ByteArray {
        val b = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        b.put("ANDROID!".toByteArray())
        b.putInt(8, kernel)
        if (version >= 3) b.putInt(12, ramdisk) else { b.putInt(16, ramdisk); b.putInt(36, 4096) }
        b.putInt(40, version)
        // gzip kernel right after the 4 KiB header page
        b.put(4096, 0x1f); b.put(4097, 0x8b.toByte())
        return b.array()
    }

    @Test fun bootImageKinds() {
        val v2 = Images.parse(bootHeader(2, 10_000, 5_000), 8192)
        assertEquals(ImageKind.BOOT, v2.kind); assertEquals(2, v2.headerVersion); assertEquals("gzip", v2.kernelFormat)
        assertEquals(ImageKind.BOOT, Images.parse(bootHeader(4, 10_000, 0), 8192).kind)
        assertEquals(ImageKind.INIT_BOOT, Images.parse(bootHeader(4, 0, 9_000), 8192).kind)
        val vb = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).put("VNDRBOOT".toByteArray()).putInt(8, 4).array()
        assertEquals(ImageKind.VENDOR_BOOT to 4, Images.parse(vb, 64).let { it.kind to it.headerVersion })
        val dtbo = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).putInt(0xd7b7ab1e.toInt()).array()
        assertEquals(ImageKind.DTBO, Images.parse(dtbo, 32).kind)
        assertTrue(Images.parse("AVB0xxxx".toByteArray(), 8).kind.partitions.isEmpty()) // vbmeta refused
        assertEquals(ImageKind.UNKNOWN, Images.parse(ByteArray(64), 64).kind)
    }

    @Test fun recoveryAcceptsAndroidImagesWithCompleteRamdisks() {
        for (version in 0..4) {
            assertTrue("Android boot header v$version",
                Images.parse(bootHeader(version, 4096, 4096), 12288).supportsRecovery)
        }
        val ramdiskOnly = Images.parse(bootHeader(2, 0, 4096), 8192)
        val initBoot = Images.parse(bootHeader(4, 0, 4096), 8192)
        assertEquals(ImageKind.RECOVERY_RAMDISK, ramdiskOnly.kind)
        assertEquals(listOf("recovery"), Images.manualPartitions(ramdiskOnly, "custom.img"))
        assertEquals(listOf("init_boot"), Images.manualPartitions(initBoot, "init_boot.img"))
        assertEquals(listOf("recovery"), Images.manualPartitions(initBoot, "recovery.img"))
        assertFalse(Images.parse(bootHeader(2, 4096, 4096), 8192).supportsRecovery)
        assertFalse(Images.parse(bootHeader(2, 4096, 0), 8192).supportsRecovery)
        assertFalse(Images.parse(bootHeader(5, 4096, 4096), 12288).supportsRecovery)
        assertTrue(Images.manualPartitions(Images.parse(ByteArray(64), 64), "recovery.img").isEmpty())
    }

    @Test fun manualRecoveryTargetsRequireExplicitSelectionAndNeverDefaultToBoot() {
        val info = Images.parse(bootHeader(2, 4096, 4096), 12288)
        fun partition(name: String, slot: String) = Partition(name, slot, "/dev/block/by-name/$name$slot", 65536)
        fun picked(name: String) = Picked.Image(File(name), name, info, Images.manualPartitions(info, name))

        val boot = partition("boot", "_a")
        val recoveryA = partition("recovery", "_a")
        val recoveryB = partition("recovery", "_b")
        val sharedRecovery = partition("recovery", "")
        val layout = PartitionLayout("/dev/block/by-name", true, false, "_a", listOf(boot, recoveryA, recoveryB))
        val recovery = picked("RECOVERY_A.IMG")
        assertEquals(listOf(recoveryA, recoveryB), recovery.targets(layout))
        assertNull(recovery.defaultTarget(layout))
        val sharedOnAb = layout.copy(partitions = listOf(boot, sharedRecovery))
        assertEquals(listOf(sharedRecovery), recovery.targets(sharedOnAb))
        assertNull(recovery.defaultTarget(sharedOnAb))

        val nonAb = PartitionLayout("/dev/block/by-name", false, false, "",
            listOf(partition("boot", ""), sharedRecovery))
        val legacyRecovery = picked("recovery.img")
        assertEquals(listOf(sharedRecovery), legacyRecovery.targets(nonAb))
        assertNull(legacyRecovery.defaultTarget(nonAb))

        val noRecovery = layout.copy(partitions = listOf(boot))
        assertTrue(recovery.targets(noRecovery).isEmpty())
        assertNull(recovery.defaultTarget(noRecovery))

        val ambiguous = picked("custom.img")
        assertEquals(listOf(boot, recoveryA, recoveryB), ambiguous.targets(layout))
        assertNull(ambiguous.defaultTarget(layout))
        assertEquals(boot, ambiguous.defaultTarget(noRecovery))
        assertEquals(boot, picked("boot.img").defaultTarget(layout))
    }

    @Test fun avbFooterDetected() {
        val tail = ByteArray(64).also { "AVBf".toByteArray().copyInto(it, 0) }
        assertTrue(Images.parse(bootHeader(4, 1, 0), 8192, tail).hasAvbFooter)
    }

    private fun zip(entries: Map<String, String>): File {
        val f = File.createTempFile("ak3", ".zip")
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { (n, c) -> z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return f
    }

    private val ak3Script = """
        properties() { '
        kernel.string=Fancy Kernel r42
        do.devicecheck=1
        device.name1=kalama
        device.name2=
        supported.versions=13-15
        '; }
        block=boot;
        is_slot_device=1;
    """.trimIndent()

    @Test fun anyKernelKeepsVariantMarkersInPrivateStorage() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val name = "_FD-__ksu-alioth-20261209-W-effcpu-j3s.zip"
            val old = File(dir, "flash/input").apply { parentFile!!.mkdirs(); writeText("old") }
            val file = stagedInput(dir, "primary:Download/../../$name")
            assertEquals(File(old, name), file.canonicalFile)
            file.writeText("one")
            val next = stagedInput(dir, "next-stk.zip")
            assertFalse(file.exists())
            assertEquals(old, next.parentFile)
            assertTrue(runCatching { stagedInput(dir, "..") }.isFailure)
        } finally { dir.deleteRecursively() }
    }

    @Test fun installerProgressSpansAllBackupsAndWaitsForInstaller() {
        val log = FlashLog(null)
        log.beginManual(null, backups = 2, installer = true)
        val levels = mutableListOf(log.execution.value!!.overall)
        for (target in listOf("boot_a", "dtbo_a")) {
            for (step in listOf(FlashStep.BACKUP, FlashStep.VERIFY_BACKUP)) {
                log.step(step, target)
                levels += log.execution.value!!.overall
                log.stepProgress(1f)
                levels += log.execution.value!!.overall
                log.progress(null)
                levels += log.execution.value!!.overall
            }
        }
        log.step(FlashStep.INSTALL)
        levels += log.execution.value!!.overall
        assertEquals(levels.sorted(), levels)
        assertEquals(5f / 6f, levels.last(), 0.001f)
    }

    private val installer = mapOf(
        "anykernel.sh" to ak3Script,
        "META-INF/com/google/android/update-binary" to "#!/sbin/sh",
        "tools/ak3-core.sh" to "core",
        "tools/busybox" to "x",
    )

    @Test fun anyKernelRejectsDamagedPayloadOnFirstPickAndAfterReview() {
        val file = File.createTempFile("ak3", ".zip")
        try {
            val payload = "stored kernel payload".toByteArray()
            ZipOutputStream(file.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("Image").apply {
                    method = ZipEntry.STORED
                    size = payload.size.toLong()
                    crc = CRC32().apply { update(payload) }.value
                })
                z.write(payload)
                for ((name, value) in installer) {
                    z.putNextEntry(ZipEntry(name))
                    z.write(value.toByteArray())
                }
            }
            val reviewed = AnyKernel.inspect(file) as Ak3Check.Valid
            reviewed.verifyUnchanged(file)
            val bytes = file.readBytes()
            val offset = bytes.toString(Charsets.ISO_8859_1).indexOf("stored kernel payload")
            bytes[offset] = 0
            file.writeBytes(bytes)
            repeat(2) { assertTrue(AnyKernel.inspect(file) is Ak3Check.Invalid) }
            assertTrue(runCatching { reviewed.verifyUnchanged(file) }.exceptionOrNull() is FlashException)
        } finally { file.delete() }
    }

    @Test fun anyKernelRejectsEmptyInstallerFiles() {
        for (name in installer.keys) {
            val file = zip(installer + (name to ""))
            try { assertTrue(name, AnyKernel.inspect(file) is Ak3Check.Invalid) } finally { file.delete() }
        }
    }

    @Test fun anyKernelInspection() {
        val ok = zip(installer)
        val c = AnyKernel.inspect(ok) as Ak3Check.Valid
        assertEquals("Fancy Kernel r42", c.info.kernelString)
        assertEquals(listOf("kalama"), c.info.devices)
        assertTrue(AnyKernel.deviceMatches(c.info, listOf("KALAMA")))
        assertFalse(AnyKernel.deviceMatches(c.info, listOf("lynx")))

        val slip = zip(mapOf("anykernel.sh" to ak3Script, "../../etc/evil" to "x"))
        assertTrue((AnyKernel.inspect(slip) as Ak3Check.Invalid).reason.contains("Unsafe"))
        val notAk3 = zip(mapOf("META-INF/com/google/android/update-binary" to "x"))
        assertTrue(AnyKernel.inspect(notAk3) is Ak3Check.Invalid)
        val ak2 = zip(mapOf("anykernel.sh" to ak3Script, "META-INF/com/google/android/update-binary" to "x", "tools/ak2-core.sh" to "", "tools/busybox" to "x"))
        assertTrue(AnyKernel.inspect(ak2) is Ak3Check.Invalid)
        assertTrue(AnyKernel.inspect(File.createTempFile("bad", ".zip").apply { writeText("not a zip") }) is Ak3Check.Invalid)
    }

    @Test fun slotHelpers() {
        val l = PartitionLayout("/dev/block/by-name", true, true, "_a", listOf(Partition("boot", "_a", "/dev/block/by-name/boot_a", 100), Partition("boot", "_b", "/dev/block/by-name/boot_b", 100)))
        assertEquals("_b", l.inactiveSlot)
        assertEquals("boot_b", l.find("boot", "_b")!!.fullName)
        assertNull(l.find("init_boot", "_a"))
        assertEquals("", PartitionLayout("/x", false, false, "", emptyList()).inactiveSlot)
    }

    @Test fun kernelConfigValidation() {
        assertTrue(KernelUpdates.parse(KernelUpdates.template()).isSuccess)
        val http = KernelUpdates.template().replace("https://example.org/kernel/MyKernel", "http://example.org/kernel/MyKernel")
        assertTrue(KernelUpdates.parse(http).isFailure)
        assertTrue(KernelUpdates.parse("""{"kernel":{"name":"a","version":"1","url":"https://x/y","type":"image","partition":"system"}}""").isFailure)
        assertTrue(KernelUpdates.parse("""{"kernel":{"name":"a","version":"1","url":"https://x/y","sha256":"zz"}}""").isFailure)
        assertTrue(KernelUpdates.parse("not json").isFailure)
    }

    @Test fun specialSettingsBuildOnlyTypedCommands() {
        val cmds = SpecialSettings.commands(SpecialParams(wifi = false, resolution = "1080x2400; reboot", density = 5000, orientation = 7, brightnessPercent = 50))
        assertTrue(cmds.contains("svc wifi disable"))
        assertTrue(cmds.none { it.contains("reboot") })       // malformed resolution dropped
        assertTrue(cmds.none { it.startsWith("wm density") }) // out-of-range density dropped
        assertTrue(cmds.none { it.contains("user_rotation") })
        assertTrue(cmds.contains("settings put system screen_brightness 127"))
        assertEquals(listOf("wm size reset"), SpecialSettings.commands(SpecialParams(resolution = "reset")))
    }

    @Test fun pathAndNameValidation() {
        assertTrue(validCustomPath("/sys/module/foo/parameters/bar"))
        assertTrue(validCustomPath("/proc/sys/vm/swappiness"))
        assertFalse(validCustomPath("/data/system/packages.xml"))
        assertFalse(validCustomPath("/sys/../data/x"))
        assertFalse(validCustomPath("sys/kernel"))
        assertTrue(Props.validName("ro.config.media_vol_steps"))
        assertFalse(Props.validName("a; rm -rf /"))
        assertFalse(Props.validName(""))
    }

    @Test fun batteryAccounting() {
        var s = BatterySession()
        s = BatteryAccounting.checkpoint(s, 1_000, 1_000, 80f, screenOn = true, powered = false) // baseline
        s = BatteryAccounting.checkpoint(s, 3_601_000, 3_601_000, 70f, screenOn = false, powered = false) // 1 h screen on, -10%
        s = BatteryAccounting.checkpoint(s, 7_201_000, 3_901_000, 69f, screenOn = true, powered = false) // 1 h off, 5 min awake
        assertEquals(3_600_000L, s.screenOnMs); assertEquals(10f, s.screenOnDrain, 0.01f)
        assertEquals(3_600_000L, s.screenOffMs); assertEquals(3_300_000L, s.deepSleepMs)
        assertEquals(1f, BatteryAccounting.perHour(s.screenOffDrain, s.screenOffDrainMs)!!, 0.01f)
        // Charging does not count as drain; a reboot (clock went back) only re-baselines.
        val c = BatteryAccounting.checkpoint(s, 7_300_000, 3_950_000, 75f, screenOn = true, powered = true)
        assertEquals(s.screenOnDrain, c.screenOnDrain, 0.01f)
        // The last 99 seconds before connection include only 49 seconds of uptime.
        assertEquals(s.screenOnMs + 49_000, c.screenOnMs)
        assertEquals(s.screenOnDrainMs + 49_000, c.screenOnDrainMs)
        assertEquals(s.screenOffMs + 50_000, c.screenOffMs)
        assertEquals(s.deepSleepMs + 50_000, c.deepSleepMs)
        val stillPowered = BatteryAccounting.checkpoint(c, 7_400_000, 3_953_000, 74f, screenOn = false, powered = true)
        val unplugged = BatteryAccounting.checkpoint(stillPowered, 7_500_000, 4_000_000, 74f, screenOn = false, powered = false)
        assertEquals(c.screenOffMs, unplugged.screenOffMs)
        assertEquals(c.screenOffDrainMs, unplugged.screenOffDrainMs)
        assertEquals(c.deepSleepMs, unplugged.deepSleepMs)
        val after = BatteryAccounting.checkpoint(unplugged, 7_600_000, 4_025_000, 73f, screenOn = true, powered = false)
        assertEquals(unplugged.screenOffMs + 100_000, after.screenOffMs)
        assertEquals(unplugged.screenOffDrainMs + 100_000, after.screenOffDrainMs)
        assertEquals(unplugged.deepSleepMs + 75_000, after.deepSleepMs)
        assertEquals(s.screenOffDrain + 1f, after.screenOffDrain, .01f)
        val r = BatteryAccounting.checkpoint(c, 5_000, 5_000, 74f, screenOn = true, powered = false)
        assertEquals(c.screenOnMs, r.screenOnMs)
        assertNull(BatteryAccounting.perHour(1f, 10_000))
    }

    @Test fun batteryStatsLegacyAndModern() {
        val legacy = """
            Statistics since last charge:
              Time on battery: 1d 13h 51m 33s 398ms (98.7%) realtime, 12h 21m 51s 738ms (32.7%) uptime
              Last learned battery capacity: 3909 mAh
              Estimated power use (mAh):
                Capacity: 3854, Computed drain: 1600, actual drain: 1500-1550
                Uid u0a123: 790
                Screen: 15.2
                Cell standby: 0.01
                Wifi: 0.0
                Uid 1000: 50.5
        """.trimIndent()
        val l = BatteryStatsParser.parse(legacy)
        assertEquals(listOf(10123 to 790.0, 1000 to 50.5), l.perUid)
        assertEquals(15.2, l.components["Screen"]!!, 0.001)
        assertEquals("3909 mAh", l.learnedCapacity)
        assertTrue(l.timeOnBattery!!.startsWith("1d 13h"))
        val modern = """
              Estimated power use (mAh):
                Capacity: 4614, Computed drain: 486, actual drain: 461-507
                Global
                  screen: 156 apps: 156 duration: 3h 12m
                  wifi: 2.10 apps: 2.10
                UID u0a221: 166 fg: 140 bg: 26.1 ( screen=120 cpu=40 )
                UID u10a5: 3.0
        """.trimIndent()
        val m = BatteryStatsParser.parse(modern)
        assertEquals(10221, m.perUid[0].first); assertEquals(1010005, m.perUid[1].first)
        assertEquals(156.0, m.components["Screen"]!!, 0.001)
        assertEquals(2.1, m.components["Wi-Fi"]!!, 0.001)
    }

    @Test fun jsonStoreSurvivesCorruptionAndRoundTrips() = runTest {
        val f = File.createTempFile("boot", ".json")
        f.writeText("{ broken")
        val store = JsonStore(f, BootConfig.serializer(), BootConfig())
        assertTrue(store.value.values.isEmpty())
        store.update { it.copy(values = mapOf("cpu.policy0.max" to "2016000")) }
        assertEquals("2016000", JsonStore(f, BootConfig.serializer(), BootConfig()).value.values["cpu.policy0.max"])
        // Imported data must parse as the model; arbitrary JSON is rejected.
        assertTrue(runCatching { store.importJson("[1,2]") }.isFailure)
        assertEquals(1, AppJson.decodeFromString(BootConfig.serializer(), store.exportJson()).values.size)
    }
}
