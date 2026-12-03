package io.github.kernelpilot

import android.content.Context
import android.content.ContextWrapper
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.BackupDocument
import io.github.kernelpilot.data.RestoreStatus
import io.github.kernelpilot.data.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/** Real Android DataStore and configuration files, isolated from the installed app's data. */
internal fun exerciseSettingsBackup(context: Context) = runBlocking {
    val directory = File(context.cacheDir, "settings-backup-test-${UUID.randomUUID()}")
    fun target(name: String): AppGraph = AppGraph(object : ContextWrapper(context) {
        private val folder = File(directory, name)
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = File(folder, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(folder, "cache").apply { mkdirs() }
    })
    val source = target("source")
    val destination = target("destination")
    try {
        check(!source.priv.isRoot && !destination.priv.isRoot)
        val legacy = """
            {
              "version": 1,
              "prefs": {
                "theme": "s:dark",
                "perfmon_opacity": "f:0.35",
                "perfmon_x": "i:50",
                "recording_overlay_fps_only": "b:true",
                "monitor_sensors_compact": "b:true",
                "battery_period": "s:WEEK",
                "boot_enabled": "b:false",
                "boot_delay_sec": "i:60",
                "boot_strikes": "i:900",
                "refresh_ms": "i:1000"
              },
              "stores": {
                "boot": {"values":{"cpu.policy0.max":"1800000"}},
                "profiles": {
                  "profiles":[{"name":"Fixture","kernel":{
                    "cpu.policy0.gov":"performance","io.sda.scheduler":"mq-deadline","xiaomi.thermal.profile":"2"
                  },"special":{"density":0}}],
                  "assignments":{"invalid.test.kernelpilot.missing":"Fixture"}
                },
                "custom":{"items":[{"path":"/sys/kernel/kernelpilot_missing","label":"Fixture value","savedValue":"17"}]},
                "props":{"props":{"persist.kernelpilot.fixture":{"value":"test","onBoot":true}}},
                "governor_profiles":{"profiles":{"Fixture":{"cpu.policy0.gov":"schedutil"}}},
                "tiles":{"scripts":["kernelpilot-test-missing.sh",null,null]},
                "kernel_source":{"kernel":{"name":"Fixture","version":"r2","url":"https://example.org/kernel.zip"}}
              }
            }
        """.trimIndent()
        val imported = source.settingsBackup.restore(legacy.byteInputStream())
        check(imported.invalid == null)
        check(imported.entries.any { it.status == RestoreStatus.FAILED && it.name == "refresh_ms" })
        check(imported.entries.any { it.status == RestoreStatus.PERMISSION && it.name.startsWith("Apply on boot") })
        check(imported.entries.any {
            it.status == RestoreStatus.UNAVAILABLE && it.name == "invalid.test.kernelpilot.missing"
        })
        check(source.settings.get(Settings.theme) == "dark")
        check(source.settings.get(Settings.bootStrikes) == 0)
        check(source.boot.value.values.isEmpty())
        check(source.profiles.value.profiles.single().reviewRequired)
        check(source.profiles.value.profiles.single().kernel.size == 3)
        check(source.profiles.value.profiles.single().special.density == 0)
        check(source.custom.value.items.single().savedValue == "17")
        check(source.props.value.props.isEmpty() && source.props.value.pending.size == 1)
        check(source.tiles.value.configured.getValue(0).let { it.script == "kernelpilot-test-missing.sh" && it.reviewRequired })
        check(source.kernelSource.value.kernel?.name == "Fixture" && source.governorProfiles.value.profiles.size == 1)

        source.settings.selectAccent(Accent.GRAPHITE)
        check(!source.settings.get(Settings.dynamicColor))
        source.settings.setDynamicColor(true)
        check(source.settings.get(Settings.accentColor) == Accent.GRAPHITE.id)
        val archive = ByteArrayOutputStream().also { source.settingsBackup.export(it) }.toByteArray()
        val document = BackupDocument.read(archive.inputStream())
        check(document.version == 3 && document.stores?.size == 7)
        val restored = destination.settingsBackup.restore(archive.inputStream())
        check(restored.invalid == null && restored.entries.none { it.status == RestoreStatus.FAILED })
        check(destination.settings.export() == source.settings.export())
        check(destination.settings.get(Settings.dynamicColor))
        check(destination.settings.get(Settings.accentColor) == Accent.GRAPHITE.id)
        check(destination.boot.value == source.boot.value)
        check(destination.custom.value == source.custom.value)
        check(destination.profiles.value == source.profiles.value)
        check(destination.props.value == source.props.value)
        check(destination.governorProfiles.value == source.governorProfiles.value)
        check(destination.tiles.value == source.tiles.value)
        check(destination.kernelSource.value == source.kernelSource.value)

        val memory = destination.settings.export()
        val malformed = destination.settingsBackup.restore("""{"version":99,"prefs":{"theme":"s:light"}}""".byteInputStream())
        check(malformed.invalid != null && destination.settings.export() == memory)
    } finally {
        source.scope.cancel()
        destination.scope.cancel()
        directory.deleteRecursively()
    }
}
