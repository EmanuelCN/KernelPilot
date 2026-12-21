package io.github.kernelpilot

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.BackupDocument
import io.github.kernelpilot.data.BootConfig
import io.github.kernelpilot.data.CustomTunable
import io.github.kernelpilot.data.CustomTunables
import io.github.kernelpilot.data.GovernorProfiles
import io.github.kernelpilot.data.InvalidBackup
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.data.KernelSourceConfig
import io.github.kernelpilot.data.ProfilesConfig
import io.github.kernelpilot.data.PropConfig
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.data.ScriptTileConfig
import io.github.kernelpilot.data.ScriptTileIcon
import io.github.kernelpilot.data.SavedProp
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.data.decodePreference
import io.github.kernelpilot.data.pendingBootAlert
import io.github.kernelpilot.data.portablePreferences
import io.github.kernelpilot.data.setBootSwitch
import io.github.kernelpilot.data.preferenceTag
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.ValueKind
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupTest {
    @Test fun bootAlertOnlyFollowsAnActualRestoreDisable() {
        val prefs = mutablePreferencesOf()
        prefs.setBootSwitch(false, restoring = false)
        assertNull(prefs.pendingBootAlert())
        prefs.setBootSwitch(false, restoring = true)
        assertNull(prefs.pendingBootAlert())
        prefs.setBootSwitch(true, restoring = false)
        prefs.setBootSwitch(false, restoring = true)
        assertEquals("", prefs.pendingBootAlert())
        prefs[Settings.bootAlertPending.key] = false
        prefs.setBootSwitch(false, restoring = true)
        assertNull(prefs.pendingBootAlert())
        prefs.setBootSwitch(true, restoring = true)
        prefs.setBootSwitch(false, restoring = true)
        assertEquals("", prefs.pendingBootAlert())
        prefs.setBootSwitch(true, restoring = false)
        assertNull(prefs.pendingBootAlert())
    }

    @Test fun acknowledgingBootProtectionKeepsTheGuardLatched() {
        val prefs = mutablePreferencesOf(
            Settings.bootEnabled.key to false, Settings.bootDisabledReason.key to "Two restarts",
            Settings.bootStrikes.key to 2,
        )
        assertEquals("Two restarts", prefs.pendingBootAlert())
        prefs[Settings.bootAlertPending.key] = false
        assertNull(prefs.pendingBootAlert())
        assertEquals("Two restarts", prefs[Settings.bootDisabledReason.key])
        assertEquals(2, prefs[Settings.bootStrikes.key])
        assertFalse(prefs[Settings.bootEnabled.key]!!)
        prefs.setBootSwitch(true, restoring = false)
        assertEquals("", prefs[Settings.bootDisabledReason.key])
        assertEquals(0, prefs[Settings.bootStrikes.key])
    }

    @Test fun archiveRoundTripsEveryConfigurationGroupAndPreferenceType() {
        val prefs = portablePreferences.associate {
            it.key.name to "${preferenceTag(it.default)}:${it.default}"
        } + mapOf("theme" to "s:dark", "perfmon_opacity" to "f:0.25", "proc_sample" to "l:5000",
            "recording_overlay_fps_only" to "b:true", "boot_delay_sec" to "i:120")
        val governors = GovernorProfiles(mapOf("Balanced" to mapOf("cpu.policy0.gov" to "schedutil")))
        val profile = AppProfile("Game", mapOf("cpu.policy0.gov" to "performance",
            "block.sda.scheduler" to "mq-deadline", "thermal.profile" to "2"),
            SpecialParams(orientation = 1, refreshRateHz = 59.94f, forceRefreshRate = false))
        val profileConfig = ProfilesConfig(listOf(profile), mapOf("com.example.absent" to "Game"))
        val custom = CustomTunables(listOf(CustomTunable("/proc/sys/vm/swappiness", "Swap", "40")))
        val boot = BootConfig(mapOf("cpu.policy0.max" to "1800000"))
        val props = PropConfig(mapOf("debug.example" to SavedProp("", false), "persist.example" to SavedProp("true", true)))
        val tiles = QuickTiles(QuickTiles.slots.associateWith { slot ->
            ScriptTileConfig("game.sh", "Profile ${slot + 1}", ScriptTileIcon.entries[slot % ScriptTileIcon.entries.size])
        })
        val source = KernelSourceConfig(KernelSource("Fixture", "r4", "https://example.org/kernel.zip"),
            configUrl = "https://example.org/config.json")
        val storeJson = JsonObject(mapOf(
            "boot" to AppJson.encodeToJsonElement(BootConfig.serializer(), boot),
            "custom" to AppJson.encodeToJsonElement(CustomTunables.serializer(), custom),
            "profiles" to AppJson.encodeToJsonElement(ProfilesConfig.serializer(), profileConfig),
            "props" to AppJson.encodeToJsonElement(PropConfig.serializer(), props),
            "governor_profiles" to AppJson.encodeToJsonElement(GovernorProfiles.serializer(), governors),
            "tiles" to AppJson.encodeToJsonElement(QuickTiles.serializer(), tiles),
            "kernel_source" to AppJson.encodeToJsonElement(KernelSourceConfig.serializer(), source),
        ))

        val document = BackupDocument.read(BackupDocument.encode(prefs, storeJson).inputStream())
        assertEquals(3, document.version)
        assertEquals(prefs, document.prefs!!.mapValues { it.value.jsonPrimitive.content })
        assertTrue(portablePreferences.all { decodePreference(it, prefs.getValue(it.key.name)) != null })
        assertFalse("boot_alert_pending" in prefs)
        assertFalse("boot_in_progress" in prefs)
        assertFalse("boot_strikes" in prefs)
        assertFalse("monitor_battery_exemption" in prefs)
        val stores = document.stores!!
        assertEquals(boot, AppJson.decodeFromJsonElement(BootConfig.serializer(), stores.getValue("boot")))
        assertEquals(custom, AppJson.decodeFromJsonElement(CustomTunables.serializer(), stores.getValue("custom")))
        assertEquals(profileConfig, AppJson.decodeFromJsonElement(ProfilesConfig.serializer(), stores.getValue("profiles")))
        assertEquals(props, AppJson.decodeFromJsonElement(PropConfig.serializer(), stores.getValue("props")))
        assertEquals(governors, AppJson.decodeFromJsonElement(GovernorProfiles.serializer(), stores.getValue("governor_profiles")))
        assertEquals(tiles, AppJson.decodeFromJsonElement(QuickTiles.serializer(), stores.getValue("tiles")))
        assertEquals(source, AppJson.decodeFromJsonElement(KernelSourceConfig.serializer(), stores.getValue("kernel_source")))
    }

    @Test fun installedLegacyAssignmentsKeepTheirComponentSlotsAndReviewState() {
        val migrated = AppJson.decodeFromString(QuickTiles.serializer(),
            """{"scripts":["game.sh",null,"game.sh"],"pending":[2]}""").migrated()
        assertEquals(mapOf(
            0 to ScriptTileConfig("game.sh", "game"),
            2 to ScriptTileConfig("game.sh", "game", reviewRequired = true),
        ), migrated.configured)
        assertTrue(migrated.scripts.isEmpty())
        assertTrue(migrated.pending.isEmpty())
        assertEquals(migrated, migrated.migrated())
    }

    @Test fun scriptTileActionsAndBootStateSurviveLocalStorage() {
        val single = AppJson.decodeFromString(ScriptTileConfig.serializer(),
            """{"script":"game.sh","name":"Game"}""")
        val toggle = single.copy(offScript = "normal.sh")
        val saved = QuickTiles(mapOf(0 to single, 1 to toggle),
            bootScripts = setOf("game.sh"), activeToggles = setOf(1), toggleBootSession = "42")
        val restored = AppJson.decodeFromString(QuickTiles.serializer(),
            AppJson.encodeToString(QuickTiles.serializer(), saved))
        assertEquals(saved, restored)
        assertEquals("game.sh", single.scriptFor(false))
        assertEquals("game.sh", toggle.scriptFor(false))
        assertEquals("normal.sh", toggle.scriptFor(true))
        assertEquals(setOf(1), restored.activeIn("42"))
        assertTrue(restored.activeIn("43").isEmpty())
    }

    @Test fun legacyArchiveKeepsValidSiblingsAndUsesTypedPreferences() {
        val doc = BackupDocument.parse("""{"version":1,"prefs":{"theme":"s:dark","live_monitor_tab":"i:6"},"stores":[]}""")
        assertEquals(1, doc.version)
        assertEquals("dark", decodePreference(Settings.theme, doc.prefs!!.getValue("theme").jsonPrimitive.content))
        assertEquals(6, decodePreference(Settings.liveMonitorStartTab, "i:6"))
        assertTrue(doc.stores!!.containsKey(""))
        assertNull(decodePreference(Settings.bootEnabled, "s:true"))
        assertNull(decodePreference(Settings.refreshMs, "i:1000"))
        assertNull(decodePreference(Settings.refreshMs, "l:0"))
        assertNull(decodePreference(Settings.recordingOpacity, "f:NaN"))
    }

    @Test fun invalidArchivesAreRejectedBeforeConfigurationIsRead() {
        for (text in listOf(
            "{", "[]", """{"version":4,"prefs":{}}""", """{"version":"2","prefs":{}}""",
            """{"version":2,"prefs":null}""",
            """{"version":2,"prefs":{},"unknown":""" + "[".repeat(40) + "]".repeat(40) + "}",
        )) assertThrows(InvalidBackup::class.java) { BackupDocument.parse(text) }
        assertThrows(InvalidBackup::class.java) { BackupDocument.read(byteArrayOf(0xC0.toByte()).inputStream()) }
        assertThrows(InvalidBackup::class.java) { BackupDocument.read(ByteArray(BackupDocument.LIMIT + 1).inputStream()) }
    }

    @Test fun portableReplayChecksCurrentCapabilitiesAndNeverWritesMissingOrUnsupportedNodes() = runTest {
        val available = "/sys/devices/system/cpu/cpufreq/policy0/scaling_available_governors"
        val governor = available.replace("available_governors", "governor")
        val missing = governor.replace("policy0", "policy4")
        val kernel = FakeKernel().file(governor, "schedutil").file(available, "schedutil performance")
        try {
            val shell = kernel.shell()
            val repo = TunableRepository(kernel.io(shell))
            val spec = TunableSpec("cpu.policy0.gov", governor, "Governor", ValueKind.CHOICE, choicesPath = available)
            val absent = spec.copy(id = "cpu.policy4.gov", path = missing)
            val (live, unavailable) = repo.load(listOf(spec, absent))
            assertEquals(Validation.Ok, repo.validatePortable(live, "performance"))
            assertTrue(repo.validatePortable(live, "powersave") is Validation.Invalid)
            assertTrue(repo.validatePortable(unavailable, "performance") is Validation.Invalid)
            kernel.file(available, "schedutil powersave")
            repo.applyAll(listOf(spec to "performance", absent to "performance"), portableIds = setOf(spec.id, absent.id))
            assertEquals("schedutil", kernel.read(governor))
            assertFalse(kernel.root.resolve(missing.removePrefix("/")).exists())
            shell.revoke()
            assertEquals(Availability.NEEDS_ROOT, repo.load(listOf(spec)).single().availability)
            assertTrue(repo.validatePortable(repo.load(listOf(spec)).single(), "powersave") is Validation.Invalid)
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun failedRestoreKeepsThePreviousStateAndDoesNotPublishChanges() = runTest {
        val root = Files.createTempDirectory("restore-store").toFile()
        try {
            val folder = root.resolve("config").apply { mkdir() }
            val file = folder.resolve("boot.json")
            val original = BootConfig(mapOf("cpu.policy0.gov" to "schedutil"))
            val store = JsonStore(file, BootConfig.serializer(), BootConfig())
            store.restore { original }
            assertTrue(folder.renameTo(root.resolve(" saved")))
            folder.writeText("a file blocks writes to this path")
            val incoming = BootConfig(mapOf("cpu.policy0.gov" to "performance"))
            assertTrue(runCatching { store.restore { incoming } }.isFailure)
            assertEquals(original, store.state.value)
            assertEquals(original, JsonStore(root.resolve(" saved/boot.json"), BootConfig.serializer(), BootConfig()).value)
        } finally {
            root.deleteRecursively()
        }
    }
}
