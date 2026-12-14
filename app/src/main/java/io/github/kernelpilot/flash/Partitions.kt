package io.github.kernelpilot.flash

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

data class Partition(val name: String, val slot: String, val path: String, val size: Long) {
    /** "boot_a" or "boot" on non-A/B devices. */
    val fullName get() = name + slot
}

data class PartitionLayout(
    val byNameDir: String,
    val abDevice: Boolean,
    val virtualAb: Boolean,
    val activeSlot: String,
    val partitions: List<Partition>,
) {
    val inactiveSlot get() = when (activeSlot) { "_a" -> "_b"; "_b" -> "_a"; else -> "" }
    fun find(name: String, slot: String) = partitions.firstOrNull { it.name == name && it.slot == slot }
}

/**
 * Partition discovery. Kernel-related partitions only; logical (dynamic) partitions such as
 * vendor_dlkm are intentionally out of scope for writing. Paths come from the device's own
 * by-name links, never from guesses.
 */
object Partitions {
    val KERNEL_PARTS = listOf("boot", "init_boot", "vendor_boot", "vendor_kernel_boot", "dtbo", "recovery")
    /** Readable for backup, never flashed by this app (verified boot settings). */
    val BACKUP_ONLY = setOf("vbmeta", "vbmeta_system", "dtb")

    fun prop(name: String): String = runCatching {
        ProcessBuilder("getprop", name).start().inputStream.bufferedReader().readText().trim()
    }.getOrDefault("")

    suspend fun discover(priv: Privileged): PartitionLayout? = withContext(Dispatchers.IO) {
        if (!priv.ensure()) return@withContext null
        val slot = prop("ro.boot.slot_suffix").ifEmpty {
            prop("ro.boot.slot").takeIf { it == "a" || it == "b" }?.let { "_$it" }.orEmpty()
        }
        val ab = slot.isNotEmpty() || prop("ro.build.ab_update") == "true"
        val vab = prop("ro.virtual_ab.enabled") == "true"
        val slots = if (ab) listOf("_a", "_b") else listOf("")
        val names = (KERNEL_PARTS + BACKUP_ONLY).flatMap { name -> slots.map { name + it } } +
            listOf("recovery", "dtb").takeIf { ab }.orEmpty()
        val boot = q("boot$slot")
        val result = onLane(Lane.DISCOVERY) {
            priv.run("""
                kp_dir=
                kp_find_partitions() {
                    for dir; do
                        if [ -e "${'$'}dir"/$boot ] || [ -e "${'$'}dir/boot" ]; then
                            kp_dir=${'$'}dir
                            return 0
                        fi
                    done
                    return 1
                }
                kp_find_partitions /dev/block/by-name /dev/block/bootdevice/by-name ||
                    kp_find_partitions ${'$'}(find /dev/block/platform -maxdepth 4 -type d -name by-name 2>/dev/null)
                if [ -n "${'$'}kp_dir" ]; then
                    echo "${'$'}kp_dir"
                    kp_sizes() (
                        names=""
                        for name in ${names.joinToString(" ")}; do
                            [ -e "${'$'}kp_dir/${'$'}name" ] || continue
                            names="${'$'}names ${'$'}name"
                            set -- "${'$'}@" "${'$'}kp_dir/${'$'}name"
                        done
                        [ "${'$'}#" -gt 0 ] || return
                        # Resolve links together. Never pair a partial result with partition names.
                        count=${'$'}#
                        paths=${'$'}(readlink -f "${'$'}@" 2>/dev/null) || paths=""
                        set -- ${'$'}paths
                        [ "${'$'}#" = "${'$'}count" ] || set --
                        for name in ${'$'}names; do
                            if [ "${'$'}#" -gt 0 ] &&
                                read -r sectors 2>/dev/null < "/sys/class/block/${'$'}{1##*/}/size"; then
                                echo "${'$'}name sectors:${'$'}sectors"
                            else
                                echo "${'$'}name ${'$'}(blockdev --getsize64 "${'$'}kp_dir/${'$'}name" 2>/dev/null)"
                            fi
                            if [ "${'$'}#" -gt 0 ]; then shift; fi
                        done
                    )
                    kp_sizes
                fi
                true
            """.trimIndent())
        }
        if (!result.ok) return@withContext null
        val dir = result.out.firstOrNull()?.takeIf { it.isNotBlank() } ?: return@withContext null
        val parts = result.out.drop(1).mapNotNull { line ->
            val full = line.substringBefore(' ')
            val raw = line.substringAfter(' ', "").trim()
            // Kernel block sizes are in 512-byte sectors. Android shell arithmetic can be 32-bit.
            val size = if (raw.startsWith("sectors:")) raw.substringAfter(':').toLongOrNull()?.times(512L)
                else raw.toLongOrNull()
            val s = slots.firstOrNull { it.isNotEmpty() && full.endsWith(it) } ?: ""
            size?.takeIf { it > 0 }?.let { Partition(full.removeSuffix(s), s, "$dir/$full", it) }
        }
        PartitionLayout(dir, ab, vab, slot, parts)
    }
}

/**
 * Binary-safe streaming through a dedicated `su -c` process: block device contents never pass
 * through the line-based shell. Used for backups (read) and flashing (write).
 */
object RootStream {
    /** How a root command is started; tests substitute the host shell. */
    @Volatile internal var launcher = listOf("su", "-c")

    private fun start(command: String) = ProcessBuilder(launcher + command)

    /** Runs [command] to completion with no stdin and output discarded; returns its exit code. */
    fun run(command: String): Int {
        val p = start(command).redirectErrorStream(true).start()
        try {
            p.outputStream.close()
            p.inputStream.use { i -> val buf = ByteArray(4096); while (i.read(buf) >= 0) Unit }
            return p.waitFor()
        } finally { p.destroy() }
    }

    fun <T> read(command: String, consume: (InputStream) -> T): T {
        val p = start("($command) 2>/dev/null").start()
        try {
            p.outputStream.close()
            val result = p.inputStream.use(consume)
            val code = p.waitFor()
            if (code != 0) throw java.io.IOException("Command failed with exit code $code")
            return result
        } finally { p.destroy() }
    }

    fun write(command: String, produce: (OutputStream) -> Unit): String {
        val p = start(command).redirectErrorStream(true).start()
        try {
            p.outputStream.use(produce)
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            if (code != 0) throw java.io.IOException(out.ifBlank { "Command failed with exit code $code" })
            return out
        } finally { p.destroy() }
    }
}
