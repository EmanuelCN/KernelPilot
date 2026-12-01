package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * System property editor. The modern system partition is read-only (dm-verity), so the
 * build.prop file is never edited; values are changed at runtime with `resetprop` (shipped by
 * Magisk, KernelSU and APatch) and re-applied on boot when the user opts in. Without
 * resetprop only non-ro properties can change through `setprop`.
 */
object Props {
    private val nameRe = Regex("^[A-Za-z0-9_.\\-:@]{1,255}$")

    fun validName(n: String) = nameRe.matches(n)
    private fun safeValue(v: String) = !v.contains('\n') && !v.contains('\u0000')

    suspend fun list(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder("getprop").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            Parse.getprop(text).sortedBy { it.first }
        }.getOrDefault(emptyList())
    }

    suspend fun resetpropPath(priv: Privileged): String? {
        val r = priv.run("for p in \$(command -v resetprop) /data/adb/magisk/resetprop /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop; do [ -x \"\$p\" ] && { echo \"\$p\"; break; }; done; true")
        return r.out.firstOrNull { it.isNotBlank() }
    }

    sealed interface Result { data object Ok : Result; data class Error(val msg: String) : Result }

    suspend fun set(io: KernelIo, name: String, value: String): Result {
        if (!validName(name)) return Result.Error("Invalid property name")
        if (!safeValue(value)) return Result.Error("Value must be a single line")
        if (!io.priv.ensure()) return Result.Error("Root access unavailable")
        val tool = resetpropPath(io.priv)
        val script = if (tool != null) "${q(tool)} ${q(name)} ${q(value)}"
        else if (name.startsWith("ro.")) return Result.Error("resetprop not found; read-only properties cannot be changed")
        else "setprop ${q(name)} ${q(value)}"
        val r = io.priv.run(script)
        if (!r.ok) return Result.Error(r.error)
        val back = withContext(Dispatchers.IO) {
            runCatching { ProcessBuilder("getprop", name).start().inputStream.bufferedReader().readText().trim() }.getOrNull()
        }
        return if (back == value) Result.Ok else Result.Error("Property reads back as \"${back ?: "?"}\"")
    }

    suspend fun delete(io: KernelIo, name: String): Result {
        if (!validName(name)) return Result.Error("Invalid property name")
        val tool = resetpropPath(io.priv) ?: return Result.Error("resetprop is required to delete properties")
        val r = io.priv.run("${q(tool)} -d ${q(name)}")
        return if (r.ok) Result.Ok else Result.Error(r.error)
    }
}
