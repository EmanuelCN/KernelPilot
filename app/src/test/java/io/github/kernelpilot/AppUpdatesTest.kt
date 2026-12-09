package io.github.kernelpilot

import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.update.GitHubRelease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdatesTest {
    @Test
    fun comparesNumericComponentsAndIgnoresOtherTags() {
        assertEquals("1.10.0", GitHubRelease("v1.10.0").newerThan("1.9.9")?.version)
        assertNull(GitHubRelease("v1.1.0").newerThan("1.1.0"))
        assertNull(GitHubRelease("1.9.9").newerThan("2.0.0"))
        assertNull(GitHubRelease("2.0.0-rc.1").newerThan("1.1.0"))
        assertNull(GitHubRelease("latest").newerThan("1.1.0"))
    }

    @Test
    fun usesTheOfficialApkWhenTheReleaseHasMultipleAssets() {
        val apk = "https://github.com/EmanuelCN/KernelPilot/releases/download/v1.2.0/KernelPilot-1.2.0.apk"
        val release = AppJson.decodeFromString<GitHubRelease>(
            """
                {
                  "tag_name": "v1.2.0",
                  "assets": [
                    {"name":"debug.apk","browser_download_url":"https://github.com/EmanuelCN/KernelPilot/releases/download/v1.2.0/debug.apk"},
                    {"name":"KernelPilot-1.2.0.apk","browser_download_url":"$apk"}
                  ]
                }
            """.trimIndent(),
        ).newerThan("1.1.0")
        assertEquals(apk, release?.apk)
        assertEquals("https://github.com/EmanuelCN/KernelPilot/releases/tag/v1.2.0", release?.page)
    }

    @Test
    fun offersReleasePageWhenNoUnambiguousApkIsAvailable() {
        val external = GitHubRelease.Asset("KernelPilot-1.2.0.apk", "https://example.com/update.apk")
        val base = "https://github.com/EmanuelCN/KernelPilot/releases/download/1.2.0"
        val arm = GitHubRelease.Asset("arm.apk", "$base/arm.apk")
        val x86 = GitHubRelease.Asset("x86.apk", "$base/x86.apk")
        assertNull(GitHubRelease("1.2.0", listOf(external)).newerThan("1.1.0")?.apk)
        assertNull(GitHubRelease("1.2.0", listOf(arm, x86)).newerThan("1.1.0")?.apk)
    }
}
