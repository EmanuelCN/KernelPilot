package io.github.kernelpilot

import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.ui.SectionCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
                  "root:sched": {"identity":"kernel","specs":[${Json.encodeToString(walt)}],"restorable":true,"capturedAt":$capturedAt,"revision":4},
                  "root:misc": {"identity":"kernel","specs":[${Json.encodeToString(eem)}],"restorable":true,"capturedAt":$capturedAt,"revision":3},
                  "root:gpu": {"identity":"kernel","specs":[${Json.encodeToString(ppm)}],"restorable":true,"capturedAt":$capturedAt,"revision":3},
                  "root:provider:gpu-v2": {"identity":"kernel","provider":"no-opp-log","restorable":false,"capturedAt":$capturedAt,"revision":6},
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
            assertEquals(setOf("ppm"), cache.searchableSnapshots(rooted = true, identity = "kernel").keys)
            assertEquals("rediscovered-gpu", cache.provider("gpu", true, String.serializer()) { "rediscovered-gpu" })
            assertEquals("with-load", cache.provider("gpu-v2", true, String.serializer()) { "with-load" })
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

    @Test fun liveValuesStayWarmAndTakePrecedenceOverSpeculativeRows() = runBlocking {
        val directory = Files.createTempDirectory("kp-section-prefetch").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = SectionCache(File(directory, "sections.json"), scope) { "kernel" }
            val key = "iotun_sda"
            val spec = TunableSpec("io.sda.q.nr_requests", "/sys/block/sda/queue/nr_requests", "Requests", ValueKind.INT)
            val live = Tunable(spec, "128", "128", emptyList(), Availability.WRITABLE)
            val preview = live.copy(raw = "64", value = "64", availability = Availability.REFRESHING)
            cache.prefetch(key, true, { true }) { listOf(preview) }
            assertEquals(listOf(preview), cache.prefetched(key, true))
            assertNull(cache.prefetched(key, false))
            assertNull(cache[key])

            val entry = SectionCache.Entry(listOf(spec), emptyMap(), listOf(live), -60_000L,
                rooted = true, identity = "kernel")
            cache.put(key, entry, cache.generation)
            assertNull(cache.prefetched(key, true))
            cache.prefetch(key, true, { true }) { error("A warm section should skip preload") }
            assertSame(entry, cache[key])

            cache.expire(key)
            assertSame(entry.items, cache[key]?.items)
            assertEquals(-SectionCache.MAX_AGE_MS, cache[key]?.checkedAt)
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun dependentSpecsRestoreOnlyWithReadableMatchingDependencies() = runBlocking {
        val directory = Files.createTempDirectory("kp-section-deps").toFile()
        val file = File(directory, "sections.json")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val key = "iotun_sda"
            val path = "/sys/block/sda/queue/scheduler"
            val deps = mapOf(path to "none [mq-deadline]")
            val spec = TunableSpec("io.sda.iosched.mq-deadline.writes_starved",
                "/sys/block/sda/queue/iosched/writes_starved", "Writes starved", ValueKind.INT)
            val cache = SectionCache(file, scope) { "kernel" }
            cache.put(key, SectionCache.Entry(listOf(spec), deps, emptyList(), 0, rooted = true, identity = "kernel"),
                cache.generation, discovered = true)
            withTimeout(5_000) { while (!file.isFile || file.length() == 0L) delay(20) }

            val reopened = SectionCache(file, scope) { "kernel" }
            assertEquals(listOf(spec), reopened.restore(key, true, "kernel", false, deps))
            assertNull(reopened.restore(key, true, "kernel", false))
            assertNull(reopened.restore(key, true, "kernel", false, mapOf(path to "[none] mq-deadline")))
            assertNull(reopened.restore(key, true, "kernel", false, mapOf(path to null)))
            assertFalse(file.readText().contains(deps.getValue(path)))
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun obsoletePreloadCannotPublishAfterCacheClear() = runBlocking {
        val directory = Files.createTempDirectory("kp-section-stale-prefetch").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cache = SectionCache(File(directory, "sections.json"), scope) { "kernel" }
            val spec = TunableSpec("vm.swappiness", "/proc/sys/vm/swappiness", "Swappiness", ValueKind.INT)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val job = async {
                cache.prefetch("mem", true, { true }) {
                    started.complete(Unit)
                    finish.await()
                    listOf(Tunable(spec, "60", "60", emptyList(), Availability.REFRESHING))
                }
            }
            started.await()
            cache.clear()
            finish.complete(Unit)
            job.await()
            assertNull(cache.prefetched("mem", true))
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }


    @Test fun profileControlCacheStaysOutOfAppSearch() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val directory = Files.createTempDirectory("kp-profile-sections").toFile()
        try {
            val cache = SectionCache(File(directory, "sections.json"), scope) { "kernel" }
            val spec = TunableSpec("cpu.policy0.max", "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq",
                "Maximum CPU frequency", ValueKind.FREQ)
            val item = Tunable(spec, "2016000", "2016000", emptyList(), Availability.WRITABLE)
            val entry = SectionCache.Entry(listOf(spec), emptyMap(), listOf(item), 0,
                rooted = true, identity = "kernel")
            cache.put("profile:kernel", entry, cache.generation)
            assertSame(entry, cache["profile:kernel"])
            assertNull(cache.searchableLive("profile:kernel", rooted = true, identity = "kernel"))
            assertEquals(emptyMap<String, List<TunableSpec>>(), cache.searchableSnapshots(rooted = true, identity = "kernel"))
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test fun searchMetadataChangesOnlyWhenAvailabilityOrDependenciesChange() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val directory = Files.createTempDirectory("kp-search-sections").toFile()
        try {
            val cache = SectionCache(File(directory, "sections.json"), scope) { "kernel" }
            val spec = TunableSpec("vm.swappiness", "/proc/sys/vm/swappiness", "Swappiness", ValueKind.INT)
            val item = Tunable(spec, "60", "60", emptyList(), Availability.WRITABLE)
            val entry = SectionCache.Entry(listOf(spec), emptyMap(), listOf(item), 0, rooted = true, identity = "kernel")
            cache.put("mem", entry, cache.generation)
            val first = cache.searchChanges.value.getValue("mem")
            assertEquals(listOf(spec), cache.searchableLive("mem", rooted = true, identity = "kernel"))
            assertNull(cache.searchableLive("mem", rooted = false, identity = "kernel"))
            cache.put("mem", entry.copy(items = listOf(item.copy(raw = "50", value = "50"))), cache.generation)
            assertEquals(first, cache.searchChanges.value.getValue("mem"))
            cache.put("mem", entry.copy(items = listOf(item.copy(raw = null, availability = Availability.UNREADABLE))), cache.generation)
            assertEquals(emptyList<TunableSpec>(), cache.searchableLive("mem", rooted = true, identity = "kernel"))
            val unavailable = cache.searchChanges.value.getValue("mem")
            assertTrue(unavailable.revision > first.revision)
            cache.invalidateSearch("mem")
            val invalidated = cache.searchChanges.value.getValue("mem")
            assertTrue(invalidated.invalidated && invalidated.revision > unavailable.revision)
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

}
