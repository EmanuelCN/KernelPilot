package io.github.kernelpilot

import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.ui.nav.Dashboard
import io.github.kernelpilot.ui.nav.IoTunables
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.KernelSection
import io.github.kernelpilot.ui.nav.KernelSettings
import io.github.kernelpilot.ui.nav.SearchLanding
import io.github.kernelpilot.ui.nav.floatingShortcut
import io.github.kernelpilot.ui.search.SearchCategory
import io.github.kernelpilot.ui.search.SearchEntry
import io.github.kernelpilot.ui.search.SearchSnapshot
import io.github.kernelpilot.ui.search.kernelLanding
import io.github.kernelpilot.ui.search.searchEntries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSearchTest {
    @Test
    fun ranksExactNameAndAliasBeforePartialNameAndMetadata() = runBlocking {
        val entries = listOf(
            entry("Kernel node", path = "/sys/devices/fps"),
            entry("Description", description = "Measured FPS over time"),
            entry("Recording", keywords = "FPS recorder"),
            entry("Overlay", aliases = "display fps"),
            entry("Report FPS history"),
            entry("FPS limiter"),
            entry("Frame rate", aliases = "FPS"),
            entry("FPS"),
        )
        assertEquals(entries.reversed(), searchEntries(entries, "fPs", null))
    }

    @Test
    fun matchesPartialWordsAcrossFieldsAndFiltersInsideSearch() = runBlocking {
        val cpu = entry("Minimum frequency", category = SearchCategory.CPU, path = "/sys/cpu/scaling_min_freq")
        val gpu = entry("Minimum frequency", category = SearchCategory.GPU, path = "/sys/gpu/min_freq")
        val entries = listOf(cpu, gpu)
        assertEquals(listOf(cpu), searchEntries(entries, "MIN FREQuency SYS/CPU", null))
        assertEquals(listOf(gpu), searchEntries(entries, "freq", SearchCategory.GPU))
        assertEquals(listOf(gpu), searchEntries(entries, "", SearchCategory.GPU))
        assertTrue(searchEntries(entries, "unknown", null).isEmpty())
    }

    @Test
    fun preservesExactCustomAndIoTargetKeys() {
        val path = "/sys/devices/custom_node"
        assertEquals(SearchLanding(KernelSection(KernelPage.CUSTOM), anchor = path), kernelLanding("custom", "custom:$path"))
        assertEquals(SearchLanding(IoTunables("sda"), anchor = "io.sda.scheduler"), kernelLanding("iotun_sda", "io.sda.scheduler"))
    }

    @Test
    fun rootTierChangesRejectOldDeviceResultsAndKeepStaticRoutes() {
        val static = entry("Dashboard")
        val public = entry("Public RAM")
        val rooted = entry("Root tunable")
        val snapshot = SearchSnapshot(listOf(static, public, rooted), mapOf(public.key to false, rooted.key to true))
        assertTrue(snapshot.contains(static, false))
        assertTrue(snapshot.contains(static, true))
        assertTrue(snapshot.contains(public, false))
        assertTrue(snapshot.contains(rooted, true))
        assertTrue(!snapshot.contains(rooted, false))
        assertTrue(!snapshot.contains(public, true))
        assertTrue(!SearchSnapshot(listOf(static)).contains(rooted, true))
    }

    @Test
    fun serializesTheDestinationTabAndBothAnchorKeys() {
        val route = SearchLanding(IoTunables("sda"), tab = 3, anchor = "queue", detail = "scheduler")
        val saved = AppJson.encodeToString(SearchLanding.serializer(), route)
        assertEquals(route, AppJson.decodeFromString(SearchLanding.serializer(), saved))
    }

    @Test
    fun savedDisplayShortcutOpensTheKernelDisplayTab() {
        val shortcut = floatingShortcut("display_refresh_rate")
        assertEquals(KernelSection(KernelPage.DISPLAY), shortcut.route)
        assertEquals(KernelSettings, shortcut.parent)
    }

    @Test
    fun canceledQueryDoesNotPublish() = runBlocking {
        val job = launch {
            cancel()
            try {
                searchEntries(listOf(entry("CPU")), "cpu", null)
                error("Canceled search returned results")
            } catch (_: CancellationException) {
                // A superseded search cannot return a result set.
            }
        }
        job.join()
        assertTrue(job.isCancelled)
    }

    private fun entry(title: String, category: SearchCategory = SearchCategory.LIVE, path: String? = null,
        aliases: String = "", keywords: String = "", description: String = "",
    ) = SearchEntry(title, category, SearchLanding(Dashboard), "Overview", path, aliases, keywords, description)
}
