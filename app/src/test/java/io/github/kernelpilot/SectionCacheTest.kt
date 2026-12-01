package io.github.kernelpilot

import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.ui.SectionCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SectionCacheTest {
    @Test fun oldSectionMetadataIsIgnoredWhileUnchangedSectionsStayWarm() = runBlocking {
        val directory = Files.createTempDirectory("kp-section-revision").toFile()
        val file = File(directory, "sections.json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val walt = TunableSpec("sched:vendor_boost", "/proc/sys/walt/vendor_boost",
                "Vendor boost", ValueKind.TEXT, deferred = true)
            val memory = TunableSpec("vm.swappiness", "/proc/sys/vm/swappiness", "Swappiness", ValueKind.INT)
            val eem = TunableSpec("eem:/proc/eem/EEM_DET_L:offset", "/proc/eem/EEM_DET_L/eem_offset",
                "Reported offset code", ValueKind.INT, readOnly = true)
            val ppm = TunableSpec("mtk.ppm.enabled", "/proc/ppm/enabled", "Power Policy Manager", ValueKind.BOOL)
            val capturedAt = System.currentTimeMillis()
            file.writeText("""
                {
                  "root:sched": {"identity":"kernel","specs":[${Json.encodeToString(walt)}],"restorable":true,"capturedAt":$capturedAt,"revision":2},
                  "root:misc": {"identity":"kernel","specs":[${Json.encodeToString(eem)}],"restorable":true,"capturedAt":$capturedAt,"revision":3},
                  "root:gpu": {"identity":"kernel","specs":[${Json.encodeToString(ppm)}],"restorable":true,"capturedAt":$capturedAt,"revision":3},
                  "root:provider:gpu": {"identity":"kernel","provider":"old-gpu","restorable":false,"capturedAt":$capturedAt},
                  "root:mem": {"identity":"kernel","specs":[${Json.encodeToString(memory)}],"restorable":true,"capturedAt":$capturedAt,"revision":2},
                  "root:ppm": {"identity":"kernel","specs":[${Json.encodeToString(ppm)}],"restorable":true,"capturedAt":$capturedAt}
                }
            """.trimIndent())
            val cache = SectionCache(file, scope) { "kernel" }
            for (key in listOf("sched", "misc", "gpu", "mem")) {
                assertNull(cache.restore(key, true, "kernel", true))
                assertEquals(emptyList<Tunable>(), cache.preview(key, rooted = true))
            }
            assertEquals(listOf(ppm), cache.restore("ppm", true, "kernel", false))
            assertEquals(setOf("ppm"), cache.searchable(rooted = true).keys)
            assertEquals("rediscovered-gpu", cache.provider("gpu", true, String.serializer()) { "rediscovered-gpu" })
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun processRestartRestoresMetadataWithoutRestoringValuesOrRoot() = runBlocking {
        val directory = Files.createTempDirectory("kp-sections").toFile()
        val file = File(directory, "sections.json")
        val writer = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reader = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val identity = "one kernel, one module signature"
            val spec = TunableSpec("vm.swappiness", "/proc/sys/vm/swappiness", "Swappiness", ValueKind.INT,
                range = 0L..200L)
            val value = "never-persist-this-live-value"
            val live = Tunable(spec, value, value, emptyList(), Availability.WRITABLE)
            val cache = SectionCache(file, writer) { identity }
            cache.put("mem", SectionCache.Entry(listOf(spec), emptyMap(), listOf(live), 0, rooted = true,
                identity = identity), cache.generation, discovered = true)
            withTimeout(5_000) { while (!file.isFile || file.length() == 0L) delay(20) }

            val reopened = SectionCache(file, reader) { identity }
            val preview = reopened.preview("mem", rooted = true).single()
            assertEquals(Availability.REFRESHING, preview.availability)
            assertNull(preview.value)
            assertEquals(0L..200L, reopened.restore("mem", true, identity, false)?.single()?.range)
            assertFalse(file.readText().contains(value))
            assertEquals(emptyList<Tunable>(), reopened.preview("mem", rooted = false))
            assertEquals(emptyList<Tunable>(), SectionCache(file, reader) { "different modules" }.preview("mem", true))
        } finally {
            writer.cancel()
            reader.cancel()
            directory.deleteRecursively()
        }
    }
}
