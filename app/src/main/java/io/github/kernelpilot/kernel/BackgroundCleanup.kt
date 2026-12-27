package io.github.kernelpilot.kernel

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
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
    data class App(val uid: Int, val pid: Int, val packages: Set<String>, val cached: Boolean)
    data class Card(val user: Int, val id: Int, val packages: Set<String>, val visible: Boolean)

    interface Manager {
        fun processes(): List<App>
        fun recents(user: Int): List<Card>
        fun close(pkg: String, user: Int)
        fun remove(id: Int)
    }

    private const val USER_RANGE = 100_000

    /** Do not touch another profile, the current app, or packages hosting live services. */
    fun run(manager: Manager, ownUid: Int, keep: Set<String>): CleanupCounts {
        val user = ownUid / USER_RANGE
        fun snapshot() = manager.processes().filter { it.uid / USER_RANGE == user }.also { apps ->
            // A restricted/empty process list cannot establish that an app is inactive.
            check(apps.any { it.uid == ownUid })
        }
        fun protected(apps: List<App>) = buildSet {
            addAll(keep)
            val active = apps.filter { !it.cached || it.uid == ownUid || it.uid % USER_RANGE !in 10_000..19_999 ||
                it.packages.isEmpty() || it.packages.any(keep::contains) }.mapTo(HashSet()) { it.uid }
            apps.filter { it.uid in active }.forEach { addAll(it.packages) }
        }

        fun cards() = manager.recents(user).filter { it.user == user && it.id >= 0 }
        val original = runCatching { cards() }.getOrNull()
        val before = snapshot()
        val excluded = protected(before) + original.orEmpty().filter { it.visible }.flatMap { it.packages }
        val candidates = before.filter { it.cached && it.packages.isNotEmpty() && it.packages.none(excluded::contains) }
        val packages = candidates.flatMapTo(linkedSetOf()) { it.packages }
        // Android checks process priority again at the time of each request.
        var closed = true
        for (pkg in packages) {
            if (runCatching { manager.close(pkg, user) }.isFailure) closed = false
        }

        // Dead apps also leave cards behind. Never sweep a new or newly visible
        // task if the user switches apps during cleanup.
        val removed = if (original == null) null else runCatching {
            val current = cards()
            val blocked = excluded + protected(snapshot()) + current.filter { it.visible }.flatMap { it.packages }
            val previous = original.associateBy { it.id }
            val targets = current.filter { card ->
                val prior = previous[card.id]
                prior != null && !prior.visible && !card.visible && card.packages.isNotEmpty() &&
                    card.packages.all { it in prior.packages } && prior.packages.none(blocked::contains)
            }.mapTo(linkedSetOf()) { it.id }
            var complete = true
            for (id in targets) {
                if (runCatching { manager.remove(id) }.isFailure) complete = false
            }
            val remaining = cards().mapTo(HashSet()) { it.id }
            targets.count { it !in remaining }.takeIf { complete || it > 0 }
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
        val command = "CLASSPATH=${q(context.packageCodePath)} /system/bin/app_process /system/bin " +
            "${MemoryCleanupHelper::class.java.name} ${Process.myUid()} " + keep.joinToString(" ") { q(it) }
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
        val counts = BackgroundCleanup.run(AndroidTasks(), uid, args.drop(1).toSet())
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
        private val kill by lazy { activity.api.getMethod("killBackgroundProcesses", String::class.java, Integer.TYPE) }
        private val remove by lazy { tasks.api.getMethod("removeTask", Integer.TYPE) }
        private val cachedImportance = if (Build.VERSION.SDK_INT >= 26)
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED else 400 // IMPORTANCE_BACKGROUND on Android 7

        override fun processes(): List<BackgroundCleanup.App> {
            val running = activity.api.getMethod("getRunningAppProcesses").invoke(activity.instance) as List<*>
            return running.map {
                val process = it as ActivityManager.RunningAppProcessInfo
                BackgroundCleanup.App(process.uid, process.pid, process.pkgList?.toSet().orEmpty(),
                    process.importance >= cachedImportance)
            }
        }

        override fun close(pkg: String, user: Int) {
            kill.invoke(activity.instance, pkg, user)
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
