package io.github.kernelpilot

import io.github.kernelpilot.boot.bootApplyDelaySeconds
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class EemTest {
    private val kernel = FakeKernel()
    private val big = "/proc/eem/EEM_DET_B"
    private val little = "/proc/eem/EEM_DET_L"
    private val voltage = "$big/eem_cur_volt"
    private val enable = "/proc/eem/eem_en"

    @After fun cleanup() { kernel.cleanup() }

    private fun firmware(platform: String = "mt6833") {
        kernel.file("/proc/device-tree/compatible", "example,board\u0000mediatek,$platform\u0000")
            .handler(enable, FakeKernel.Handler.Fails("unexpected firmware request"))
            .file("/proc/eem/eem_sn_en", "kernel:1, EB:0")
            .handler(voltage, FakeKernel.Handler.Fails("unexpected firmware request"))
        bank(big, "10")
        bank(little, "-10")
    }

    private fun bank(dir: String, value: String) {
        kernel.file("$dir/eem_debug", "[${dir.substringAfter("_DET_")}] enable")
            .file("$dir/eem_status", "bank = 0, feature:0x7, T(33000) - (80000) - (1800000)")
            .file("$dir/eem_offset", value)
    }

    @Test fun discoversSignedFirmwareOffsetsAndDefersDiagnosticsWithoutAnyWrites() = runTest {
        firmware()
        val additional = "/proc/eem/EEM_DET_CCI"
        bank(additional, "-128")
        val shell = kernel.shell()
        val io = kernel.io(shell, direct = false)
        val repo = TunableRepository(io)

        assertTrue(Eem.available(io))
        val items = repo.load(Eem.specs(io))
        val offsets = items.filter { it.spec.path.endsWith("/eem_offset") }.associateBy { it.spec.path }
        assertEquals(mapOf("$big/eem_offset" to "10", "$little/eem_offset" to "-10",
            "$additional/eem_offset" to "-128"), offsets.mapValues { it.value.value })
        assertTrue(offsets.values.all { it.availability == Availability.WRITABLE })
        assertEquals("10", offsets.getValue("$big/eem_offset").display)
        assertTrue(offsets.getValue("$big/eem_offset").canApplyOnBoot)
        assertTrue(offsets.getValue("$additional/eem_offset").canApplyOnBoot)
        assertEquals(Availability.DEFERRED, items.single { it.spec.path == voltage }.availability)
        assertEquals(Availability.READ_ONLY, items.single { it.spec.path == "$big/eem_status" }.availability)
        assertEquals(0, kernel.readsOf(voltage))
        assertEquals(0, kernel.readsOf(enable))
        assertFalse(shell.log.any { "opened=0" in it })
    }

    @Test fun writableModeAloneDoesNotIdentifyTheFirmwareHandler() = runTest {
        firmware(platform = "mt6873")
        val io = kernel.io()
        val path = "$big/eem_offset"
        assertTrue(path in io.writable(listOf(path)))
        assertTrue(Eem.specs(io).single { it.path == path }.readOnly)

        firmware()
        kernel.file("$big/eem_debug", "[B] unsupported")
        val spec = Eem.specs(io).single { it.path == path }
        assertTrue(spec.readOnly)
        assertTrue(TunableRepository(io).apply(spec, "0") is WriteOutcome.Failed)
        assertEquals("10", kernel.read(path))
    }

    @Test fun freshRootAccessCorrectsOldReadOnlyClassificationAndRetainsQuarantine() = runTest {
        firmware()
        val path = "$big/eem_offset"
        var writable = false
        val shell = HostShell(root = false) { script ->
            if (writable) script else script.replace(
                """[ -w "${'$'}f" ]""",
                """[ "${'$'}f" != ${q("${kernel.root}$path")} ] && [ -w "${'$'}f" ]""",
            )
        }
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        assertTrue(Eem.specs(io).single { it.path == path }.readOnly)

        shell.grant()
        val spec = Eem.specs(io).single { it.path == path }
        assertEquals(Availability.READ_ONLY, repo.load(listOf(spec)).single().availability)
        writable = true
        assertEquals(Availability.WRITABLE, repo.load(listOf(spec)).single().availability)

        io.guard.quarantine(listOf(path), "Read timed out")
        assertFalse(Eem.specs(io).any { it.path == path })
        assertTrue(repo.apply(spec, "-10") is WriteOutcome.Failed)
        assertEquals("10", kernel.read(path))
    }

    @Test fun canonicalizesSignedRequestsAndPreservesShellAndWriteErrors() = runTest {
        firmware()
        val path = "$big/eem_offset"
        val file = File(kernel.root, path.removePrefix("/"))
        var redirect: String? = null
        var reject = false
        var invalidReadback = false
        val shell = HostShell { script ->
            if ("opened=0" !in script) return@HostShell script
            val redirected = redirect?.let { script.replace("3>\"${'$'}node\"", "3>${q(it)}") } ?: script
            when {
                reject -> redirected.replace("printf '%s\\n' '9' >&3",
                    "(printf '%s\\n' 'write error: Invalid argument' >&2; exit 7)")
                invalidReadback -> redirected.replace("'9' >&3", "'invalid' >&3")
                else -> redirected
            }
        }
        val io = kernel.io(shell, direct = false)
        val repo = TunableRepository(io)
        val spec = Eem.specs(io).single { it.path == path }

        for (invalid in listOf("-2147483649", "2147483648", "4.0", "0x4", "1\n2")) {
            assertTrue(invalid, repo.apply(spec, invalid) is WriteOutcome.Failed)
        }
        assertFalse(shell.log.any { "opened=0" in it })

        assertEquals(WriteOutcome.Requested("-11", "-11"), repo.apply(spec, "-0011"))
        assertEquals("-11\n", file.readText())
        assertEquals(WriteOutcome.Requested("11", "11"), repo.apply(spec, "+0011"))
        assertEquals("11\n", file.readText())

        redirect = "/dev/null"
        assertEquals(WriteOutcome.Requested("9", "11"), repo.apply(spec, "9"))
        for (offset in listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
            file.writeText(offset.toByte().toString())
            assertEquals(WriteOutcome.Requested(offset.toString(), offset.toByte().toString()),
                repo.apply(spec, offset.toString()))
            assertTrue(shell.log.any { "printf '%s\\n' '$offset' >&3" in it })
        }
        reject = true
        val rejected = repo.apply(spec, "9") as WriteOutcome.Failed
        assertTrue(rejected.reason, "The kernel rejected the EEM offset write" in rejected.reason)
        assertTrue(rejected.reason, "Invalid argument" in rejected.reason)
        assertEquals(7, rejected.exitCode)
        reject = false
        redirect = "${file.path}/unavailable"
        val denied = repo.apply(spec, "9") as WriteOutcome.Failed
        assertTrue(denied.reason, "Could not open the EEM offset for writing" in denied.reason)
        assertTrue(denied.reason, redirect in denied.reason)
        assertNotNull(denied.exitCode)
        redirect = null
        assertEquals("-1", kernel.read(path))

        invalidReadback = true
        assertEquals(WriteOutcome.Requested("9", null), repo.apply(spec, "9"))
        assertEquals(Availability.UNREADABLE, repo.load(listOf(spec)).single().availability)
        shell.revoke()
        assertEquals(WriteOutcome.NoRoot, repo.apply(spec, "9"))
        assertEquals(0, kernel.readsOf(voltage))
    }

    @Test fun bootOnlyResolvesSavedFirmwareOffsetsAfterTheSettlingWindow() = runTest {
        firmware()
        val path = "$big/eem_offset"
        val id = "eem:$big:offset"
        val shell = kernel.shell()
        val io = kernel.io(shell, direct = false)
        assertEquals(0, bootApplyDelaySeconds(0, settlingEem = false))
        assertEquals(30, bootApplyDelaySeconds(0, settlingEem = true))
        assertEquals(60, bootApplyDelaySeconds(60, settlingEem = true))

        assertTrue(Eem.bootSpecs(io, emptySet()).isEmpty())
        assertTrue(shell.log.isEmpty())
        val specs = Eem.bootSpecs(io, setOf(id, "eem:$little:status"))
        val spec = specs.single()
        assertEquals(id, spec.id)
        assertEquals(path, spec.path)
        assertFalse(shell.log.any { "$little/eem_offset" in it })
        assertFalse(shell.log.any { "opened=0" in it })

        val results = mutableListOf<WriteOutcome>()
        TunableRepository(io).applyAll(listOf(spec to "-11"), includeManual = true) { _, out -> results += out }
        assertEquals(listOf<WriteOutcome>(WriteOutcome.Requested("-11", "-11")), results)
        assertEquals("-11", kernel.read(path))
        assertEquals(0, kernel.readsOf(voltage))
        assertEquals(0, kernel.readsOf(enable))
    }
}
