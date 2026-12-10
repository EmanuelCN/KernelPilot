package io.github.kernelpilot.monitor

import android.content.Context
import android.os.Process
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Processes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ProcessTermination(private val context: Context, private val root: Privileged) {
    suspend fun canKill(row: Processes.Row): Boolean = withContext(Dispatchers.IO) {
        root.isRoot && isKillable(row)
    }

    suspend fun kill(row: Processes.Row): Result = withContext(Dispatchers.IO) {
        if (!root.isRoot || !isKillable(row)) return@withContext Result.Protected
        val uid = row.uid ?: return@withContext Result.Protected
        val r = onLane(Lane.INTERACTIVE) { root.run(killScript(row, uid)) }
        when (r.code) {
            0 -> Result.Signalled
            3 -> Result.Changed
            else -> Result.Failed(r.error)
        }
    }

    private fun isKillable(row: Processes.Row): Boolean {
        if (!isCandidate(row, Process.myUid(), Process.myPid())) return false
        val own = context.packageName
        return row.name != own && !row.name.startsWith("$own:")
    }

    sealed interface Result {
        data object Protected : Result
        data object Changed : Result
        data object Signalled : Result
        data class Failed(val reason: String) : Result
    }

    companion object {
        internal fun isCandidate(row: Processes.Row, appUid: Int, appPid: Int): Boolean {
            val uid = row.uid ?: return false
            val isKernelThread = row.pid == 2 || row.parentPid == 2 ||
                (row.name.startsWith("[") && row.name.endsWith("]"))
            return row.pid > 1 && row.pid != appPid && !isKernelThread && row.startTicks > 0 &&
                uid != appUid && row.state != "Z" && row.state != "X" && row.state != "x"
        }

        internal fun matchesPackage(command: String, pkg: String, process: String?): Boolean =
            command == pkg || command.startsWith("$pkg:") || command == process

        /** Validate argv, current credentials and /proc start time in the shell immediately before signalling. */
        internal fun killScript(row: Processes.Row, uid: Int): String = """
            (
            cd /proc/${row.pid} || exit 3
            cmd=$(tr '\000' '\n' < cmdline | head -n 1)
            if [ -n "${'$'}cmd" ]; then
                [ "${'$'}cmd" = ${q(row.name)} ] || exit 3
            fi
            matched=
            while read -r name real effective saved fs rest; do
                if [ "${'$'}name" = Uid: ]; then
                    if [ "${'$'}real" = '$uid' ] || [ "${'$'}effective" = '$uid' ]; then
                        matched=1
                    fi
                    break
                fi
            done < status
            [ "${'$'}matched" = 1 ] || exit 3
            IFS= read -r stat < stat || [ -n "${'$'}stat" ] || exit 3
            set -- ${'$'}{stat##*) }
            [ "${'$'}{20}" = '${row.startTicks}' ] && [ "${'$'}1" != Z ] && [ "${'$'}1" != X ] || exit 3
            kill -KILL ${row.pid}
            )
        """.trimIndent()
    }
}
