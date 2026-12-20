package io.github.kernelpilot

import io.github.kernelpilot.update.UpdateDexMetadata
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class UpdateDexMetadataTest {
    // Two DEX records with CRCs for "one" and "two", each profiling a single class.
    private val p = Base64.getDecoder().decode(
        "cHJvADAxMAACPQAAAC4AAAB4nONmYGQAgY9tOVUsQDo5J7G4OLVYLyW1ggcqldZ1ShBJyggkB5QBIgCVJQ04",
    )
    private val s = Base64.getDecoder().decode(
        "cHJvADAxNQACAAAAAAAAACwAAAA1AAAAAAAAAAIAAABhAAAADAAAAAwAAAACAPGGbHoEAAAABAAAAAsA" +
            "Y2xhc3Nlcy5kZXhmisoRBAAAAAQAAAAMAGNsYXNzZXMyLmRleHicY2BghEMAACoABg==",
    )

    @Test
    fun packagesTheMatchingProfileAndUpdateIdentityForEachRuntime() = withApk { apk ->
        for (sdk in 28..34) {
            val dm = checkNotNull(metadata(apk, sdk))
            ZipInputStream(dm.inputStream()).use { zip ->
                assertEquals("primary.prof", zip.nextEntry.name)
                assertArrayEquals(if (sdk <= 30) p else s, zip.readBytes())
                assertEquals("manifest.json", zip.nextEntry.name)
                assertEquals(
                    """{"packageName":"io.github.kernelpilot","versionCode":4294967297}""",
                    zip.readBytes().decodeToString(),
                )
                assertNull(zip.nextEntry)
            }
        }
        for (sdk in listOf(24, 27, 35, 36)) assertNull(metadata(apk, sdk))
    }

    @Test
    fun skipsAbsentAndIncompatibleProfiles() {
        withApk(pProfile = null) { assertNull(metadata(it, 28)) }
        withApk(sProfile = null) { assertNull(metadata(it, 34)) }
        withApk(pProfile = s, sProfile = p) {
            assertNull(metadata(it, 30))
            assertNull(metadata(it, 31))
        }
    }

    @Test
    fun rejectsProfilesWhoseSecondaryDexChanged() = withApk(secondary = "changed") {
        assertNull(metadata(it, 28))
        assertNull(metadata(it, 34))
    }

    @Test
    fun skipsMalformedAndOversizedProfiles() {
        withApk(pProfile = p.dropLast(1).toByteArray(), sProfile = s.dropLast(1).toByteArray()) {
            assertNull(metadata(it, 30))
            assertNull(metadata(it, 31))
        }
        val invalidSize = p.clone().apply { fill(0x7f, 9, 13) }
        withApk(pProfile = invalidSize, sProfile = s.copyOf(3 * 1024 * 1024)) {
            assertNull(metadata(it, 28))
            assertNull(metadata(it, 34))
        }
    }

    private fun metadata(apk: File, sdk: Int) =
        UpdateDexMetadata.forApk(apk, sdk, "io.github.kernelpilot", 4294967297L)

    private fun withApk(
        pProfile: ByteArray? = p,
        sProfile: ByteArray? = s,
        secondary: String = "two",
        test: (File) -> Unit,
    ) {
        val apk = Files.createTempFile("update", ".apk").toFile()
        try {
            ZipOutputStream(apk.outputStream()).use { zip ->
                fun entry(name: String, data: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(data)
                }
                entry("classes.dex", "one".encodeToByteArray())
                entry("classes2.dex", secondary.encodeToByteArray())
                if (pProfile != null) entry("assets/dexopt/baseline.prof", pProfile)
                if (sProfile != null) entry("assets/art-profile/baseline.prof", sProfile)
            }
            test(apk)
        } finally {
            apk.delete()
        }
    }
}
