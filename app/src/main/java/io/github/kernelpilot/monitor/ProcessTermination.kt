package io.github.kernelpilot.monitor

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Process
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Processes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ProcessTermination(private val context: Context, private val root: Privileged) {
    suspend fun canKill(row: Processes.Row): Boolean = withContext(Dispatchers.IO) {
        root.isRoot && runCatching { owner(row) }.getOrNull() != null
    }

    suspend fun kill(row: Processes.Row): Result = withContext(Dispatchers.IO) {
        if (!root.isRoot || runCatching { owner(row) }.getOrNull() == null) return@withContext Result.Protected
        val uid = row.uid ?: return@withContext Result.Protected
        val r = onLane(Lane.INTERACTIVE) { root.run(killScript(row, uid)) }
        when (r.code) {
            0 -> Result.Signalled
            3 -> Result.Changed
            else -> Result.Failed(r.error)
        }
    }

    private fun owner(row: Processes.Row): String? {
        val uid = row.uid ?: return null
        if (!isCandidate(row, Process.myUid(), Process.myPid())) return null
        val pm = context.packageManager
        val name = pm.getPackagesForUid(uid)?.singleOrNull() ?: return null
        val info = pm.getApplicationInfo(name, 0)
        if (context.packageName == name || info.uid != uid ||
            info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            !matchesPackage(row.name, name, info.processName)) return null
        val homes = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
        if (homes.any { it.activityInfo.packageName == name }) return null
        val keyboards = context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList ?: return null
        if (keyboards.any { it.packageName == name }) return null
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK) ?: return null
        return name.takeUnless { accessibility.any { it.resolveInfo.serviceInfo.packageName == name } }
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
            return row.pid > 1 && row.pid != appPid && row.startTicks > 0 &&
                uid != appUid && uid / 100_000 == appUid / 100_000 && uid % 100_000 in 10_000..19_999 &&
                row.state != "Z" && row.state != "X" && row.state != "x" && row.category == Processes.Category.USER_APP
        }

        internal fun matchesPackage(command: String, pkg: String, process: String?): Boolean =
            command == pkg || command.startsWith("$pkg:") || command == process

        /** Validate argv, current credentials and /proc start time in the shell immediately before signalling. */
        internal fun killScript(row: Processes.Row, uid: Int): String = """
            (
            cd /proc/${row.pid} || exit 3
            cmd=$(tr '\000' '\n' < cmdline | head -n 1) || exit 3
            [ "${'$'}cmd" = ${q(row.name)} ] || exit 3
            matched=
            while read -r name real effective saved fs rest; do
                if [ "${'$'}name" = Uid: ]; then
                    [ "${'$'}real:${'$'}effective:${'$'}saved:${'$'}fs" = '$uid:$uid:$uid:$uid' ] || exit 3
                    matched=1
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
