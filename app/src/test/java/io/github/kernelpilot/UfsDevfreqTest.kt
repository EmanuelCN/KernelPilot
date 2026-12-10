package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.FreqUnit
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Ufs
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class UfsDevfreqTest {
    @Test fun resolvesHostAliasesAndUsesAdvertisedControlsInHertz() = runTest {
        val kernel = FakeKernel()
        try {
            val host = "/sys/devices/platform/soc/1d84000.ufshc"
            val devfreq = "$host/devfreq/1d84000.ufshc"
            kernel.dir("/sys/bus/platform/drivers/ufshcd-qcom")
                .file("$devfreq/cur_freq", "75000000")
                .file("$devfreq/min_freq", "75000000")
                .file("$devfreq/max_freq", "300000000")
                .file("$devfreq/available_frequencies", "300000000 75000000 0 75000000")
                .file("$devfreq/governor", "simple_ondemand")
                .file("$devfreq/available_governors", "performance simple_ondemand")
            kernel.link("$host/driver", "/sys/bus/platform/drivers/ufshcd-qcom")
            kernel.link("$devfreq/device", host)
            kernel.link("/sys/class/devfreq/1d84000.ufshc", devfreq)
            kernel.link("/sys/class/devfreq/devfreq0", devfreq)
            val io = kernel.io(direct = false)
            val ufs = Ufs.discover(io).single()
            assertEquals("1d84000.ufshc", ufs.device)
            assertEquals(host, ufs.identity)
            assertEquals(75_000L, Ufs.clockKhz(io.read(requireNotNull(ufs.clock))))
            assertEquals(300_000L, Ufs.clockKhz(io.read(requireNotNull(ufs.maxClock))))
            val repository = TunableRepository(io)
            val controls = repository.load(Ufs.specs(io, listOf(ufs))).associateBy { it.spec.path.substringAfterLast('/') }
            val current = controls.getValue("cur_freq")
            val min = controls.getValue("min_freq")
            val max = controls.getValue("max_freq")
            val governor = controls.getValue("governor")
            assertEquals(Availability.READ_ONLY, current.availability)
            assertEquals("Current frequency", current.spec.label)
            assertEquals("75 MHz", current.display)
            assertFalse(current.canApplyOnBoot)
            assertEquals(Availability.WRITABLE, min.availability)
            assertEquals(FreqUnit.HZ, min.spec.freqUnit)
            assertEquals("75 MHz", min.display)
            assertEquals(listOf("75000000", "300000000"), min.choices)
            assertEquals(max.spec.id, min.spec.pairId)
            assertEquals(min.spec.id, max.spec.pairId)
            assertTrue(repository.apply(min.spec, "150000000") is WriteOutcome.Failed)
            assertTrue(repository.apply(min.spec, "300000000") is WriteOutcome.Applied)
            assertTrue(repository.apply(max.spec, "300000000") is WriteOutcome.Applied)
            assertTrue(repository.apply(governor.spec, "performance") is WriteOutcome.Applied)
            assertEquals("300000000", kernel.read("$devfreq/min_freq"))
            assertEquals("performance", kernel.read("$devfreq/governor"))

            // When userspace governor exposes set_freq, Ufs.specs includes Target frequency.
            kernel.file("$devfreq/governor", "userspace")
                .file("$devfreq/userspace/set_freq", "75000000")
            val userspaceControls = repository.load(Ufs.specs(io, listOf(ufs))).associateBy { it.spec.path.substringAfterLast('/') }
            val target = userspaceControls.getValue("set_freq")
            assertEquals(Availability.WRITABLE, target.availability)
            assertEquals("Target frequency", target.spec.label)
            assertEquals("75 MHz", target.display)
            assertTrue(repository.apply(target.spec, "300000000") is WriteOutcome.Applied)
            assertEquals("300000000", kernel.read("$devfreq/userspace/set_freq"))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun discoversOtherHostBindingsAndKeepsPartialSupportIndependent() = runTest {
        val kernel = FakeKernel()
        try {
            val mtk = "/sys/devices/platform/112b0000.storage"
            val exynos = "/sys/class/devfreq/devfreq4"
            kernel.file("$mtk/uevent", "DRIVER=ufshcd-mtk")
                .file("$mtk/devfreq/devfreq3/cur_freq", "96000000")
                .file("$mtk/devfreq/devfreq3/min_freq", "96000000")
                .file("$exynos/device/of_node/compatible", "samsung,exynosautov9-ufs\u0000")
                .file("$exynos/governor", "simple_ondemand")
                .file("$exynos/available_governors", "performance simple_ondemand")
                .file("/sys/class/devfreq/ufs-bw/device/uevent", "DRIVER=qcom-devfreq-icc\nOF_COMPATIBLE_0=qcom,ufs-ddr")
                .file("/sys/class/devfreq/ufs-bw/cur_freq", "300000000")
            kernel.link("/sys/class/devfreq/devfreq3", "$mtk/devfreq/devfreq3")
            val io = kernel.io(direct = false)
            val hosts = Ufs.discover(io)
            assertEquals(listOf("devfreq3", "devfreq4"), hosts.map { it.device })
            assertEquals(mtk, hosts[0].identity)
            assertEquals("/sys/class/devfreq/devfreq3/cur_freq", hosts[0].clock)
            assertNull(hosts[0].maxClock)
            assertNull(hosts[1].clock)
            val specs = Ufs.specs(io, hosts)
            assertEquals(listOf("/sys/class/devfreq/devfreq3/cur_freq", "$exynos/governor"), specs.map { it.path })
            val loaded = TunableRepository(io).load(specs).associateBy { it.spec.path }
            assertEquals("96 MHz", loaded.getValue("/sys/class/devfreq/devfreq3/cur_freq").display)
            assertEquals(Availability.READ_ONLY, loaded.getValue("/sys/class/devfreq/devfreq3/cur_freq").availability)
            assertNull(Ufs.clockKhz("0"))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun ignoresNonHostDevfreqDevicesAndUsesNoAssumedUfsNode() = runTest {
        val kernel = FakeKernel()
        try {
            val base = "/sys/class/devfreq"
            kernel.file("$base/ufs-bw/device/uevent", "DRIVER=devfreq-icc\nOF_COMPATIBLE_0=qcom,devfreq-icc-ufs")
                .file("$base/ufs-bw/cur_freq", "300000000")
                .file("$base/ufs-phy/device/of_node/compatible", "qcom,sm8550-qmp-ufs-phy\u0000")
                .file("$base/ufs-phy/cur_freq", "100000000")
                .file("$base/1d84000.ufshc/cur_freq", "75000000")
            val io = kernel.io()
            val hosts = Ufs.discover(io)
            assertTrue(hosts.isEmpty())
            assertTrue(Ufs.specs(io, hosts).isEmpty())
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun resolvesMediatekRothkoZeroCurFreqAndClkscaleModes() = runTest {
        val kernel = FakeKernel()
        try {
            val host = "/sys/devices/platform/soc/112b0000.ufshci"
            val devfreq = "$host/devfreq/112b0000.ufshci"
            kernel.dir("/sys/bus/platform/drivers/ufshcd-mtk")
                .file("$devfreq/cur_freq", "0")
                .file("$devfreq/min_freq", "273000000")
                .file("$devfreq/max_freq", "499200000")
                .file("$devfreq/available_frequencies", "273000000 499200000")
                .file("$devfreq/trans_stat", "     From  :   To\n           : 273000000 499200000   time(ms)\n  273000000:         0         0         0\n  499200000:         0         0         0\nTotal transition : 0\n")
                .file("$host/clkscale_enable", "1")
                .file("$host/clkscale/clkscale_control", "current: 0\n=== clkscale control ===\n1: scale down\n2: scale up\n")
            kernel.link("$host/driver", "/sys/bus/platform/drivers/ufshcd-mtk")
            kernel.link("$devfreq/device", host)
            kernel.link("/sys/class/devfreq/112b0000.ufshci", devfreq)
            val io = kernel.io(direct = false)
            val ufs = Ufs.discover(io).single()
            assertEquals("112b0000.ufshci", ufs.device)
            assertEquals(FreqUnit.HZ, ufs.freqUnit)
            assertEquals(273_000L, ufs.hardwareMinKhz)
            assertEquals(499_200L, ufs.hardwareMaxKhz)

            // Initial boot state: cur_freq == 0 and 0 devfreq transitions -> running at max_freq.
            var values = io.readMany(ufs.liveClockPaths)
            assertEquals(499_200L, Ufs.currentClockKhz(ufs, values))
            assertEquals(499_200L, Ufs.maxClockKhz(ufs, values))

            // Memory HW UFS specs also expose the resolved Current frequency row on MediaTek.
            val repo = TunableRepository(io)
            val bootSpecs = Ufs.specs(io, listOf(ufs))
            val bootCurrent = repo.load(bootSpecs).single { it.spec.id.endsWith(":current") }
            assertEquals(Availability.READ_ONLY, bootCurrent.availability)
            assertEquals("499 MHz", bootCurrent.display)

            // MediaTek mtkpower forces scale-down via clkscale_control while cur_freq remains 0.
            kernel.file("$host/clkscale/clkscale_control", "current: 3\n1: scale down\n")
            values = io.readMany(ufs.liveClockPaths)
            assertEquals(273_000L, Ufs.currentClockKhz(ufs, values))
            assertEquals("273 MHz", repo.load(bootSpecs).single { it.spec.id.endsWith(":current") }.display)

            // Active trans_stat row wins over clkscale_control when devfreq has tracked a level.
            kernel.file("$devfreq/trans_stat", "     From  :   To\n* 499200000:         1         0       500\nTotal transition : 1\n")
            values = io.readMany(ufs.liveClockPaths)
            assertEquals(499_200L, Ufs.currentClockKhz(ufs, values))

            // Real non-zero cur_freq always takes top priority.
            kernel.file("$devfreq/cur_freq", "273000000")
            values = io.readMany(ufs.liveClockPaths)
            assertEquals(273_000L, Ufs.currentClockKhz(ufs, values))

            // Disabling clkscale locks host to max_freq even if cur_freq drops back to 0.
            kernel.file("$devfreq/cur_freq", "0")
                .file("$devfreq/trans_stat", "Total transition : 2\n")
                .file("$host/clkscale/clkscale_control", "current: 0\n")
                .file("$host/clkscale_enable", "0")
            values = io.readMany(ufs.liveClockPaths)
            assertEquals(499_200L, Ufs.currentClockKhz(ufs, values))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun discoversCrossOemUfsBindingsPlatformFallbackAndKhzUnits() = runTest {
        val kernel = FakeKernel()
        try {
            // Google Tensor UFS driver name + JEDEC compatible + platform devfreq without /sys/class/devfreq entry.
            val googleHost = "/sys/devices/platform/3c400000.ufs"
            val googleDf = "$googleHost/devfreq/3c400000.ufs"
            kernel.file("$googleHost/uevent", "DRIVER=ufs-google\nOF_COMPATIBLE_0=google,ufshc")
                .file("$googleDf/cur_freq", "400000")
                .file("$googleDf/max_freq", "400000")
                .file("$googleDf/available_frequencies", "200000 400000")
            val io = kernel.io(direct = false)
            val google = Ufs.discover(io).single()
            assertEquals("3c400000.ufs", google.device)
            assertEquals(FreqUnit.KHZ, google.freqUnit)
            assertEquals(400_000L, Ufs.currentClockKhz(google, io.readMany(google.liveClockPaths)))
            assertEquals(400_000L, Ufs.maxClockKhz(google, io.readMany(google.liveClockPaths)))

            // JEDEC compatible + host controller marker fallback under /sys/class/devfreq.
            val jedecHost = "/sys/devices/platform/14700000.ufs"
            val jedecDf = "$jedecHost/devfreq/14700000.ufs"
            kernel.file("$jedecHost/of_node/compatible", "jedec,ufs-4.0\u0000")
                .file("$jedecDf/cur_freq", "300000000")
            kernel.link("/sys/class/devfreq/14700000.ufs", jedecDf)

            val markerHost = "/sys/devices/platform/soc/11270000.ufshci"
            val markerDf = "$markerHost/devfreq/11270000.ufshci"
            kernel.file("$markerHost/clkscale_enable", "1")
                .file("$markerDf/cur_freq", "192000000")
            kernel.link("/sys/class/devfreq/11270000.ufshci", markerDf)

            val hosts = Ufs.discover(io)
            assertEquals(listOf("11270000.ufshci", "14700000.ufs"), hosts.map { it.device })
            assertEquals(192_000L, Ufs.currentClockKhz(hosts[0], io.readMany(hosts[0].liveClockPaths)))
            assertEquals(300_000L, Ufs.currentClockKhz(hosts[1], io.readMany(hosts[1].liveClockPaths)))
        } finally {
            kernel.cleanup()
        }
    }

    private fun FakeKernel.link(path: String, target: String) {
        val link = File(root, path.removePrefix("/"))
        checkNotNull(link.parentFile).mkdirs()
        Files.createSymbolicLink(link.toPath(), File(root, target.removePrefix("/")).toPath())
    }
}
