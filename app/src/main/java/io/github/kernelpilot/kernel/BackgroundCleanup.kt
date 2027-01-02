package io.github.kernelpilot.kernel

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.view.inputmethod.InputMethodManager
import androidx.annotation.Keep
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only counts processes and tasks that disappeared from a second framework snapshot. */
internal data class CleanupCounts(val processes: Int?, val cards: Int?)

internal object BackgroundCleanup {
    data class Installed(val uid: Int, val pkg: String, val system: Boolean)
    data class App(val uid: Int, val pid: Int, val packages: Set<String>, val importance: Int) {
        val foreground get() = importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
    data class Card(val user: Int, val id: Int, val packages: Set<String>, val visible: Boolean)

    interface Manager {
        fun processes(): List<App>
        fun recents(user: Int): List<Card>
        fun close(pkg: String, uid: Int)
        fun remove(id: Int)
    }

    const val USER_RANGE = 100_000

    // Android also assigns ordinary app UIDs to preinstalled packages. Protect
    // the whole UID if stopping it could affect a system or exempt package.
    fun userApps(installed: List<Installed>, ownUid: Int, keep: Set<String>): Map<String, Int> =
        installed.groupBy { it.uid }.filter { (uid, packages) ->
            uid / USER_RANGE == ownUid / USER_RANGE && uid != ownUid && uid % USER_RANGE in 10_000..19_999 &&
                packages.none { it.system || it.pkg in keep }
        }.values.flatten().associate { it.pkg to it.uid }

    fun run(manager: Manager, ownUid: Int, allowed: Map<String, Int>): CleanupCounts {
        val user = ownUid / USER_RANGE
        fun snapshot() = manager.processes().filter { it.uid / USER_RANGE == user }.also { apps ->
            check(apps.any { it.uid == ownUid })
        }
        fun cards() = manager.recents(user).filter { it.user == user && it.id >= 0 }
        fun protected(apps: List<App>, tasks: List<Card>?) = buildSet {
            for (app in apps) {
                if (app.foreground || app.packages.none { allowed[it] == app.uid }) {
                    add(app.uid)
                }
            }
            tasks.orEmpty().filter { it.visible }.forEach { it.packages.mapNotNullTo(this, allowed::get) }
        }

        val original = runCatching { cards() }.getOrNull()
        val before = snapshot()
        val excluded = protected(before, original)
        val candidates = before.filter { it.uid !in excluded }
        val packages = candidates.flatMapTo(linkedSetOf()) { app ->
            app.packages.filter { allowed[it] == app.uid }
        }
        // Capture task IDs before stopping apps. Android may remove some of
        // their cards itself, while others can outlive every process.
        val targets = original?.filter { card ->
            !card.visible && card.packages.isNotEmpty() &&
                card.packages.all { it in allowed && allowed[it] !in excluded }
        }
        var closed = true
        for (pkg in packages) {
            if (runCatching { manager.close(pkg, allowed.getValue(pkg)) }.isFailure) closed = false
        }

        val removed = if (targets == null) null else runCatching {
            val current = cards()
            val blocked = protected(snapshot(), current)
            val previous = targets.associateBy { it.id }
            var complete = true
            for (card in current) {
                val prior = previous[card.id] ?: continue
                if (card.visible || card.packages.isEmpty() || !prior.packages.containsAll(card.packages) ||
                    prior.packages.any { allowed[it] in blocked }) continue
                if (runCatching { manager.remove(card.id) }.isFailure) complete = false
            }
            val remaining = cards().mapTo(HashSet()) { it.id }
            targets.count { it.id !in remaining }.takeIf { complete || it > 0 }
        }.getOrNull()
        val exited = runCatching {
            val live = snapshot().mapTo(HashSet()) { it.uid to it.pid }
            candidates.count { (it.uid to it.pid) !in live }.takeIf { closed || it > 0 }
        }.getOrNull()
        return CleanupCounts(exited, removed)
    }

    suspend fun request(context: Context, root: Privileged): CleanupCounts = withContext(Dispatchers.IO) {
        val keep = linkedSetOf(context.packageName, "android", "com.android.systemui")
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        context.packageManager.resolveActivity(home, 0)?.activityInfo?.packageName?.let(keep::add)
        context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList?.forEach { keep.add(it.packageName) }
        val uid = Process.myUid()
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        val installed = context.packageManager.getInstalledApplications(0).map {
            Installed(it.uid, it.packageName, it.flags and systemFlags != 0)
        }
        val allowed = userApps(installed, uid, keep)
        if (allowed.isEmpty()) return@withContext CleanupCounts(0, 0)
        val command = "CLASSPATH=${q(context.packageCodePath)} /system/bin/app_process /system/bin " +
            "${MemoryCleanupHelper::class.java.name} $uid " +
            allowed.entries.joinToString(" ") { (pkg, id) -> q("$id:$pkg") }
        val result = root.runLong(command, timeoutMs = 20_000)
        if (result.ok) parse(result.out) else CleanupCounts(null, null)
    }

    fun parse(lines: List<String>): CleanupCounts {
        val values = lines.singleOrNull { it.startsWith("KP_CLEAN ") }?.split(' ')
        if (values == null || values.size != 3) return CleanupCounts(null, null)
        fun count(i: Int) = values[i].toIntOrNull()?.takeIf { it >= 0 }
        return CleanupCounts(count(1), count(2))
    }
}

/** Runs in a short-lived root app_process. Only aggregate counts go back to the app. */
@Keep
internal object MemoryCleanupHelper {
    @JvmStatic
    fun main(args: Array<String>) {
        val uid = args.firstOrNull()?.toIntOrNull() ?: return
        if (Process.myUid() != 0 || uid < 10_000 || args.size < 2) return
        val allowed = args.drop(1).associate { it.substringAfter(':') to it.substringBefore(':').toInt() }
        val counts = BackgroundCleanup.run(AndroidTasks(), uid, allowed)
        println("KP_CLEAN ${counts.processes ?: -1} ${counts.cards ?: -1}")
    }

    private class AndroidTasks : BackgroundCleanup.Manager {
        // Use the interface declared by Android's getter. Its Binder proxy can be private.
        private class Service(type: String, getter: String = "getService") {
            private val method = Class.forName("android.app.$type").getMethod(getter)
            val api: Class<*> = method.returnType
            val instance: Any = requireNotNull(method.invoke(null))
        }

        private val activity = if (Build.VERSION.SDK_INT >= 26) Service("ActivityManager")
            else Service("ActivityManagerNative", "getDefault")
        private val tasks by lazy { if (Build.VERSION.SDK_INT >= 29) Service("ActivityTaskManager") else activity }
        private val stop by lazy {
            try { activity.api.getMethod("stopAppForUser", String::class.java, Integer.TYPE) }
            catch (_: NoSuchMethodException) { null }
        }
        private val killUid by lazy { activity.api.getMethod("killUid", Integer.TYPE, Integer.TYPE, String::class.java) }
        private val remove by lazy { tasks.api.getMethod("removeTask", Integer.TYPE) }

        override fun processes(): List<BackgroundCleanup.App> {
            val running = activity.api.getMethod("getRunningAppProcesses").invoke(activity.instance) as List<*>
            return running.map {
                val process = it as ActivityManager.RunningAppProcessInfo
                BackgroundCleanup.App(process.uid, process.pid, process.pkgList?.toSet().orEmpty(), process.importance)
            }
        }

        override fun close(pkg: String, uid: Int) {
            // Android 13's Task Manager stops services without putting the
            // package in the force-stopped state. Older releases can kill by UID.
            val user = uid / BackgroundCleanup.USER_RANGE
            val method = stop
            if (method != null) method.invoke(activity.instance, pkg, user)
            else killUid.invoke(activity.instance, uid % BackgroundCleanup.USER_RANGE, user, "RAM cleanup")
        }

        override fun recents(user: Int): List<BackgroundCleanup.Card> {
            val result = requireNotNull(tasks.api.getMethod("getRecentTasks", Integer.TYPE, Integer.TYPE, Integer.TYPE)
                .invoke(tasks.instance, 256, 0, user))
            // Some Android versions declare the public getter on a package-private base class.
            val getter = result.javaClass.getMethod("getList")
            if (!java.lang.reflect.Modifier.isPublic(getter.declaringClass.modifiers)) getter.isAccessible = true
            val recent = getter.invoke(result) as List<*>
            val info = ActivityManager.RecentTaskInfo::class.java
            val owner = info.getField("userId")
            val legacyId = if (Build.VERSION.SDK_INT < 29) info.getField("persistentId") else null
            val visibility = listOf("isVisible", "isVisibleRequested", "isFocused").mapNotNull { name ->
                try { info.getField(name) } catch (_: NoSuchFieldException) { null }
            }
            return recent.map {
                val task = it as ActivityManager.RecentTaskInfo
                val packages = setOfNotNull(task.baseIntent.component?.packageName, task.baseActivity?.packageName,
                    task.topActivity?.packageName, task.origActivity?.packageName)
                // persistentId also identifies cards whose process has already exited.
                val id = if (Build.VERSION.SDK_INT >= 29) task.taskId else requireNotNull(legacyId).getInt(task)
                BackgroundCleanup.Card(owner.getInt(task), id, packages, visibility.any { it.getBoolean(task) })
            }
        }

        override fun remove(id: Int) {
            check(remove.invoke(tasks.instance, id) == true)
        }
    }
}
