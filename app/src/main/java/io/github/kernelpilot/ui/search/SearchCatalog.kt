package io.github.kernelpilot.ui.search

import android.os.Build
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.R
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.ui.nav.*
import io.github.kernelpilot.ui.screens.AppSort
import io.github.kernelpilot.ui.screens.MonitorPage
import io.github.kernelpilot.ui.screens.memoryTabLabel
import io.github.kernelpilot.ui.screens.profileTabs

private class Catalog(private val graph: AppGraph) {
    val entries = mutableListOf<SearchEntry>()
    fun label(id: Int) = graph.app.getString(id)

    fun add(
        category: SearchCategory, title: Int, route: Route, parent: Int? = null,
        tab: Int? = null, anchor: String? = null, detail: Int? = null, aliases: String = "",
        keywords: String = "", summary: Int? = null,
        hierarchy: String = label(parent ?: category.title),
    ) {
        entries += SearchEntry(label(title), category, SearchLanding(route, tab, anchor, detail?.toString()), hierarchy,
            aliases = aliases, keywords = keywords, description = summary?.let(::label).orEmpty())
    }

    fun rows(category: SearchCategory, route: Route, parent: Int, vararg titles: Int) {
        for (title in titles) {
            val summary = when (title) {
                R.string.backup_settings -> R.string.backup_settings_summary
                R.string.reduce_app_motion -> R.string.reduce_app_motion_summary
                R.string.predictive_back_animations -> R.string.predictive_back_animations_summary
                R.string.boot_recovery -> R.string.boot_recovery_summary
                R.string.battery_service -> R.string.battery_service_summary
                R.string.battery_since_full_charge -> R.string.battery_since_full_charge_summary
                R.string.battery_background_settings -> R.string.battery_background_settings_summary
                R.string.flash_import_config -> R.string.flash_import_summary
                R.string.flash_show_live_log -> R.string.flash_show_live_log_summary
                R.string.flash_daily_check -> R.string.flash_daily_summary
                R.string.show_help -> R.string.flash_show_help_summary
                else -> null
            }
            add(category, title, route, parent, anchor = title.toString(), summary = summary)
        }
    }

    fun monitor(
        page: MonitorPage, title: Int, anchor: String, aliases: String = "", keywords: String = "",
        category: SearchCategory = SearchCategory.LIVE, detail: Int? = null,
    ) = add(category, title, LiveMonitor, tab = page.preferenceId, anchor = anchor,
        detail = detail, aliases = aliases, keywords = keywords,
        hierarchy = "${label(R.string.live_monitor)} / ${label(page.label)}")
}

internal fun AppGraph.appSearchEntries(): List<SearchEntry> = Catalog(this).apply {
    val tools = SearchCategory.TOOLS
    val settings = SearchCategory.SETTINGS
    val live = SearchCategory.LIVE
    val battery = SearchCategory.BATTERY
    val profiles = SearchCategory.PROFILES
    val overview = SearchCategory.OVERVIEW

    for ((route, title) in menuLabels) {
        val category = when (route) {
            Dashboard, About -> overview
            KernelSettings -> SearchCategory.MISC
            BatteryMonitor -> battery
            LiveMonitor -> live
            Profiles -> profiles
            SettingsRoute -> settings
            else -> tools
        }
        val aliases = when (route) {
            Dashboard -> "device overview"
            BatteryMonitor -> "battery statistics"
            LiveMonitor -> "monitoring real time"
            Backups -> "partition backup restore saved backups"
            ScriptsRoute -> "shell scripts"
            Profiles -> "per app performance profiles"
            PropsRoute -> "system properties build.prop resetprop"
            KernelModules -> "loadable kernel modules lkm"
            else -> ""
        }
        add(category, title, route, aliases = aliases,
            hierarchy = if (title == category.title) label(R.string.app_name) else label(category.title))
    }

    add(overview, R.string.kernel, Dashboard, R.string.nav_dashboard, anchor = "system", keywords = "version build compiler clang")
    add(overview, R.string.uptime, Dashboard, R.string.nav_dashboard, anchor = "system", keywords = "deep sleep awake")
    add(overview, R.string.tab_ram, Dashboard, R.string.nav_dashboard, anchor = "mem", aliases = "ram", keywords = "memory utilization")
    add(overview, R.string.battery, Dashboard, R.string.nav_dashboard, anchor = "battery", keywords = "charge health temperature")
    rows(overview, About, R.string.nav_about, R.string.about_telegram)
    for (title in listOf(R.string.model, R.string.soc)) {
        add(overview, title, About, R.string.nav_about, anchor = "device")
    }
    entries += SearchEntry("Android", overview, SearchLanding(About, anchor = "device"),
        label(R.string.nav_about), keywords = "operating system version kernel api level")
    add(overview, R.string.licenses, About, R.string.nav_about, anchor = "h_res_${R.string.licenses}",
        keywords = "open source acknowledgments")

    add(SearchCategory.CUSTOM, R.string.tab_custom, KernelSection(KernelPage.CUSTOM), R.string.nav_kernel,
        aliases = "custom sysfs procfs")
    add(SearchCategory.CUSTOM, R.string.add_tunable, KernelSection(KernelPage.CUSTOM), R.string.tab_custom,
        anchor = "tunables_header")
    add(SearchCategory.CPU, R.string.governor_profiles, GovernorProfilesRoute, R.string.tab_cpu,
        keywords = "saved governor settings")
    add(SearchCategory.CPU, R.string.core_control, CoreControl, R.string.tab_cpu, aliases = "cpu hotplug")
    add(SearchCategory.MISC, R.string.display_rate_title, KernelSection(KernelPage.DISPLAY), R.string.nav_kernel,
        keywords = "screen hertz hz min peak force")

    rows(settings, SettingsRoute, R.string.nav_settings,
        R.string.root_status, R.string.theme, R.string.reduce_app_motion, R.string.predictive_back_animations, R.string.startup_page,
        R.string.app_update_automatic, R.string.app_update_floating, R.string.app_update_check,
        R.string.live_monitor_start, R.string.refresh_interval, R.string.shortcut_destination,
        R.string.kernel_log_use_folder, R.string.kernel_log_choose_folder, R.string.apply_on_boot_enabled,
        R.string.boot_delay, R.string.clear_boot_settings, R.string.boot_recovery)
    add(settings, R.string.format_kernel_tweak_names, SettingsRoute, R.string.nav_settings,
        anchor = R.string.format_kernel_tweak_names.toString(), keywords = "raw sysfs procfs underscores",
        summary = R.string.format_kernel_tweak_names_summary)
    add(settings, R.string.accent_color, SettingsRoute, R.string.nav_settings,
        anchor = R.string.accent_color.toString(), keywords = "palette launcher icon wallpaper graphite")
    add(settings, R.string.backup_settings, SettingsRoute, R.string.nav_settings, anchor = "backup_actions",
        summary = R.string.backup_settings_summary)
    add(settings, R.string.restore_settings, SettingsRoute, R.string.nav_settings, anchor = "backup_actions")
    if (Build.VERSION.SDK_INT >= 31) {
        add(settings, R.string.dynamic_color, SettingsRoute, R.string.nav_settings,
            anchor = R.string.dynamic_color.toString(), aliases = "material you monet", summary = R.string.dynamic_color_summary)
    }
    add(settings, R.string.show_notification, SettingsRoute, R.string.cpu_temperature,
        anchor = R.string.show_notification.toString(), keywords = "cpu temperature status bar", summary = R.string.show_notification_summary)
    add(settings, R.string.unit, SettingsRoute, R.string.cpu_temperature, anchor = R.string.unit.toString(),
        keywords = "cpu temperature fahrenheit celsius")

    for (page in MonitorPage.entries) {
        if (page in listOf(MonitorPage.CPU_STATS, MonitorPage.DRAM_IO, MonitorPage.WAKES, MonitorPage.SENSORS, MonitorPage.LOG, MonitorPage.LOGCAT)) continue
        add(live, page.label, LiveMonitor, R.string.live_monitor, tab = page.preferenceId,
            aliases = when (page) {
                MonitorPage.PERFMON -> "performance monitor"
                MonitorPage.MEMORY -> "memory monitor"
                MonitorPage.HARDWARE -> "processor graphics utilization clocks"
                else -> "running tasks"
            })
    }
    monitor(MonitorPage.MEMORY, R.string.tab_ram, "ram", aliases = "ram",
        keywords = "used total available memory utilization")
    monitor(MonitorPage.PROCESSES, R.string.sample_rate, "process_options", keywords = "process sampling interval", detail = R.string.sample_rate)
    monitor(MonitorPage.PROCESSES, R.string.max_processes, "process_options", keywords = "process limit", detail = R.string.max_processes)
    monitor(MonitorPage.PROCESSES, R.string.process_layout, "process_options", keywords = "process layout rows columns table", detail = R.string.process_layout)
    val perf = MonitorPage.PERFMON
    monitor(perf, R.string.perfmon_overlay_title, "overlay", keywords = "floating monitor enable show")
    monitor(perf, R.string.refresh_interval, "overlay", keywords = "perfmon sample rate", detail = R.string.refresh_interval)
    monitor(perf, R.string.perfmon_components, "components")
    val overlayComponents = listOf(
        R.string.comp_cpus to "processor",
        R.string.perfmon_frequency to "cpu clock",
        R.string.perfmon_core_load to "cpu utilization",
        R.string.comp_ram to "memory",
        R.string.perfmon_battery_temp to "temperature",
        R.string.perfmon_power to "battery wattage",
    )
    for ((title, keywords) in overlayComponents) monitor(perf, title, "components", keywords = "$keywords overlay", detail = title)
    for (title in listOf(R.string.perfmon_opacity, R.string.width, R.string.height)) {
        monitor(perf, title, "appearance", keywords = "perfmon overlay size transparency", detail = title)
    }

    val recording = R.string.performance_recording
    add(live, recording, PerformanceRecording, R.string.tab_perfmon, aliases = "fps recording",
        keywords = "frame rate frame time benchmark gameplay telemetry jank 1% lows")
    add(live, R.string.recording_setup_tab, PerformanceRecording, recording, tab = 0, keywords = "fps recording setup")
    add(live, R.string.recording_overlay_label, PerformanceRecording, recording, tab = 0, anchor = "overlay", keywords = "fps record start stop")
    add(live, R.string.appearance, PerformanceRecording, recording, tab = 0, anchor = "appearance",
        keywords = "recording overlay width height opacity size")
    for (title in listOf(R.string.recording_display_mode, R.string.width, R.string.height, R.string.recording_background_opacity)) {
        add(live, title, PerformanceRecording, recording, tab = 0, anchor = "appearance", detail = title,
            keywords = "recording overlay fps")
    }
    add(live, R.string.recording_history_tab, PerformanceRecording, recording, tab = 1,
        keywords = "fps recording results compare sessions")

    val stats = R.string.battery_monitor
    add(battery, R.string.app_usage, BatteryApps, stats, aliases = "battery app usage", keywords = "drain per app")
    for (sort in AppSort.entries) add(battery, sort.label, BatteryApps, R.string.app_usage, tab = sort.ordinal,
        keywords = "battery app usage")
    add(battery, R.string.detailed_stats, BatteryDetails, stats, keywords = "battery level screen on idle discharge")
    add(battery, R.string.power_estimates, BatteryPower, stats, keywords = "battery drain energy watts")
    add(battery, R.string.charging_settings, ChargingSettings, stats, aliases = "smart charging bypass charging",
        keywords = "battery limit stop resume thermal cutoff pause screen slate mode")
    add(battery, R.string.charging_history, BatterySessions, stats, aliases = "charging sessions", keywords = "charge discharge history")
    add(battery, R.string.battery_monitor_settings, BatterySettings, stats)
    add(battery, R.string.battery_level, BatteryMonitor, stats, anchor = "graph", keywords = "state of charge soc graph")
    for (title in listOf(R.string.battery_consumed, R.string.battery_average_power, R.string.active_drain, R.string.idle_drain)) {
        add(battery, title, BatteryMonitor, stats, anchor = "metrics", detail = title, keywords = "power battery discharge")
    }
    rows(battery, BatterySettings, R.string.battery_monitor_settings,
        R.string.battery_service, R.string.battery_since_full_charge, R.string.battery_reset_action,
        R.string.reset_at_level, R.string.reset_level, R.string.reset_on_plug, R.string.reset_on_reboot,
        R.string.idle_drain_alert, R.string.idle_drain_threshold, R.string.battery_temp_unit, R.string.battery_icon,
        R.string.charging_watts)
    add(battery, R.string.advanced_battery_stats, BatterySettings, R.string.battery_monitor_settings,
        anchor = "advanced-access", keywords = "adb permission usage stats dumpsys batterystats")

    for ((tab, title) in profileTabs.withIndex()) {
        add(profiles, title, Profiles, R.string.nav_profiles, tab = tab, keywords = "per app profiles")
    }
    add(profiles, R.string.profile_device_settings, Profiles, R.string.profile_new_title, tab = 0, anchor = "device",
        keywords = "per app display settings")
    for (title in listOf(R.string.display_orientation, R.string.display_brightness, R.string.display_resolution,
        R.string.display_density, R.string.display_rate_title, R.string.wifi_status, R.string.battery_saver, R.string.location_mode)) {
        add(profiles, title, Profiles, R.string.profile_device_settings, tab = 0, anchor = title.toString(), keywords = "per app display")
    }
    add(profiles, R.string.profile_saved_title, Profiles, R.string.nav_profiles, tab = 2, keywords = "edit profiles")
    add(profiles, R.string.profile_assign_title, Profiles, R.string.nav_profiles, tab = 1, keywords = "assign app")
    add(profiles, R.string.per_app_service, Profiles, R.string.tab_options, tab = 3, anchor = "service",
        keywords = "accessibility service per app profiles")
    add(profiles, R.string.status_messages, Profiles, R.string.tab_options, tab = 3, anchor = "messages",
        summary = R.string.status_messages_summary)
    add(profiles, R.string.profile_how_it_works, Profiles, R.string.tab_options, tab = 3, anchor = "explanation")

    add(tools, R.string.new_script, ScriptEditor(null), R.string.nav_scripts)
    add(tools, R.string.import_script, ScriptsRoute, R.string.nav_scripts, anchor = "actions")
    add(tools, R.string.quick_tile_shortcuts, ScriptsRoute, R.string.nav_scripts, anchor = "shortcuts", keywords = "quick settings tiles qs")
    add(tools, R.string.manual_flasher, ManualFlasher, R.string.nav_flasher, keywords = "anykernel ak3 zip boot image partition")
    add(tools, R.string.flash_storage, FlashStorage, R.string.nav_flasher, summary = R.string.flash_storage_summary)
    add(tools, R.string.documentation, KernelConfigDocs, R.string.nav_flasher, keywords = "kernel configuration documentation schema")
    add(tools, R.string.flash_generate_config, SchemaGenerator, R.string.nav_flasher, summary = R.string.flash_generate_summary)
    rows(tools, Flasher, R.string.nav_flasher, R.string.flash_import_config, R.string.flash_show_live_log, R.string.show_help)
    add(tools, R.string.backup_create_title, CreateBackup, R.string.nav_backups, keywords = "create boot partition backup kernel ramdisk dtb device tree blob")
}.entries

internal suspend fun AppGraph.hardwareSearchEntries(
    rooted: Boolean, topology: CpuTopology, hasStorage: Boolean,
): List<SearchEntry> {
    val gpu = monitor.gpuNodes()
    val bus = monitor.busNodes()
    val ufsHosts = monitor.ufsHosts()
    val zones = monitor.thermalZones()
    val hasCpuStats = topology.clusters.any { io.exists("${it.dir}/stats/time_in_state") }
    val hasWakelocks = io.exists("/sys/class/wakeup") || io.exists("/sys/kernel/debug/wakeup_sources") || io.exists("/proc/wakelocks") ||
        io.exists("/d/wakeup_sources")
    val hasZswap = io.read("/sys/module/zswap/parameters/enabled")?.trim()?.lowercase() in listOf("y", "1")
    val swaps = io.read("/proc/swaps")?.lineSequence()?.drop(1)?.map { it.substringBefore(' ').substringBefore('\t') }
        ?.filter(String::isNotBlank)?.toList().orEmpty()
    val thermalProfile = XiaomiThermalProfiles.profileSpec(io)
    return Catalog(this).apply {
        val live = SearchCategory.LIVE
        fun component(title: Int, keywords: String = "", aliases: String = "") {
            monitor(MonitorPage.PERFMON, title, "components", aliases, keywords, detail = title)
        }
        fun page(page: MonitorPage) = add(live, page.label, LiveMonitor, R.string.live_monitor, tab = page.preferenceId)
        if (hasCpuStats) {
            page(MonitorPage.CPU_STATS)
            if (rooted) monitor(MonitorPage.CPU_STATS, R.string.reset_cluster_stats, "cpu_stats_options",
                keywords = "frequency residency time in state", detail = R.string.reset_cluster_stats)
            monitor(MonitorPage.CPU_STATS, R.string.show_deep_sleep, "cpu_stats_options", detail = R.string.show_deep_sleep)
            monitor(MonitorPage.CPU_STATS, R.string.show_rare, "cpu_stats_options", detail = R.string.show_rare)
        }
        if (hasWakelocks) page(MonitorPage.WAKES)
        if (zones.isNotEmpty()) {
            page(MonitorPage.SENSORS)
            for (zone in zones) {
                entries += SearchEntry(zone.type, live,
                    SearchLanding(LiveMonitor, MonitorPage.SENSORS.preferenceId, zone.index.toString()),
                    "${label(R.string.live_monitor)} / ${label(MonitorPage.SENSORS.label)}", zone.tempPath,
                    keywords = "${zone.category.name} thermal sensor temperature")
            }
        }
        if (rooted) {
            add(SearchCategory.MEMORY, R.string.flush_memory, KernelSection(KernelPage.MEMORY), R.string.tab_memory,
                anchor = R.string.flush_memory.toString(), aliases = "drop caches free ram",
                keywords = "benchmark page cache cleanup background apps recents")
            add(SearchCategory.TOOLS, R.string.modules_search, KernelModules, R.string.nav_kernel_modules, anchor = "module_search",
                keywords = "loadable kernel modules")
            add(SearchCategory.TOOLS, R.string.modules_filters, KernelModules, R.string.nav_kernel_modules, anchor = "module_filters",
                keywords = "module dependencies references unload")
            page(MonitorPage.LOG)
            add(live, R.string.tab_logcat, LiveMonitor, R.string.live_monitor, tab = MonitorPage.LOGCAT.preferenceId,
                aliases = "log cat", keywords = "android system app logs crash errors")
            component(R.string.comp_fps, "frames per second frame rate display overlay", aliases = "fps")
        }
        if (topology.clusters.isNotEmpty()) {
            add(SearchCategory.OVERVIEW, R.string.cpu, Dashboard, R.string.nav_dashboard, anchor = "cpu", keywords = "cpu frequency governor")
            component(R.string.perfmon_group_by_cluster)
            monitor(MonitorPage.HARDWARE, R.string.cpu, "cpu_monitor", keywords = "core utilization load clock frequency")
        }
        for (cpu in topology.possible) {
            entries += SearchEntry(app.getString(R.string.profile_cpu_number, cpu), live,
                SearchLanding(LiveMonitor, MonitorPage.HARDWARE.preferenceId, "cpu_$cpu"),
                "${label(R.string.live_monitor)} / ${label(MonitorPage.HARDWARE.label)}",
                keywords = "core utilization load clock frequency")
        }
        if (Thermal.cpuZones(zones).isNotEmpty()) component(R.string.perfmon_cpu_temp, "cpu temperature")
        if (gpu != null) {
            add(SearchCategory.OVERVIEW, R.string.comp_gpu, Dashboard, R.string.nav_dashboard, anchor = "gpu", keywords = "graphics driver api")
            monitor(MonitorPage.HARDWARE, R.string.comp_gpu, "gpu", keywords = "graphics utilization load clock current minimum maximum frequency")
            component(R.string.comp_gpu, "graphics overlay")
        }
        if (bus?.hasPrimaryReading == true) {
            val primaryLabel = if (bus.isVote) R.string.tab_ddr else bus.memoryTabLabel()
            component(primaryLabel, "DRAM DDR MIF memory hw clock transfer rate bandwidth overlay")
        }
        bus?.clocks.orEmpty().forEach { clock ->
            val title = when (clock.domain) {
                Bus.ClockDomain.LLCC -> R.string.dashboard_llcc
                Bus.ClockDomain.L3 -> R.string.dashboard_l3
                Bus.ClockDomain.L3_1 -> R.string.dashboard_l3_secondary
                Bus.ClockDomain.INT -> R.string.internal_bus_clock
                Bus.ClockDomain.CCI -> R.string.cci_clock
            }
            component(title, "memory hw interconnect clock frequency overlay")
        }
        if (ufsHosts.any { it.liveClockPaths.isNotEmpty() }) {
            component(R.string.dashboard_ufs, "ufs storage clock frequency memory hw overlay")
        }
        if (swaps.any { "zram" in it }) monitor(MonitorPage.MEMORY, R.string.tab_zram, "ZRAM", keywords = "swap compressed ram")
        if (swaps.any { "vbswap" in it }) monitor(MonitorPage.MEMORY, R.string.vbswap_title, "VBSWAP", keywords = "swap ram")
        if (swaps.any { "zram" !in it && "vbswap" !in it }) monitor(MonitorPage.MEMORY, R.string.swap_title, "SWAP", keywords = "swap ram")
        if (hasZswap) monitor(MonitorPage.MEMORY, R.string.zswap_cache_title, "zswap", keywords = "cache ram swap")
        if (bus != null || hasStorage) page(MonitorPage.DRAM_IO)
        if (bus != null) {
            val title = when {
                bus.dataRatePath != null -> label(R.string.dram_transfer_rate)
                bus.isBandwidth -> label(R.string.ddr_bandwidth_vote_title)
                bus.isMif -> label(R.string.mif_clock_title)
                bus.isVote -> label(R.string.ddr_clock_vote)
                else -> app.getString(R.string.chart_bus_freq, bus.name)
            }
            if (bus.hasPrimaryReading) {
                val page = MonitorPage.DRAM_IO
                entries += SearchEntry(title, SearchCategory.BUS, SearchLanding(LiveMonitor, page.preferenceId, "bus"),
                    "${label(R.string.live_monitor)} / ${label(page.label)}",
                    path = bus.dataRatePath ?: bus.currentPaths.singleOrNull(),
                    keywords = "dram ddr memory current frequency bus")
            }
            for (clock in bus.clocks) {
                val title = when (clock.domain) {
                    Bus.ClockDomain.LLCC -> if (clock.bandwidth) R.string.llcc_bandwidth_vote else R.string.llcc_clock_vote
                    Bus.ClockDomain.L3 -> if (clock.bandwidth) R.string.l3_bandwidth_vote else R.string.l3_clock_vote
                    Bus.ClockDomain.L3_1 -> R.string.l3_secondary_vote
                    Bus.ClockDomain.INT -> R.string.internal_bus_clock
                    Bus.ClockDomain.CCI -> R.string.cci_clock
                }
                monitor(MonitorPage.DRAM_IO, title, clock.domain.name, keywords = "interconnect current frequency", category = SearchCategory.BUS)
            }
        }
        if (hasStorage) monitor(MonitorPage.DRAM_IO, R.string.chart_io, "storage", keywords = "read write storage throughput busy disk", category = SearchCategory.IO)
        if (thermalProfile != null) {
            entries += SearchEntry(thermalProfile.label, SearchCategory.PROFILES,
                SearchLanding(Profiles, tab = 0, anchor = "THERMAL"), label(R.string.profile_new_title),
                path = thermalProfile.path, keywords = "thermal performance profile")
        }
    }.entries
}

internal fun AppGraph.deviceSettingEntries(monitoring: Boolean, hasKernelConfig: Boolean): List<SearchEntry> =
    Catalog(this).apply {
        if (monitoring) {
            rows(SearchCategory.BATTERY, BatterySettings, R.string.battery_monitor_settings, R.string.battery_background_settings)
        }
        if (hasKernelConfig) rows(SearchCategory.TOOLS, Flasher, R.string.nav_flasher,
            R.string.flash_daily_check, R.string.flash_kernel_updates)
    }.entries
