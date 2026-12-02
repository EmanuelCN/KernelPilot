package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Runtime properties are read through getprop and changed through the existing root shell. */
internal object Props {
    private val nameRe = Regex("^[A-Za-z0-9_.:@][A-Za-z0-9_.\\-:@]{0,254}$")

    fun validName(name: String) = nameRe.matches(name)
    fun validNewName(name: String) =
        validName(name) && !name.startsWith('.') && !name.endsWith('.') && ".." !in name

    fun validValue(value: String) = value.none { it == '\n' || it == '\r' || it == '\u0000' }

    suspend fun list(): Map<String, String> = withContext(Dispatchers.IO) {
        Parse.getprop(getprop()).toMap()
    }

    /** Absent and present-but-empty properties both print a blank line for a single-key lookup. */
    suspend fun read(name: String): String? = withContext(Dispatchers.IO) {
        val value = getprop(name).removeSuffix("\n")
        value.ifEmpty { Parse.getprop(getprop()).firstOrNull { it.first == name }?.second }
    }

    private fun getprop(vararg args: String): String {
        val process = ProcessBuilder("getprop", *args).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0) throw IOException("Could not read system properties")
        return output
    }

    private suspend fun resetpropPath(priv: Privileged): String? {
        val result = priv.run("for p in \$(command -v resetprop) /data/adb/magisk/resetprop /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop; do [ -x \"\$p\" ] && { echo \"\$p\"; break; }; done; true")
        return result.out.firstOrNull { it.isNotBlank() }
    }

    sealed interface Result {
        data object Ok : Result
        data class Error(val msg: String) : Result
    }

    /** A null value means delete. The caller verifies the exact resulting value or absence. */
    suspend fun write(io: KernelIo, name: String, value: String?): Result {
        if (value != null && !validValue(value)) return Result.Error("Value must be a single line")
        if (!io.priv.ensure()) return Result.Error("Root access unavailable")
        val tool = resetpropPath(io.priv)
        val script = when {
            tool != null && value == null -> "${q(tool)} -d ${q(name)}"
            tool != null -> "${q(tool)} ${q(name)} ${q(checkNotNull(value))}"
            value == null -> return Result.Error("resetprop is required to delete properties")
            name.startsWith("ro.") -> return Result.Error("resetprop is required to change read-only properties")
            else -> "setprop ${q(name)} ${q(value)}"
        }
        val result = io.priv.run(script)
        return if (result.ok) Result.Ok else Result.Error(result.error)
    }
}
