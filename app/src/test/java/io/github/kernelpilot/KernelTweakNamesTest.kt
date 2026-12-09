package io.github.kernelpilot

import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.ui.components.kernelTweakName
import org.junit.Assert.assertEquals
import org.junit.Test

class KernelTweakNamesTest {
    @Test fun rawNamesKeepTheOriginalSpelling() {
        val queue = TunableSpec("io.sda.q.read_ahead_kb", "/sys/block/sda/queue/read_ahead_kb", "Read ahead KB", ValueKind.KIB)
        val vm = TunableSpec("vm.min_free_kbytes", "/proc/sys/vm/min_free_kbytes", "Min free kbytes", ValueKind.KIB)

        assertEquals("Read ahead KB", queue.kernelTweakName(formatNames = true, sharedPaths = emptySet()))
        assertEquals("read_ahead_kb", queue.kernelTweakName(formatNames = false, sharedPaths = emptySet()))
        assertEquals("min_free_kbytes", vm.kernelTweakName(formatNames = false, sharedPaths = emptySet()))
    }

    @Test fun sharedNodesKeepTheirDistinctControlNames() {
        val path = "/sys/block/zram0/disksize"
        val state = TunableSpec("zram.enabled", path, "zRAM state", ValueKind.BOOL)
        val size = TunableSpec("zram.size", path, "zRAM size", ValueKind.BYTES)

        assertEquals("zRAM state", state.kernelTweakName(formatNames = false, sharedPaths = setOf(path)))
        assertEquals("zRAM size", size.kernelTweakName(formatNames = false, sharedPaths = setOf(path)))
    }
}
