package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Root round trips and wall time to open each large settings section on a device-sized fixture,
 * with direct (non-root) reads disabled as SELinux does for most of these nodes on Android 10+.
 */
class LoadCostTest {
    private val k = FakeKernel()
    @After fun tearDown() { k.cleanup() }

    private fun device() {
        k.file("/sys/devices/system/cpu/possible", "0-7")
        for ((n, cpus) in listOf(0 to "0-2", 3 to "3-6", 7 to "7")) {
            val d = "/sys/devices/system/cpu/cpufreq/policy$n"
            k.file("$d/related_cpus", cpus).file("$d/affected_cpus", cpus).file("$d/cpuinfo_max_freq", "2016000").file("$d/cpuinfo_min_freq", "307200")
                .file("$d/scaling_max_freq", "2016000").file("$d/scaling_min_freq", "307200").file("$d/scaling_available_frequencies", "307200 672000 2016000")
                .file("$d/scaling_governor", "walt").file("$d/scaling_available_governors", "walt performance powersave")
            for (t in listOf("up_rate_limit_us", "down_rate_limit_us", "hispeed_load", "hispeed_freq", "pl", "rtg_boost_freq", "target_load_thresh", "target_load_shift", "boost", "adaptive_low_freq", "adaptive_high_freq"))
                k.file("$d/walt/$t", "100")
            k.file("/sys/devices/system/cpu/cpu${cpus.first()}/core_ctl/min_cpus", "1")
            for (t in listOf("max_cpus", "busy_up_thres", "busy_down_thres", "offline_delay_ms", "task_thres", "enable", "not_preferred", "nr_prev_assist_thresh"))
                k.file("/sys/devices/system/cpu/cpu${cpus.first()}/core_ctl/$t", "2")
        }
        for (c in 0..7) k.file("/sys/devices/system/cpu/cpu$c/online", "1")
        for (dev in listOf("sda", "sdb", "sdc", "sdd", "sde", "sdf", "mmcblk0", "dm-0", "dm-1", "dm-2")) {
            val q = "/sys/block/$dev/queue"
            k.file("$q/scheduler", "[mq-deadline] kyber bfq none")
            for (n in listOf("add_random", "iostats", "nomerges", "nr_requests", "read_ahead_kb", "rotational", "rq_affinity", "max_sectors_kb", "io_poll", "wbt_lat_usec"))
                k.file("$q/$n", "1")
            for (n in listOf("fifo_batch", "front_merges", "read_expire", "write_expire", "writes_starved")) k.file("$q/iosched/$n", "16")
        }
        for (i in 0 until 45) k.file("/proc/sys/vm/node_$i", "$i")
        for (i in 0 until 40) k.file("/proc/sys/kernel/sched_node_$i", "$i")
        for (i in 0 until 30) k.file("/proc/sys/kernel/other_$i", "$i")
        k.file("/sys/block/zram0/disksize", "4294967296").file("/sys/block/zram0/comp_algorithm", "lzo [lz4] zstd")
            .file("/proc/swaps", "Filename Type Size Used Priority\n/dev/block/zram0 partition 4194300 0 32767")
    }

    private suspend fun measure(name: String, block: suspend (io: KernelIo) -> Int): Int {
        val shell = HostShell()
        val io = KernelIo(shell, k.root.absolutePath, directReads = false)
        val t0 = System.nanoTime()
        val items = io.batch { block(io) } // as TunablesViewModel does: discovery and values share one batch
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("LOADCOST $name: ${shell.log.size} root commands, $items items, $ms ms")
        return shell.log.size
    }

    @Test fun sectionsCost() = runTest {
        device()
        measure("memory") { io -> TunableRepository(io).load(Memory.specs(io)).size }
        measure("scheduler") { io -> TunableRepository(io).load(Sched.specs(io)).size }
        measure("io-tab") { io -> TunableRepository(io).load(Block.devices(io).map(Block::schedulerSpec)).size }
        measure("io-device") { io -> TunableRepository(io).load(Block.queueSpecs(io, "sda") + Block.ioschedSpecs(io, "sda")).size }
        measure("cpu") { io -> TunableRepository(io).load(Cpu.topology(io).clusters.flatMap(Cpu::freqSpecs)).size }
        measure("governor") { io -> val t = Cpu.topology(io); TunableRepository(io).load(Cpu.governorSpecs(io, t.clusters[0])).size }
        measure("core-control") { io -> val t = Cpu.topology(io); TunableRepository(io).load(Cpu.hotplugSpecs(io, t) + Cpu.coreCtlSpecs(io, t)).size }
        // Reopening a visited section: discovery is cached, only values (and writability) are re-read.
        val io0 = KernelIo(HostShell(), k.root.absolutePath, directReads = false)
        val specs = io0.batch { Memory.specs(io0) }
        measure("memory-reopen") { io -> TunableRepository(io).load(specs).size }
    }

    /** Upper bounds, so a regression back to per-node or per-directory round trips fails. */
    @Test fun sectionsStayBatched() = runTest {
        device()
        assertTrue(measure("memory") { io -> TunableRepository(io).load(Memory.specs(io)).size } <= 2)
        assertTrue(measure("scheduler") { io -> TunableRepository(io).load(Sched.specs(io)).size } <= 1)
        assertTrue(measure("io-tab") { io -> TunableRepository(io).load(Block.devices(io).map(Block::schedulerSpec)).size } <= 1)
        val discovery = k.io()
        val memory = discovery.batch { Memory.specs(discovery) }
        assertTrue(measure("memory-reopen") { io -> TunableRepository(io).load(memory).size } <= 1)
        assertTrue(measure("io-device") { io -> TunableRepository(io).load(Block.queueSpecs(io, "sda") + Block.ioschedSpecs(io, "sda")).size } <= 3)
        assertTrue(measure("governor") { io -> val t = Cpu.topology(io); TunableRepository(io).load(Cpu.governorSpecs(io, t.clusters[0])).size } <= 4)
        assertTrue(measure("core-control") { io -> val t = Cpu.topology(io); TunableRepository(io).load(Cpu.hotplugSpecs(io, t) + Cpu.coreCtlSpecs(io, t)).size } <= 4)
    }
}
