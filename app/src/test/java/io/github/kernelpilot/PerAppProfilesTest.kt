package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.ProfilesConfig
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.profiles.ProfileApplier
import io.github.kernelpilot.profiles.ProfileControls
import io.github.kernelpilot.ui.screens.saveProfile
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PerAppProfilesTest {
    @Test fun kernelSettingsResolveOnlyTheirHardwareGroup() {
        assertEquals(ProfileControls.THERMAL, ProfileControls.forId(XiaomiThermalProfiles.tunableId))
        assertEquals(ProfileControls.CPU, ProfileControls.forId("cpu.policy0.max"))
        assertEquals(ProfileControls.CPU, ProfileControls.forId("cpu.7.online"))
        assertEquals(ProfileControls.GPU, ProfileControls.forId("gpu.min"))
        assertEquals(ProfileControls.GPU, ProfileControls.forId("mtk.ged.floor"))
    }

    @Test fun oldProfilesKeepTheirAssignmentsWhenRenamedOrCopied() {
        val original = AppJson.decodeFromString<ProfilesConfig>(
            """{"profiles":[{"name":"Gaming","kernel":{"cpu.7.online":"0"},"special":{"refreshRateHz":60.0}}],"assignments":{"game.app":"Gaming"}}""",
        )
        val profile = original.profiles.single()
        val renamed = original.saveProfile(profile.copy(name = "Performance"), profile.name)
        val copy = renamed.saveProfile(profile.copy(name = "Copy"), null)
        assertEquals(mapOf("game.app" to "Performance"), copy.assignments)
        assertEquals(listOf("Performance", "Copy"), copy.profiles.map { it.name })
        assertTrue(copy.profiles.all { it.kernel == mapOf("cpu.7.online" to "0") })
        assertTrue(copy.profiles.all { it.special.refreshRateHz == 60f && it.special.forceRefreshRate })
        assertEquals(copy, copy.saveProfile(profile.copy(name = "Performance"), null))
        assertEquals(copy, AppJson.decodeFromString<ProfilesConfig>(AppJson.encodeToString(ProfilesConfig.serializer(), copy)))
    }

    @Test fun schedulersAreDeduplicatedAndSwitchIndependently() = runTest {
        val first = "/sys/block/sda/queue/scheduler"
        val second = "/sys/block/sdb/queue/scheduler"
        val fixture = FakeKernel().file(first, "[none] mq-deadline kyber").file(second, "none [mq-deadline] kyber")
            .file("/sys/block/loop0/queue/scheduler", "[none]")
        try {
            val write = Regex("""^printf '%s\\n' '(none|mq-deadline|kyber)' > ('[^']+/queue/scheduler')$""")
            val shell = HostShell { script ->
                val match = write.matchEntire(script)
                if (match == null) script else {
                    val (target, path) = match.destructured
                    val choices = listOf("none", "mq-deadline", "kyber").joinToString(" ") { if (it == target) "[$it]" else it }
                    "printf '%s\\n' '$choices' > $path"
                }
            }
            val io = fixture.io(shell)
            Files.createSymbolicLink(io.file("/sys/block/alias").toPath(), io.file("/sys/block/sda").toPath())
            val specs = Block.profileSchedulerSpecs(io)
            assertEquals(listOf("sda", "sdb"), specs.map { it.group })
            val firstId = specs.first().id
            val secondId = specs.last().id
            val repo = TunableRepository(io)
            assertEquals(listOf(secondId), repo.load(specs).filter(Block::hasActiveScheduler).map { it.spec.id })
            val applier = ProfileApplier(repo, shell, { specs })
            assertTrue(applier.apply(AppProfile("A", mapOf(firstId to "mq-deadline", secondId to "kyber"))))
            val firstWrites = shell.log.count { write.matches(it) && it.endsWith("$first'") }
            assertTrue(applier.apply(AppProfile("B", mapOf(firstId to "mq-deadline"))))
            assertEquals(firstWrites, shell.log.count { write.matches(it) && it.endsWith("$first'") })
            assertEquals("none [mq-deadline] kyber", fixture.read(second))
            assertFalse(applier.apply(AppProfile("C", mapOf(firstId to "unavailable"))))
            assertEquals("[none] mq-deadline kyber", fixture.read(first))
            assertFalse(applier.needsRestore)
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun delayedBootKeepsTheAppOverrideUntilTheLastProfileExits() = runTest {
        val selector = XiaomiThermalProfiles.selector
        val fixture = FakeKernel().file(selector, "0")
            .file("/vendor/etc/thermal-map.conf", "[0:thermal-normal.conf] [15:thermal-camera.conf] [18:thermal-tgame.conf]")
            .file("/vendor/etc/thermal-normal.conf", "")
            .file("/vendor/etc/thermal-camera.conf", "")
            .file("/vendor/etc/thermal-tgame.conf", "")
        try {
            val io = fixture.io()
            val repo = TunableRepository(io)
            val spec = requireNotNull(XiaomiThermalProfiles.profileSpec(io))
            val applier = ProfileApplier(repo, io.priv, { listOf(spec) })
            val game = AppProfile("Game", mapOf(spec.id to "18"))
            val camera = AppProfile("Camera", mapOf(spec.id to "15"))
            assertTrue(applier.apply(game))
            var deferred = 0
            val results = mutableListOf<WriteOutcome>()
            suspend fun boot(value: String) = repo.applyAll(listOf(spec to value), includeManual = true,
                onThermalDeferred = { deferred++ }) { _, result -> results += result }

            boot("15")
            assertEquals(1, deferred)
            assertTrue(results.isEmpty())
            assertEquals("18", fixture.read(selector))
            boot("37")
            assertTrue(results.single() is WriteOutcome.Failed)
            assertEquals(1, deferred)
            assertTrue(applier.apply(camera))
            assertTrue(applier.apply(game))
            assertEquals("18", fixture.read(selector))
            applier.restore()
            assertEquals("15", fixture.read(selector))
            assertFalse(applier.needsRestore)

            boot("0")
            assertEquals(WriteOutcome.Applied("0"), results.last())
            assertEquals("0", fixture.read(selector))
            assertTrue(applier.apply(game))
            assertTrue(applier.apply(AppProfile("No override")))
            assertEquals("0", fixture.read(selector))
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun thermalUsesTheMenuWriterAndRestoresAnUnlistedOriginal() = runTest {
        val selector = XiaomiThermalProfiles.selector
        val fixture = FakeKernel()
            .file(selector, "42")
            .file("/vendor/etc/thermal-map.conf", "[0:thermal-normal.conf] [18:thermal-tgame.conf]")
            .file("/vendor/etc/thermal-normal.conf", "")
            .file("/vendor/etc/thermal-tgame.conf", "")
        try {
            var reject = false
            val shell = HostShell { script ->
                if (reject && "printf" in script && "'18'" in script) "exit 1" else script
            }
            val io = fixture.io(shell)
            val spec = requireNotNull(XiaomiThermalProfiles.profileSpec(io))
            val repo = TunableRepository(io)
            val applier = ProfileApplier(repo, shell, { listOf(spec) })
            assertTrue(spec.allowBoot)
            // This original is valid for restoration but the ROM does not offer it as a choice.
            assertFalse(repo.load(listOf(spec)).single().canApplyOnBoot)
            assertTrue(applier.apply(AppProfile("A", mapOf(spec.id to "18"))))
            assertEquals("18", fixture.read(selector))
            assertTrue(applier.apply(AppProfile("B", mapOf(spec.id to "0"))))
            assertEquals("0", fixture.read(selector))
            reject = true
            assertFalse(applier.apply(AppProfile("C", mapOf(spec.id to "18"))))
            assertEquals("42", fixture.read(selector))
            assertFalse(applier.needsRestore)
            io.file(selector).setWritable(false, false)
            assertEquals(Availability.READ_ONLY, repo.load(listOf(spec)).single().availability)
            assertEquals(null, XiaomiThermalProfiles.profileSpec(io))
            assertFalse(applier.apply(AppProfile("D", mapOf(spec.id to "0"))))
            assertEquals("42", fixture.read(selector))
        } finally {
            fixture.cleanup()
        }
    }
}
