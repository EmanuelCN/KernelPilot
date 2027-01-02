package io.github.kernelpilot

import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
import io.github.kernelpilot.kernel.BackgroundCleanup
import io.github.kernelpilot.kernel.BackgroundCleanup.App
import io.github.kernelpilot.kernel.BackgroundCleanup.Card
import io.github.kernelpilot.kernel.BackgroundCleanup.Installed
import io.github.kernelpilot.kernel.CleanupCounts
import org.junit.Assert.*
import org.junit.Test

class BackgroundCleanupTest {
    private val ownUid = 110123
    private val keep = setOf("pilot", "home", "keyboard", "android", "com.android.systemui")
    private val apps = mutableListOf(App(ownUid, 1, setOf("pilot"), IMPORTANCE_FOREGROUND))
    private val tasks = mutableListOf<Card>()
    private val closed = mutableListOf<String>()
    private val removed = mutableListOf<Int>()

    private open inner class Manager : BackgroundCleanup.Manager {
        override fun processes() = apps.toList()
        override fun recents(user: Int): List<Card> {
            assertEquals(1, user)
            return tasks.toList()
        }

        override fun close(pkg: String, uid: Int) {
            assertEquals(allowed.getValue(pkg), uid)
            closed.add(pkg)
            apps.removeAll { pkg in it.packages }
        }

        override fun remove(id: Int) {
            removed.add(id)
            tasks.removeAll { it.id == id }
        }
    }

    private val allowed = BackgroundCleanup.userApps(listOf(
        Installed(ownUid, "pilot", false),
        Installed(ownUid, "own.service", false),
        Installed(110124, "game", false),
        Installed(110125, "music", false),
        Installed(110125, "shared.uid", false),
        Installed(110126, "keyboard", false),
        Installed(110127, "home", false),
        Installed(110128, "visible", false),
        Installed(110129, "com.android.systemui", false),
        Installed(101000, "system", false),
        Installed(10130, "another.profile", false),
        Installed(110130, "unknown.uid", false),
        Installed(110131, "preinstalled", true),
        Installed(110131, "shares.system", false),
        Installed(110132, "exited", false),
        Installed(110133, "com.instagram.android", false),
        Installed(110134, "switch", false),
        Installed(110135, "previous", false),
        Installed(110136, "download", false),
        Installed(110137, "another", false),
    ), ownUid, keep)

    private fun cleanup(manager: Manager = Manager()) = BackgroundCleanup.run(manager, ownUid, allowed)

    @Test fun onlyBackgroundUserAppsAndTheirInactiveCardsAreCleared() {
        apps.addAll(listOf(
            App(110124, 2, setOf("game"), IMPORTANCE_CACHED),
            App(110124, 3, setOf("game"), IMPORTANCE_CACHED),
            App(110125, 4, setOf("music"), IMPORTANCE_FOREGROUND),
            App(110125, 5, setOf("shared.uid"), IMPORTANCE_CACHED),
            App(110126, 6, setOf("keyboard"), IMPORTANCE_CACHED),
            App(110127, 7, setOf("home"), IMPORTANCE_CACHED),
            App(110128, 8, setOf("visible"), IMPORTANCE_CACHED),
            App(110129, 9, setOf("com.android.systemui"), IMPORTANCE_CACHED),
            App(101000, 10, setOf("system"), IMPORTANCE_CACHED),
            App(10130, 11, setOf("another.profile"), IMPORTANCE_CACHED),
            App(ownUid, 12, setOf("own.service"), IMPORTANCE_CACHED),
            App(110130, 13, emptySet(), IMPORTANCE_CACHED),
            App(110130, 14, setOf("unknown.uid"), IMPORTANCE_CACHED),
            App(110131, 15, setOf("preinstalled"), IMPORTANCE_CACHED),
            App(110131, 16, setOf("shares.system"), IMPORTANCE_CACHED),
        ))
        tasks.addAll(listOf(
            Card(1, 21, setOf("game"), false),
            Card(1, 22, setOf("exited"), false),
            Card(1, 23, setOf("shared.uid"), false),
            Card(1, 24, setOf("exited", "music"), false),
            Card(1, 25, setOf("visible"), true),
            Card(0, 26, setOf("another.profile"), false),
            Card(1, 27, emptySet(), false),
            Card(1, -1, setOf("invalid"), false),
            Card(1, 28, setOf("pilot"), false),
            Card(1, 29, setOf("android"), false),
            Card(1, 30, setOf("preinstalled"), false),
            Card(1, 31, setOf("shares.system"), false),
            Card(1, 32, setOf("keyboard"), false),
        ))

        assertEquals(CleanupCounts(2, 2), cleanup())
        assertEquals(listOf("game"), closed)
        assertEquals(listOf(21, 22), removed)
    }

    @Test fun backgroundServiceAndMultipleInstagramCardsAreClearedEvenWhenAndroidRemovesOneItself() {
        val pkg = "com.instagram.android"
        apps.add(App(110133, 2, setOf(pkg), IMPORTANCE_FOREGROUND_SERVICE))
        apps.add(App(110133, 3, setOf(pkg), IMPORTANCE_CACHED))
        tasks.add(Card(1, 20, setOf(pkg), false))
        tasks.add(Card(1, 21, setOf(pkg), false))
        val manager = object : Manager() {
            override fun close(pkg: String, uid: Int) {
                super.close(pkg, uid)
                tasks.removeAt(0)
            }
        }
        assertEquals(CleanupCounts(2, 2), cleanup(manager))
        assertEquals(listOf(pkg), closed)
        assertEquals(listOf(21), removed)
        assertTrue(tasks.isEmpty())
    }

    @Test fun aSurvivingBackgroundProcessDoesNotProtectItsCard() {
        apps.add(App(110133, 2, setOf("com.instagram.android"), IMPORTANCE_SERVICE))
        tasks.add(Card(1, 20, setOf("com.instagram.android"), false))
        val manager = object : Manager() {
            override fun close(pkg: String, uid: Int) = Unit
        }
        assertEquals(CleanupCounts(0, 1), cleanup(manager))
        assertTrue(tasks.isEmpty())
    }

    @Test fun newReassignedVisibleAndNowForegroundTasksStayInRecents() {
        apps.add(App(110124, 2, setOf("game"), IMPORTANCE_CACHED))
        tasks.add(Card(1, 20, setOf("switch"), false))
        tasks.add(Card(1, 21, setOf("previous"), false))
        tasks.add(Card(1, 22, setOf("download"), false))
        val manager = object : Manager() {
            override fun close(pkg: String, uid: Int) {
                super.close(pkg, uid)
                tasks[0] = tasks[0].copy(visible = true)
                tasks[1] = tasks[1].copy(packages = setOf("new"))
                tasks.add(Card(1, 23, setOf("another"), false))
                apps.add(App(110136, 3, setOf("download"), IMPORTANCE_FOREGROUND))
            }
        }
        assertEquals(CleanupCounts(1, 0), cleanup(manager))
        assertTrue(removed.isEmpty())
    }

    @Test fun anUnavailableRecentsApiDoesNotPreventBackgroundCleanup() {
        apps.add(App(110124, 2, setOf("game"), IMPORTANCE_CACHED))
        val manager = object : Manager() {
            override fun recents(user: Int): List<Card> = throw SecurityException()
        }
        assertEquals(CleanupCounts(1, null), cleanup(manager))
    }

    @Test fun requestsAreNotCountedAsResults() {
        apps.add(App(110124, 2, setOf("game"), IMPORTANCE_CACHED))
        tasks.add(Card(1, 21, setOf("game"), false))
        val ignored = object : Manager() {
            override fun close(pkg: String, uid: Int) = Unit
            override fun remove(id: Int) = Unit
        }
        assertEquals(CleanupCounts(0, 0), cleanup(ignored))
        val denied = object : Manager() {
            override fun close(pkg: String, uid: Int) = throw SecurityException()
            override fun remove(id: Int) = throw SecurityException()
        }
        assertEquals(CleanupCounts(null, null), cleanup(denied))
    }

    @Test fun missingCallerInProcessSnapshotAbortsBeforeModifyingAnything() {
        apps.clear()
        apps.add(App(110124, 2, setOf("game"), IMPORTANCE_CACHED))
        tasks.add(Card(1, 20, setOf("task"), false))
        assertThrows(IllegalStateException::class.java) { cleanup() }
        assertTrue(closed.isEmpty())
        assertTrue(removed.isEmpty())
    }

    @Test fun onlyOneWellFormedHelperReportIsAccepted() {
        assertEquals(CleanupCounts(2, 1), BackgroundCleanup.parse(listOf("log", "KP_CLEAN 2 1")))
        assertEquals(CleanupCounts(null, 0), BackgroundCleanup.parse(listOf("KP_CLEAN -1 0")))
        assertEquals(CleanupCounts(null, null), BackgroundCleanup.parse(listOf("KP_CLEAN 2 1", "KP_CLEAN 3 2")))
        assertEquals(CleanupCounts(null, null), BackgroundCleanup.parse(listOf("KP_CLEAN 2")))
        assertEquals(CleanupCounts(null, null), BackgroundCleanup.parse(listOf("KP_CLEAN 2 4 extra")))
    }
}
