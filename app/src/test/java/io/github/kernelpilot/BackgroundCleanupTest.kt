package io.github.kernelpilot

import io.github.kernelpilot.kernel.BackgroundCleanup
import io.github.kernelpilot.kernel.BackgroundCleanup.App
import io.github.kernelpilot.kernel.BackgroundCleanup.Card
import io.github.kernelpilot.kernel.CleanupCounts
import org.junit.Assert.*
import org.junit.Test

class BackgroundCleanupTest {
    private val ownUid = 110123
    private val keep = setOf("pilot", "home", "keyboard", "android", "com.android.systemui")
    private val apps = mutableListOf(App(ownUid, 1, setOf("pilot"), false))
    private val tasks = mutableListOf<Card>()
    private val closed = mutableListOf<String>()
    private val removed = mutableListOf<Int>()

    private open inner class Manager : BackgroundCleanup.Manager {
        override fun processes() = apps.toList()
        override fun recents(user: Int): List<Card> {
            assertEquals(1, user)
            return tasks.toList()
        }

        override fun close(pkg: String, user: Int) {
            assertEquals(1, user)
            closed.add(pkg)
            apps.removeAll { pkg in it.packages }
        }

        override fun remove(id: Int) {
            removed.add(id)
            tasks.removeAll { it.id == id }
        }
    }

    private fun cleanup(manager: Manager = Manager()) = BackgroundCleanup.run(manager, ownUid, keep)

    @Test fun onlyCachedAppsAndInactiveCardsFromTheCallingProfileAreCleared() {
        apps.addAll(listOf(
            App(110124, 2, setOf("game"), true),
            App(110124, 3, setOf("game"), true),
            App(110125, 4, setOf("music"), false),
            App(110125, 5, setOf("shared.uid"), true),
            App(110126, 6, setOf("keyboard"), true),
            App(110127, 7, setOf("home"), true),
            App(110128, 8, setOf("visible"), true),
            App(110129, 9, setOf("com.android.systemui"), true),
            App(101000, 10, setOf("system"), true),
            App(10130, 11, setOf("another.profile"), true),
            App(ownUid, 12, setOf("own.service"), true),
            App(110130, 13, emptySet(), true),
            App(110130, 14, setOf("unknown.uid"), true),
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
        ))

        assertEquals(CleanupCounts(2, 2), cleanup())
        assertEquals(listOf("game"), closed)
        assertEquals(listOf(21, 22), removed)
    }

    @Test fun newReassignedVisibleAndNowActiveTasksStayInRecents() {
        apps.add(App(110124, 2, setOf("cached"), true))
        tasks.add(Card(1, 20, setOf("switch"), false))
        tasks.add(Card(1, 21, setOf("previous"), false))
        tasks.add(Card(1, 22, setOf("download"), false))
        val manager = object : Manager() {
            override fun close(pkg: String, user: Int) {
                super.close(pkg, user)
                tasks[0] = tasks[0].copy(visible = true)
                tasks[1] = tasks[1].copy(packages = setOf("new"))
                tasks.add(Card(1, 23, setOf("another"), false))
                apps.add(App(110125, 3, setOf("download"), false))
            }
        }
        assertEquals(CleanupCounts(1, 0), cleanup(manager))
        assertTrue(removed.isEmpty())
    }

    @Test fun anUnavailableRecentsApiDoesNotPreventBackgroundCleanup() {
        apps.add(App(110124, 2, setOf("game"), true))
        val manager = object : Manager() {
            override fun recents(user: Int): List<Card> = throw SecurityException()
        }
        assertEquals(CleanupCounts(1, null), cleanup(manager))
    }

    @Test fun requestsAreNotCountedAsResults() {
        apps.add(App(110124, 2, setOf("game"), true))
        tasks.add(Card(1, 21, setOf("game"), false))
        val ignored = object : Manager() {
            override fun close(pkg: String, user: Int) = Unit
            override fun remove(id: Int) = Unit
        }
        assertEquals(CleanupCounts(0, 0), cleanup(ignored))
        val denied = object : Manager() {
            override fun close(pkg: String, user: Int) = throw SecurityException()
            override fun remove(id: Int) = throw SecurityException()
        }
        assertEquals(CleanupCounts(null, null), cleanup(denied))
    }

    @Test fun missingCallerInProcessSnapshotAbortsBeforeModifyingAnything() {
        apps.clear()
        apps.add(App(110124, 2, setOf("cached"), true))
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
