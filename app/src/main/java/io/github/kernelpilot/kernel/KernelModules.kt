package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.SHELL_PRINT_LINE
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object KernelModules {
    enum class Status { LOADED, AVAILABLE, BUILT_IN }
    enum class Presence {
        ANY, WITH, WITHOUT;

        fun matches(present: Boolean?): Boolean = when (this) {
            ANY -> true
            WITH -> present == true
            WITHOUT -> present == false
        }
    }
    enum class Sort { NAME, SIZE, REFERENCES, LOADED_FIRST }

    data class Loaded(val bytes: Long?, val refs: Int?, val holders: List<String>, val state: String?)
    data class Module(
        val name: String, val status: Status, val loaded: Loaded? = null,
        val file: String? = null, val dependencies: List<String> = emptyList(),
    )
    data class Inventory(
        val modules: List<Module>,
        val moduleListReadable: Boolean,
        val writesAllowed: Boolean,
        val commands: Set<String>,
        val androidModprobe: Boolean,
        val kmod: Boolean,
        val indexes: Map<String, List<String>>,
        val indexDirectories: List<String>,
        val blocklist: Set<String>,
        val needsConfiguration: Set<String>,
        val duplicates: Set<String>,
    ) {
        fun hasIndexedDependencies(module: Module): Boolean = module.file in indexes

        fun matching(
            query: String, status: Status?, dependencies: Presence, references: Presence, unloadableOnly: Boolean, sort: Sort,
        ): List<Module> {
            val search = query.trim()
            val order = when (sort) {
                Sort.NAME -> compareBy<Module> { it.name }
                Sort.SIZE -> compareByDescending<Module> { it.loaded?.bytes ?: -1L }.thenBy { it.name }
                Sort.REFERENCES -> compareByDescending<Module> { it.loaded?.refs ?: -1 }.thenBy { it.name }
                Sort.LOADED_FIRST -> compareBy<Module> { it.status != Status.LOADED }.thenBy { it.name }
            }
            return modules.asSequence().filter { module ->
                (status == null || module.status == status) &&
                    (module.name.contains(search, ignoreCase = true) || module.file?.contains(search, ignoreCase = true) == true) &&
                    dependencies.matches(module.dependencies.isNotEmpty().takeIf { hasIndexedDependencies(module) }) &&
                    references.matches(activeReferences(module)) &&
                    (!unloadableOnly || canUnload(module))
            }.sortedWith(order).toList()
        }

        private fun activeReferences(module: Module): Boolean? {
            val loaded = module.loaded
            return when {
                loaded?.holders?.isNotEmpty() == true -> true
                loaded?.refs != null -> loaded.refs > 0
                moduleListReadable && module.status == Status.AVAILABLE -> false
                else -> null
            }
        }

        fun canUnload(module: Module): Boolean =
            writesAllowed && "rmmod" in commands && module.loaded?.let {
                it.state == "Live" && it.refs == 0 && it.holders.isEmpty()
            } == true

        fun loadPlan(module: Module): LoadPlan? {
            if (!writesAllowed || module.status != Status.AVAILABLE || module.name in blocklist) return null
            val file = module.file ?: return null
            if (module.name in duplicates) return null
            val indexed = file in indexes
            val allUncompressed = !compressed(file) && module.dependencies.all { name ->
                if (name in duplicates) return@all false
                modules.firstOrNull { it.name == name }?.let { it.status != Status.AVAILABLE || !compressed(it.file.orEmpty()) } == true
            }
            if (indexed && allUncompressed && androidModprobe) {
                return LoadPlan.Probe(indexDirectories.flatMap { listOf("-d", it) } + listOf("-b", "--", module.name))
            }
            if (indexed && allUncompressed && kmod && file.startsWith("/lib/modules/")) {
                return LoadPlan.Probe(listOf("-b", "--", module.name))
            }
            if ("insmod" !in commands) return null
            val byName = modules.associateBy { it.name }
            val pending = LinkedHashSet<String>()
            val visiting = HashSet<String>()
            fun add(name: String): Boolean {
                val entry = byName[name] ?: return false
                if (entry.status != Status.AVAILABLE) return true
                if (name in pending) return true
                val path = entry.file ?: return false
                if (name in blocklist || name in needsConfiguration || name in duplicates ||
                    compressed(path) && decompressor(path) !in commands || !visiting.add(name)) return false
                if (!entry.dependencies.all(::add)) return false
                visiting.remove(name)
                pending += name
                return true
            }
            if (!add(module.name)) return null
            return LoadPlan.Insert(pending.map { byName.getValue(it).file!! })
        }
    }

    sealed interface LoadPlan {
        data class Probe(val arguments: List<String>) : LoadPlan
        data class Insert(val files: List<String>) : LoadPlan
    }

    private val moduleFile = Regex("([A-Za-z0-9_-]+)\\.ko(?:\\.(?:gz|xz|zst))?")
    private val moduleName = Regex("[A-Za-z0-9_][A-Za-z0-9_-]*")
    private fun normalize(name: String) = name.replace('-', '_')
    private fun fromFile(path: String): String? =
        moduleFile.matchEntire(path.substringAfterLast('/'))?.groupValues?.get(1)?.let(::normalize)
    private fun compressed(path: String) = decompressor(path) != null
    private fun decompressor(path: String) = when {
        path.endsWith(".ko.gz") -> "gzip"
        path.endsWith(".ko.xz") -> "xz"
        path.endsWith(".ko.zst") -> "zstd"
        else -> null
    }

    private val inventoryScript = SHELL_PRINT_LINE + """
        if [ -r /proc/modules ]; then
          kp_line "L	readable"
          while IFS= read -r row; do kp_line "L	${'$'}row"; done < /proc/modules
        fi
        disabled=
        if IFS= read -r disabled < /proc/sys/kernel/modules_disabled || [ -n "${'$'}disabled" ]; then
          kp_line "K	${'$'}disabled"
        fi
        while read -r key cap rest; do
          case "${'$'}key" in CapEff:) kp_line "C	${'$'}cap"; break;; esac
        done < /proc/self/status
        for command in modprobe insmod rmmod gzip xz zstd; do
          if command -v "${'$'}command" >/dev/null 2>&1; then kp_line "T	${'$'}command"; fi
        done
        if command -v modprobe >/dev/null 2>&1; then
          help=${'$'}(modprobe --help 2>&1)
          case "${'$'}help" in *--dirname*--show-depends*|*'-d: Load modules from DIR'*) printf 'M\tandroid\n';; esac
          case "${'$'}help" in *--set-version*) printf 'M\tkmod\n';; esac
        fi
        seen='|'
        for base in /vendor/lib/modules /odm/lib/modules /system/lib/modules /product/lib/modules /system_ext/lib/modules /lib/modules /vendor_dlkm/lib/modules /odm_dlkm/lib/modules /system_dlkm/lib/modules; do
          root=${'$'}(cd "${'$'}base" 2>/dev/null && pwd -P) || continue
          case "${'$'}seen" in *"|${'$'}root|"*) continue;; esac
          seen="${'$'}seen${'$'}root|"
          find "${'$'}root" -maxdepth 5 -type f \( -name '*.ko' -o -name '*.ko.gz' -o -name '*.ko.xz' -o -name '*.ko.zst' -o -name modules.dep -o -name modules.builtin -o -name modules.blocklist -o -name modules.options -o -name modules.softdep \) 2>/dev/null |
          while IFS= read -r path; do
            case "${'$'}{path##*/}" in
              modules.dep|modules.builtin|modules.blocklist|modules.options|modules.softdep)
                kp_line "I	${'$'}path"
                if [ -r "${'$'}path" ]; then
                  while IFS= read -r row || [ -n "${'$'}row" ]; do kp_line "D	${'$'}row"; done < "${'$'}path"
                fi;;
              *) kp_line "F	${'$'}path";;
            esac
          done
        done
    """.trimIndent()

    fun parse(lines: List<String>): Inventory {
        val loaded = LinkedHashMap<String, Loaded>()
        val files = linkedSetOf<String>()
        val indexes = LinkedHashMap<String, List<String>>()
        val directories = linkedSetOf<String>()
        val builtIn = linkedSetOf<String>()
        val blocklist = linkedSetOf<String>()
        val configured = linkedSetOf<String>()
        val tools = linkedSetOf<String>()
        var index = ""
        var readable = false
        var unlocked = false
        var capable = false
        var android = false
        var kmod = false
        for (line in lines) {
            val text = line.substringAfter('\t', "")
            when (line.substringBefore('\t')) {
                "L" -> {
                    if (text == "readable") {
                        readable = true
                        continue
                    }
                    val cols = text.split(whitespace)
                    val name = cols.firstOrNull()?.takeIf(moduleName::matches) ?: continue
                    loaded[normalize(name)] = Loaded(cols.getOrNull(1)?.toLongOrNull(), cols.getOrNull(2)?.toIntOrNull(),
                        cols.getOrNull(3).orEmpty().split(',').filter(moduleName::matches).map(::normalize), cols.getOrNull(4))
                }
                "K" -> unlocked = text == "0"
                "C" -> capable = (text.toULongOrNull(16) ?: 0uL) and (1uL shl 16) != 0uL
                "T" -> tools += text
                "M" -> if (text == "android") android = true else if (text == "kmod") kmod = true
                "F" -> if (fromFile(text) != null) files += text
                "I" -> {
                    index = text
                    if (index.endsWith("/modules.dep")) directories += index.substringBeforeLast('/')
                }
                "D" -> when (index.substringAfterLast('/')) {
                    "modules.dep" -> {
                        val path = text.substringBefore(':').trim()
                        if (':' !in text || fromFile(path) == null) continue
                        val resolved = if (path.startsWith('/')) path else index.substringBeforeLast('/') + "/" + path.removePrefix("./")
                        indexes[resolved] = text.substringAfter(':').trim().split(whitespace).mapNotNull(::fromFile)
                    }
                    "modules.builtin" -> fromFile(text.trim())?.let { builtIn += it }
                    "modules.blocklist", "modules.options", "modules.softdep" -> {
                        val tokens = text.trim().split(whitespace)
                        val name = tokens.getOrNull(1)?.takeIf(moduleName::matches)?.let(::normalize) ?: continue
                        when (tokens[0]) {
                            "blacklist", "blocklist" -> blocklist += name
                            "options", "softdep" -> configured += name
                        }
                    }
                }
            }
        }
        val filesByName = files.groupBy { fromFile(it)!! }
        val entries = (loaded.keys + filesByName.keys + builtIn).map { name ->
            val file = filesByName[name]?.firstOrNull()
            val live = loaded[name]
            val status = when {
                live != null -> Status.LOADED
                name in builtIn -> Status.BUILT_IN
                else -> Status.AVAILABLE
            }
            Module(name, status, live, file, indexes[file].orEmpty())
        }.sortedWith(compareBy<Module> { it.status }.thenBy { it.name })
        return Inventory(entries, readable, readable && unlocked && capable, tools, android, kmod, indexes, directories.toList(),
            blocklist, configured, filesByName.filterValues { it.size > 1 }.keys)
    }

    private val whitespace = Regex("\\s+")

    class Repository(private val priv: Privileged) {
        private val operations = Mutex()

        suspend fun scan(): Inventory = onLane(Lane.DISCOVERY) {
            val result = priv.run(inventoryScript, timeoutMs = 8_000)
            check(result.ok) { result.error }
            parse(result.out)
        }

        suspend fun change(name: String, unload: Boolean): Inventory = operations.withLock {
            val inventory = scan()
            val module = inventory.modules.firstOrNull { it.name == name } ?: error("Module is no longer present")
            val script = if (unload) {
                check(inventory.canUnload(module)) { "Module is in use or unloading is unavailable" }
                "rmmod ${q(module.name)}"
            } else {
                when (val plan = inventory.loadPlan(module)) {
                    is LoadPlan.Probe -> "modprobe " + plan.arguments.joinToString(" ", transform = ::q)
                    is LoadPlan.Insert -> insertionScript(plan.files)
                    null -> error("Module cannot be loaded with the available tools and metadata")
                }
            }
            val result = priv.runLong(script, timeoutMs = 30_000)
            check(result.ok) { result.error }
            val refreshed = scan()
            check(refreshed.moduleListReadable) { "The kernel did not report its updated module list" }
            val loaded = refreshed.modules.any { it.name == name && it.status == Status.LOADED }
            check(loaded != unload) { "The kernel did not report the requested state" }
            refreshed
        }

        private fun insertionScript(files: List<String>): String {
            val inserts = files.joinToString("\n") { file ->
                val reader = decompressor(file)
                if (reader == null) "insmod ${q(file)} || exit $?"
                else "$reader -dc ${q(file)} > \"\$tmp/module.ko\" && insmod \"\$tmp/module.ko\" || exit $?"
            }
            if (files.none(::compressed)) return inserts
            return """
                umask 077
                tmp=${'$'}(mktemp -d /data/local/tmp/kernelpilot-module.XXXXXXXX) || exit ${'$'}?
                trap 'rm -f "${'$'}tmp/module.ko"; rmdir "${'$'}tmp"' EXIT
                $inserts
            """.trimIndent()
        }
    }
}
