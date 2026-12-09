package io.github.kernelpilot.ui.search

import io.github.kernelpilot.R
import io.github.kernelpilot.ui.nav.SearchLanding
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

internal enum class SearchCategory(val title: Int, val description: Int) {
    CPU(R.string.tab_cpu, R.string.search_cpu_summary),
    GPU(R.string.tab_gpu, R.string.search_gpu_summary),
    MEMORY(R.string.tab_memory, R.string.search_memory_summary),
    BUS(R.string.tab_memory_hw, R.string.search_bus_summary),
    SCHEDULER(R.string.tab_scheduler, R.string.search_scheduler_summary),
    IO(R.string.tab_io, R.string.search_io_summary),
    MISC(R.string.tab_misc, R.string.search_misc_summary),
    CUSTOM(R.string.tab_custom, R.string.search_custom_summary),
    LIVE(R.string.live_monitor, R.string.search_live_summary),
    BATTERY(R.string.battery_monitor, R.string.search_battery_summary),
    PROFILES(R.string.nav_profiles, R.string.search_profiles_summary),
    TOOLS(R.string.search_tools, R.string.search_tools_summary),
    SETTINGS(R.string.nav_settings, R.string.search_settings_summary),
    OVERVIEW(R.string.search_overview, R.string.search_overview_summary),
}

private val wordSeparator = Regex("[^\\p{L}\\p{N}]+")
internal fun searchNormalize(text: String): String =
    text.lowercase(Locale.ROOT).replace(wordSeparator, " ").trim()

internal class SearchEntry(
    val title: String,
    val category: SearchCategory,
    val destination: SearchLanding,
    val hierarchy: String,
    val path: String? = null,
    aliases: String = "",
    keywords: String = "",
    description: String = "",
    val queryRequired: Boolean = false,
) {
    val key = "$destination:$title"

    // Precedence within the same rank is registry order.
    private val fields = listOf(title, aliases, if (queryRequired) keywords else "$keywords $hierarchy", description, path.orEmpty())
        .map(::searchNormalize)

    fun rank(query: String, words: List<String>): Int? {
        if (fields[0] == query) return 0
        if (fields[1] == query) return 1
        var rank = 0
        for (word in words) {
            val field = fields.indexOfFirst { it.contains(word) }
            if (field == -1) return null
            rank = maxOf(rank, field)
        }
        // Prefer a name prefix, then a contiguous name match, then split name words.
        return if (rank == 0) when {
            fields[0].startsWith(query) -> 2
            fields[0].contains(query) -> 3
            else -> 4
        } else 4 + rank
    }
}

internal suspend fun searchEntries(
    entries: List<SearchEntry>,
    rawQuery: String,
    category: SearchCategory?,
): List<SearchEntry> {
    val query = searchNormalize(rawQuery)
    val words = if (query.isEmpty()) emptyList() else query.split(' ').distinct()
    val buckets = Array(9) { ArrayList<SearchEntry>() }
    for ((index, entry) in entries.withIndex()) {
        if (index % 32 == 0) coroutineContext.ensureActive()
        if (category != null && entry.category != category) continue
        if (entry.queryRequired && words.isEmpty()) continue
        val rank = if (words.isEmpty()) 0 else entry.rank(query, words) ?: continue
        buckets[rank].add(entry)
    }
    return buckets.flatMap { it }
}
