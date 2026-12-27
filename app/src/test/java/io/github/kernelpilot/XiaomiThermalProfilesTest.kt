package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.BootConfig
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Misc
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.profiles.ProfileApplier
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class XiaomiThermalProfilesTest {
    @Test fun legacyBoardMapAndModernEncryptedMapUseDifferentProfileIds() = runTest {
        val legacy = FakeKernel()
        val modern = FakeKernel()
        try {
            legacy.file(XiaomiThermalProfiles.selector, "0")
                .file("/vendor/etc/thermal-engine-map.conf", "[10:thermal-engine-nolimits.conf]")
                .file("/vendor/etc/thermal-engine-map-lmi.conf",
                    "[0:thermal-engine-normal.conf] [10:thermal-engine-nolimits.conf] [12:thermal-engine-camera.conf] [13:thermal-engine-class0.conf]")
                .file("/vendor/etc/thermal-engine-normal.conf", "")
                .file("/vendor/etc/thermal-engine-nolimits.conf", "")
                .file("/vendor/etc/thermal-engine-class0.conf", "")
            val legacyIo = legacy.io()
            val legacySpec = XiaomiThermalProfiles.spec(legacyIo, "lmi")!!
            assertEquals("Thermal profiles", legacySpec.group)
            assertEquals(listOf("0", "10", "13"), legacySpec.staticChoices)
            assertEquals("No Limits (Dynamic)", legacySpec.valueLabels["10"])
            assertEquals("Gaming (Class 0)", legacySpec.valueLabels["13"])
            val repo = TunableRepository(legacyIo)
            assertTrue(repo.apply(legacySpec, "12") is WriteOutcome.Failed)
            assertEquals("0", legacyIo.read(XiaomiThermalProfiles.selector))
            assertTrue(repo.apply(legacySpec, "10") is WriteOutcome.Applied)
            assertEquals("10", legacyIo.read(XiaomiThermalProfiles.selector))

            modern.file(XiaomiThermalProfiles.selector, "0")
                .file("/odm/etc/thermal-normal.conf", "")
                .file("/odm/etc/thermal-navigation.conf", "")
                .file("/odm/etc/thermal-mgame.conf", "")
                .file("/vendor/etc/thermal-map.conf", "")
            val modernIo = modern.io(direct = false)
            modernIo.file("/vendor/etc/thermal-map.conf").writeBytes(encrypt(
                "[0:thermal-normal.conf]\n[10:thermal-navigation.conf]\n[19:thermal-mgame.conf]\n[100:thermal-normal-unfold.conf]",
                "thermalopenssl.h".toByteArray(),
            ))
            val modernSpec = Misc.specs(modernIo, kernelAtLeast518 = true)
                .single { it.id == "misc.xiaomi_thermal_profile" }
            assertEquals(listOf("0", "10", "19"), modernSpec.staticChoices)
            assertEquals("Navigation", modernSpec.valueLabels["10"])
            assertEquals("Gaming (MGame)", modernSpec.valueLabels["19"])
        } finally {
            legacy.cleanup()
            modern.cleanup()
        }
    }

    @Test fun alternateEncryptedMapFormatIsSupported() {
        val raw = encrypt("[15:thermal-camera.conf]", "6bc1bee22e409f96e93d7e117393172a".hexToByteArray())
        assertEquals(mapOf(15 to "thermal-camera.conf"), XiaomiThermalProfiles.decodeMap(raw))
    }

    @Test fun kernelSelectorRemainsEditableWithoutAUserspaceProfileMap() = runTest {
        val fixture = FakeKernel()
        try {
            val io = fixture.io(direct = false)
            assertNull(XiaomiThermalProfiles.spec(io, "rothko"))
            fixture.file(XiaomiThermalProfiles.selector, "invalid")
            assertNull(XiaomiThermalProfiles.spec(io, "rothko"))
            fixture.file(XiaomiThermalProfiles.selector, "15")

            val spec = XiaomiThermalProfiles.spec(io, "rothko")!!
            val repo = TunableRepository(io)
            val item = repo.load(listOf(spec)).single()
            assertEquals(ValueKind.INT, spec.kind)
            assertEquals(Availability.WRITABLE, item.availability)
            assertEquals("15", item.display)
            assertTrue(item.choices.isEmpty())
            assertTrue(item.canApplyOnBoot)
            assertTrue(item.showsBootControl(false))
            assertTrue(repo.validatePortable(item, "15", boot = true) is Validation.Invalid)
            val boot = BootConfig().withValue(spec.id, item.value)
            fixture.file(spec.path, "0")
            repo.applyAll(listOf(spec to boot.values.getValue(spec.id)), includeManual = true)
            assertEquals("15", fixture.read(spec.path))
            assertTrue(boot.withValue(spec.id, null).values.isEmpty())

            for (invalid in listOf("-2", "2147483648", "unknown")) {
                assertTrue(repo.apply(spec, invalid) is WriteOutcome.Failed)
                assertEquals("15", fixture.read(XiaomiThermalProfiles.selector))
            }
            assertEquals(WriteOutcome.Applied("2"), repo.apply(spec, "+002"))
            assertEquals("2", repo.load(listOf(spec)).single().display)
            assertEquals(WriteOutcome.Applied("-1"), repo.apply(spec, "-1"))
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun hardwareRegionAndDataOverrideSelectTheInstalledMap() = runTest {
        val fixture = FakeKernel()
        try {
            fixture.file(XiaomiThermalProfiles.selector, "-1")
                .file("/odm/etc/thermal-region-map.conf", "")
                .file("/odm/etc/thermal-map-global.conf", "[0:thermal-gl-normal.conf] [15:thermal-gl-camera.conf]")
                .file("/vendor/etc/thermal-map.conf", "[0:thermal-normal.conf] [15:thermal-phone.conf]")
                .file("/data/vendor/thermal/config/thermal-map-global.conf", "[0:thermal-gl-normal.conf] [15:thermal-gl-navigation.conf]")
                .file("/data/vendor/thermal/config/thermal-gl-navigation.conf", "")
                .file("/odm/etc/thermal-gl-normal.conf", "")
                .file("/odm/etc/thermal-gl-camera.conf", "")
                .file("/odm/etc/thermal-normal.conf", "")
                .file("/odm/etc/thermal-phone.conf", "")
            val io = fixture.io()
            io.file("/odm/etc/thermal-region-map.conf").writeBytes(encrypt(
                "9.10.0:thermal-map-global.conf\n", "thermalopenssl.h".toByteArray(),
            ))
            val regional = XiaomiThermalProfiles.spec(io, "piano", "9.10.0")!!
            assertEquals(listOf("0", "15"), regional.staticChoices)
            assertEquals("Default", regional.valueLabels["-1"])
            assertEquals("Balanced", regional.valueLabels["0"])
            assertEquals("Navigation", regional.valueLabels["15"])
            assertEquals("Phone call", XiaomiThermalProfiles.spec(io, "piano", "9.1.0")!!.valueLabels["15"])
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun namedBootChoiceMustStillBeAvailableAndWritable() = runTest {
        val selector = XiaomiThermalProfiles.selector
        val fixture = stockProfileFixture().file(selector, "18")
        try {
            val shell = HostShell()
            val io = fixture.io(shell)
            val repo = TunableRepository(io)
            val first = Misc.specs(io, kernelAtLeast518 = true).single { it.id == XiaomiThermalProfiles.tunableId }
            val row = repo.load(listOf(first)).single()
            assertTrue(row.canApplyOnBoot)
            val saved = BootConfig().withValue(first.id, row.value)
            fixture.file(selector, "0")
            val outcomes = mutableListOf<WriteOutcome>()
            suspend fun replay() {
                val current = Misc.specs(io, kernelAtLeast518 = true).single { it.id == first.id }
                repo.applyAll(listOf(current to saved.values.getValue(current.id)), includeManual = true) { _, out ->
                    outcomes += out
                }
            }
            replay()
            assertEquals(WriteOutcome.Applied("18"), outcomes.single())
            fixture.file(selector, "0")
            fixture.file("/vendor/etc/thermal-map.conf", "[0:thermal-normal.conf]")
            replay()
            assertTrue(outcomes.last() is WriteOutcome.Failed)
            assertEquals("0", fixture.read(selector))

            fixture.file(selector, "0", writable = false)
            shell.log.clear()
            assertNull(XiaomiThermalProfiles.profileSpec(io))
            assertFalse(repo.load(listOf(first)).single().canApplyOnBoot)
            repo.applyAll(listOf(first to "18"), includeManual = true) { _, out -> outcomes += out }
            assertTrue(outcomes.last() is WriteOutcome.Failed)
            assertTrue(shell.log.none { "chmod u+w" in it })
            assertEquals("0", fixture.read(selector))
            shell.revoke()
            assertNull(XiaomiThermalProfiles.profileSpec(io))
            assertFalse(repo.load(listOf(first)).single().canApplyOnBoot)
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun readOnlySelectorRestoresPermissionsBeforeWritingAndAfterAFailedOpen() = runTest {
        val fixture = stockProfileFixture()
        try {
            val physical = "/sys/devices/virtual/thermal/thermal_message/sconfig"
            val selector = XiaomiThermalProfiles.selector
            fixture.file(physical, "0").dir("/sys/class/thermal")
            val io = fixture.io()
            val node = io.file(physical).toPath()
            val original = PosixFilePermissions.fromString("r--r--r--")
            Files.setPosixFilePermissions(node, original)
            Files.createSymbolicLink(io.file("/sys/class/thermal/thermal_message").toPath(), node.parent)
            var rejectOpen = false
            val shell = HostShell { script ->
                if ("stat -L -c '%a:%u'" !in script) script else {
                    val transaction = if (rejectOpen)
                        script.replace("} 3>\"${'$'}node\"", "} 3>\"${'$'}node/invalid\"")
                    else script
                    """
                        stat() { command stat -L -c '%a:1000' "${'$'}4"; }
                        printf() {
                            # A write must use the open descriptor while the original mode is in place.
                            [ "${'$'}(command stat -L -c '%a' ${q(node.toString())})" = 444 ] && [ -f /proc/self/fd/3 ] || return 42
                            command printf "${'$'}@"
                        }
                    """.trimIndent() + "\n" + transaction
                }
            }
            val access = fixture.io(shell)
            val spec = XiaomiThermalProfiles.spec(access, "goya")!!
            val repo = TunableRepository(access)
            val appSpec = requireNotNull(XiaomiThermalProfiles.profileSpec(access))
            assertTrue(repo.load(listOf(spec)).single().canApplyOnBoot)
            assertTrue(shell.log.none { "chmod u+w" in it })
            repo.applyAll(listOf(spec to "18"), includeManual = true)
            assertEquals("18", fixture.read(selector))
            assertEquals(original, Files.getPosixFilePermissions(node))
            val applier = ProfileApplier(repo, shell, { listOf(appSpec) })
            assertTrue(applier.apply(AppProfile("Normal", mapOf(spec.id to "0"))))
            assertEquals("0", fixture.read(selector))
            assertEquals(original, Files.getPosixFilePermissions(node))
            applier.restore()
            assertEquals("18", fixture.read(selector))
            assertEquals(original, Files.getPosixFilePermissions(node))

            rejectOpen = true
            assertTrue(repo.apply(spec, "0") is WriteOutcome.Failed)
            assertEquals(original, Files.getPosixFilePermissions(node))
            assertEquals("18", fixture.read(selector))
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun deniedWriteToWritableSelectorReportsAccessWithoutChangingPermissionsOrRetrying() = runTest {
        val fixture = stockProfileFixture()
        try {
            val selector = XiaomiThermalProfiles.selector
            fixture.file(selector, "0")
            val shell = HostShell { script ->
                when {
                    "chmod u+w" in script -> """
                        stat() { echo '664:1000'; }
                        chmod() { echo 'unexpected chmod' >&2; return 43; }
                        printf() { echo 'Permission denied' >&2; return 1; }
                    """.trimIndent() + "\n" + script
                    script.startsWith("stat -L ") -> "echo 'mode 664, owner 1000:1000'; echo u:r:ksu:s0"
                    else -> script
                }
            }
            val io = fixture.io(shell)
            val spec = XiaomiThermalProfiles.spec(io, "goya")!!
            assertEquals(
                WriteOutcome.Failed("Thermal selector write denied (mode 664, owner 1000:1000, u:r:ksu:s0). Permission denied", 1),
                TunableRepository(io).apply(spec, "18"),
            )
            assertEquals(1, shell.log.count { "chmod u+w" in it })
        } finally {
            fixture.cleanup()
        }
    }

    private fun stockProfileFixture() = FakeKernel()
        .file("/vendor/etc/thermal-map.conf", "[0:thermal-normal.conf] [18:thermal-tgame.conf]")
        .file("/vendor/etc/thermal-normal.conf", "")
        .file("/vendor/etc/thermal-tgame.conf", "")

    private fun encrypt(map: String, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        return cipher.doFinal(map.toByteArray())
    }
}
