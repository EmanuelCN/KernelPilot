package io.github.kernelpilot

import io.github.kernelpilot.kernel.KernelModules
import io.github.kernelpilot.kernel.KernelModules.Status
import io.github.kernelpilot.kernel.Processes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModulesAndProcessesTest {
    @Test fun moduleInventoryChecksCapabilitiesAndReferences() {
        val snapshot = KernelModules.parse(listOf(
            "L\treadable", "L\twlan 812 1 consumer, Live 0x0", "L\tspare 4096 0 - Live 0x0",
            "K\t0", "C\t0000000000010000", "T\trmmod", "T\tinsmod",
            "I\t/vendor_dlkm/lib/modules/modules.dep", "D\tquery.ko: wlan.ko",
            "F\t/vendor_dlkm/lib/modules/query.ko",
            "I\t/system_dlkm/lib/modules/modules.builtin", "D\tkernel/drivers/core.ko",
        ))
        val byName = snapshot.modules.associateBy { it.name }
        assertEquals(Status.BUILT_IN, byName.getValue("core").status)
        assertEquals(Status.LOADED, byName.getValue("wlan").status)
        assertEquals(listOf("consumer"), byName.getValue("wlan").loaded?.holders)
        assertFalse(snapshot.canUnload(byName.getValue("wlan")))
        assertTrue(snapshot.canUnload(byName.getValue("spare")))
        assertEquals(KernelModules.LoadPlan.Insert(listOf("/vendor_dlkm/lib/modules/query.ko")),
            snapshot.loadPlan(byName.getValue("query")))
        assertFalse(snapshot.copy(writesAllowed = false).canUnload(byName.getValue("spare")))
    }

    @Test fun moduleFiltersDistinguishIndexedDependenciesFromActiveReferences() {
        val snapshot = KernelModules.parse(listOf(
            "L\treadable", "K\t0", "C\t10000", "T\trmmod",
            "L\tused 200 2 consumer, Live 0x0", "L\tspare 300 0 - Live 0x0",
            "L\tgoing 100 0 - Unloading 0x0",
            "I\t/vendor/lib/modules/modules.dep", "D\tspare.ko:", "D\tquery.ko: used.ko",
            "F\t/vendor/lib/modules/spare.ko", "F\t/vendor/lib/modules/query.ko", "F\t/vendor/lib/modules/unindexed.ko",
        ))
        val any = KernelModules.Presence.ANY
        val with = KernelModules.Presence.WITH
        val without = KernelModules.Presence.WITHOUT
        fun matching(status: Status?, dependencies: KernelModules.Presence, refs: KernelModules.Presence,
            unloadable: Boolean, order: KernelModules.Sort) =
            snapshot.matching("", status, dependencies, refs, unloadable, order).map { it.name }
        assertEquals(listOf("query"), matching(Status.AVAILABLE, with, without, false, KernelModules.Sort.NAME))
        assertEquals(emptyList<String>(), matching(Status.AVAILABLE, without, without, false, KernelModules.Sort.NAME))
        assertEquals(listOf("used"), matching(Status.LOADED, any, with, false, KernelModules.Sort.REFERENCES))
        assertEquals(listOf("spare"), matching(null, without, without, true, KernelModules.Sort.NAME))
        assertEquals(listOf("spare", "used", "going"), matching(Status.LOADED, any, any, false, KernelModules.Sort.SIZE))
        assertEquals(listOf("going", "spare", "used", "query", "unindexed"),
            matching(null, any, any, false, KernelModules.Sort.LOADED_FIRST))
    }

    @Test fun compressedModulePlansPreserveDependenciesAndBlocklist() {
        val snapshot = KernelModules.parse(listOf(
            "L\treadable", "K\t0", "C\t10000", "T\tinsmod", "T\txz",
            "I\t/vendor_dlkm/lib/modules/modules.dep",
            "D\tmain.ko.xz: /system_dlkm/lib/modules/base.ko",
            "F\t/vendor_dlkm/lib/modules/main.ko.xz", "F\t/system_dlkm/lib/modules/base.ko",
        ))
        val module = snapshot.modules.first { it.name == "main" }
        assertEquals(KernelModules.LoadPlan.Insert(listOf("/system_dlkm/lib/modules/base.ko", "/vendor_dlkm/lib/modules/main.ko.xz")),
            snapshot.loadPlan(module))
        assertNull(snapshot.copy(commands = setOf("insmod")).loadPlan(module))
        assertNull(snapshot.copy(blocklist = setOf("base")).loadPlan(module))
    }

    @Test fun processClassificationUsesSharedUidAndIdentityEvidence() {
        val packages = listOf(Processes.Package("app.user", "app.user", false), Processes.Package("app.system", null, true))
        fun classify(line: String) = Processes.classify(requireNotNull(Processes.parseIdentity(line)), packages)

        assertEquals(Processes.Category.USER_APP, classify("12 10120 app.user:worker"))
        assertEquals(Processes.Category.SYSTEM_APP, classify("13 10120 app.system"))
        assertEquals(Processes.Category.SHARED_APP, classify("14 10120 app.other"))
        assertEquals(Processes.Category.NATIVE, classify("15 1000 surfaceflinger"))
        assertEquals(Processes.Category.UNKNOWN, Processes.classify(Processes.Identity(16, 99000, "isolated:worker"), emptyList()))
        assertTrue(Processes.Filter.APPS.accepts(Processes.Category.SHARED_APP))
        assertFalse(Processes.Filter.SYSTEM_APPS.accepts(Processes.Category.SHARED_APP))
    }

    @Test fun sortingIsIndependentAndTiesUsePid() {
        val rows = listOf(
            Processes.Row(90, "a", 0f, 8, 1, "S", null, null),
            Processes.Row(70, "b", 2f, 1, 1, "R", null, null),
            Processes.Row(20, "c", 0f, 8, 1, "S", null, null),
        )
        assertEquals(listOf(70, 20, 90), rows.sortedWith(Processes.Sort.CPU_HIGH.order()).map { it.pid })
        assertEquals(listOf(20, 90, 70), rows.sortedWith(Processes.Sort.CPU_LOW.order()).map { it.pid })
        assertEquals(listOf(20, 90, 70), rows.sortedWith(Processes.Sort.RAM_HIGH.order()).map { it.pid })
        assertEquals(listOf(70, 20, 90), rows.sortedWith(Processes.Sort.RAM_LOW.order()).map { it.pid })
    }
}
