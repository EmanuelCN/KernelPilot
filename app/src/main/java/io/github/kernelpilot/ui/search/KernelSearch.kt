package io.github.kernelpilot.ui.search

import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.R
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.ui.nav.*

internal fun kernelLanding(section: String, anchor: String?, group: String? = null): SearchLanding? {
    val route = when {
        group != null && section == "sched" -> SchedulerTunables(group)
        section == "eem" || section == "misc" && anchor?.startsWith("eem:") == true -> EemTunables
        section == "ppm" || section == "gpu" && anchor?.startsWith("mtk.ppm.") == true -> PpmTunables
        section == "ddr" -> BusControl
        section == "corectl" -> CoreControl
        section == "cgroups" -> CgroupsRoute
        section.startsWith("gov_") -> GovernorParams(section.removePrefix("gov_"))
        section.startsWith("iotun_") -> IoTunables(section.removePrefix("iotun_"))
        else -> KernelSection(when (section) {
            "cpu" -> KernelPage.CPU
            "gpu" -> KernelPage.GPU
            "mem" -> KernelPage.MEMORY
            "sched" -> KernelPage.SCHEDULER
            "misc" -> KernelPage.MISC
            "custom" -> KernelPage.CUSTOM
            "io" -> KernelPage.IO
            else -> return null
        })
    }
    return SearchLanding(route, anchor = if (section == "custom") anchor?.removePrefix("custom:") else anchor)
}

private fun specLanding(section: String, spec: TunableSpec): SearchLanding? = when {
    section == "cpu" && Cgroups.Category.CPUSETS.owns(spec) -> kernelLanding("cgroups", spec.id)
    section == "corectl" && spec.id.endsWith(".online") ->
        kernelLanding(section, "cpu_" + spec.path.substringBeforeLast('/').substringAfterLast('/').removePrefix("cpu"))
    section == "sched" -> {
        val cgroup = Cgroups.Category.entries.firstOrNull { it != Cgroups.Category.CPUSETS && it.owns(spec) }
        val scheduler = Sched.Group.entries.firstOrNull {
            it != Sched.Group.GENERAL && it != Sched.Group.EAS && it.label == spec.group
        }
        kernelLanding(section, spec.id, cgroup?.name ?: scheduler?.name)
    }
    else -> kernelLanding(section, spec.id)
}

internal fun AppGraph.kernelSearchEntries(section: String, specs: List<TunableSpec>): List<SearchEntry> = buildList {
    val category = when {
        section == "gpu" -> SearchCategory.GPU
        section == "mem" -> SearchCategory.MEMORY
        section == "ddr" -> SearchCategory.BUS
        section == "sched" -> SearchCategory.SCHEDULER
        section == "custom" -> SearchCategory.CUSTOM
        section.startsWith("iotun_") -> SearchCategory.IO
        section in listOf("misc", "eem", "ppm") -> SearchCategory.MISC
        else -> SearchCategory.CPU
    }
    val kernel = app.getString(R.string.nav_kernel)
    val categoryTitle = app.getString(category.title)
    val base = "$kernel / $categoryTitle"
    val sectionTitle = when {
        section == "eem" -> app.getString(R.string.eem_settings)
        section == "ppm" -> app.getString(R.string.ppm_settings)
        section == "corectl" -> app.getString(R.string.core_control)
        section.startsWith("gov_") -> app.getString(R.string.governor_parameters)
        section.startsWith("iotun_") -> section.removePrefix("iotun_")
        else -> null
    }
    if (specs.isNotEmpty()) {
        val title = sectionTitle ?: categoryTitle
        kernelLanding(section, null)?.let { add(SearchEntry(title, category, it, if (sectionTitle == null) kernel else base)) }
    }
    for (spec in specs) {
        val target = specLanding(section, spec) ?: continue
        val group = when (target.route) {
            CgroupsRoute -> app.getString(R.string.cpusets)
            is SchedulerTunables -> spec.group
            else -> spec.group.takeUnless { it.isBlank() || it == sectionTitle || it == categoryTitle }
        }
        val hierarchy = listOfNotNull(base, sectionTitle, group).joinToString(" / ")
        add(SearchEntry(spec.label, category, target, hierarchy, spec.path,
            keywords = spec.id + " " + when (category) {
                SearchCategory.CPU -> if (spec.kind == ValueKind.FREQ) "processor cpufreq" else "processor"
                SearchCategory.GPU -> if (spec.kind == ValueKind.FREQ) "graphics kgsl mali gpufreq" else "graphics kgsl mali"
                SearchCategory.MEMORY -> "ram virtual memory vm swap"
                SearchCategory.BUS -> "dram devfreq interconnect bandwidth"
                SearchCategory.IO -> "storage block disk queue iosched"
                SearchCategory.SCHEDULER -> "task scheduler"
                else -> ""
            }, description = spec.note.orEmpty()))
        if (target.route is SchedulerTunables || target.route == CgroupsRoute) {
            val title = group ?: continue
            add(SearchEntry(title, category, target.copy(anchor = null), base))
        }
    }
}
