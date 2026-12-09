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
            val min = controls.getValue("min_freq")
            val max = controls.getValue("max_freq")
            val governor = controls.getValue("governor")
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
            assertEquals("$exynos/governor", Ufs.specs(io, hosts).single().path)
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

    private fun FakeKernel.link(path: String, target: String) {
        val link = File(root, path.removePrefix("/"))
        checkNotNull(link.parentFile).mkdirs()
        Files.createSymbolicLink(link.toPath(), File(root, target.removePrefix("/")).toPath())
    }
}
