package app.doubao.wedged.webview

import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewLease
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class SurfacePoolTest {
    private val pool = SurfacePool<SurfaceOwner>()
    private val alive = mutableSetOf<SurfaceOwner>()
    private val protected = mutableSetOf<SurfaceOwner>()
    private var peak = 0

    private fun acquire(id: String, role: SurfaceRole = SurfaceRole.Tab, profile: String = "personal"): WebViewLease? {
        val owner = SurfaceOwner(profile, id, role)
        return pool.acquire(owner, protected::contains, { assertTrue(alive.remove(it)) }) { lease, previous ->
            assertNull(pool.current(lease.slot))
            if (previous == null) assertTrue(alive.add(owner)) else assertEquals(owner, previous)
            peak = maxOf(peak, alive.size)
            lease.owner
        }
    }

    @Test fun allRolesShareThreeSlotsDestroyingLruBeforeConstruction() {
        val first = acquire("tab")!!
        val second = acquire("pwa", SurfaceRole.Pwa)!!
        val third = acquire("background", SurfaceRole.ExtensionBackground)!!
        pool.touch(first)
        val popup = acquire("popup", SurfaceRole.ExtensionPopup)!!
        assertEquals(second.slot, popup.slot)
        assertFalse(pool.isCurrent(second))
        assertEquals(third.slot, acquire("devtools", SurfaceRole.DevTools)!!.slot)
        assertEquals(3, peak)
        assertTrue(pool.isCurrent(first))
        assertEquals(alive, pool.live().toSet())
    }

    @Test fun activeAndAudibleOwnersAreSkippedAndAllProtectedDefers() {
        protected += acquire("active")!!.owner
        protected += acquire("audible")!!.owner
        val cold = acquire("cold")!!
        val panel = acquire("inspector", SurfaceRole.DevTools)!!
        assertEquals(cold.slot, panel.slot)
        protected += panel.owner
        assertNull(acquire("new"))
        assertEquals(protected, alive)
        assertEquals(3, peak)
    }

    @Test fun neverReuseAcrossProfileOrKeepTwoBackgroundHosts() {
        val old = acquire("bg", SurfaceRole.ExtensionBackground)!!
        val fresh = acquire("bg", SurfaceRole.ExtensionBackground, "work")!!
        assertEquals(old.slot, fresh.slot)
        assertEquals(1, peak)
        assertEquals(setOf(fresh.owner), alive)
        assertFalse(pool.isCurrent(old))
        assertTrue(pool.isCurrent(fresh))
    }

    @Test fun staleCallbackAndReleaseCannotReachReacquiredOrRecycledOwner() {
        val old = acquire("same")!!
        var delivered = 0
        val callback = { if (pool.isCurrent(old)) delivered++ }
        callback()
        val fresh = acquire("same")!!
        assertTrue(fresh.generation > old.generation)
        assertEquals(old.slot, fresh.slot)
        callback()
        pool.remove(old) { fail("stale teardown") }
        assertTrue(pool.isCurrent(fresh))
        pool.remove(fresh) {
            assertFalse(pool.isCurrent(fresh))
            alive.remove(it)
        }
        val recycled = acquire("new")!!
        callback()
        assertEquals(1, delivered)
        assertEquals(recycled.slot, old.slot)
        assertFalse(pool.isCurrent(fresh))
    }

    @Test fun reservationSurvivesReentrantFactoryAndFailedTeardown() {
        protected += acquire("a")!!.owner
        protected += acquire("b")!!.owner
        pool.acquire(SurfaceOwner("personal", "c", SurfaceRole.Tab), protected::contains, {}) { lease, _ ->
            assertNull(acquire("reentrant"))
            lease.owner
        }
        assertThrows(IllegalStateException::class.java) {
            pool.acquire(SurfaceOwner("personal", "d", SurfaceRole.Tab), protected::contains,
                { error("destroy failed") }) { lease, _ -> lease.owner }
        }
        assertNull(acquire("would-be fourth"))
    }

    @Test fun deadlineIsSharedByAllViewsAndWorkers() {
        var now = 1000L
        val budget = CleanupBudget(Long.MAX_VALUE) { now }
        assertEquals(500L, budget.remaining())
        for (cost in listOf(120L, 180L, 160L)) now += cost
        assertEquals(40L, budget.remaining())
        now += 40L
        assertEquals(0L, budget.remaining())
        now += 1
        assertEquals(0L, budget.remaining())
        assertEquals(9L, CleanupBudget(now + 9) { now }.remaining())
        assertEquals(0L, CleanupBudget(now - 1) { now }.remaining())
    }

    @Test fun hungWorkersCannotForceAnUnboundedJoin() = runBlocking {
        val workers = List(3) { Job() }
        val start = System.nanoTime()
        val budget = CleanupBudget(35L) { (System.nanoTime() - start) / 1_000_000 }
        try {
            withTimeout(500L) { budget.await(workers) }
            assertTrue(workers.all { it.isActive })
            assertTrue(budget.remaining() <= 1L)
        } finally {
            workers.forEach { it.cancel() }
        }
    }

    @Test fun staleShownTabIsEvictedWhenSwitchingTabsInFullThreeSlotPool() {
        data class SimulatedSurface(
            val lease: WebViewLease,
            var isShown: Boolean,
            var audible: Boolean = false,
            var tabAudible: Boolean = false,
        )

        val surfacePool = SurfacePool<SimulatedSurface>()
        val evicted = mutableListOf<String>()
        var activeTabId: String? = "tab-1"

        fun isProtected(surface: SimulatedSurface): Boolean = isSurfaceProtected(
            owner = surface.lease.owner,
            activeTabId = activeTabId,
            visible = surface.isShown,
            audible = surface.audible,
            tabAudible = surface.tabAudible,
        )

        fun acquireSimulated(
            id: String,
            role: SurfaceRole = SurfaceRole.Tab,
            shown: Boolean = false,
            audible: Boolean = false,
        ): WebViewLease? = surfacePool.acquire(
            owner = SurfaceOwner("personal", id, role),
            protected = ::isProtected,
            destroy = { evicted += it.lease.owner.id },
        ) { lease, _ ->
            SimulatedSurface(lease, isShown = shown, audible = audible)
        }

        val audibleTab = acquireSimulated("tab-audible", SurfaceRole.Tab, shown = false, audible = true)!!
        val devTools = acquireSimulated("devtools", SurfaceRole.DevTools, shown = true)!!
        val tab1 = acquireSimulated("tab-1", SurfaceRole.Tab, shown = true)!!

        // While tab-1 is active, all three slots are legitimately protected.
        assertNull(acquireSimulated("tab-blocked", SurfaceRole.Tab))

        // Switch activeTabId to tab-2 BEFORE Compose unmounts tab-1 (tab-1 still has isShown == true).
        activeTabId = "tab-2"
        assertTrue(checkNotNull(surfacePool.get(tab1)).isShown)
        assertFalse(isProtected(checkNotNull(surfacePool.get(tab1))))

        val tab2 = acquireSimulated("tab-2", SurfaceRole.Tab, shown = true)
        assertNotNull("Deselected tab with stale isShown=true must not deadlock 3-slot acquisition", tab2)
        assertEquals(tab1.slot, tab2!!.slot)
        assertEquals(listOf("tab-1"), evicted)
        assertTrue(surfacePool.isCurrent(audibleTab))
        assertTrue(surfacePool.isCurrent(devTools))
        assertFalse(surfacePool.isCurrent(tab1))

        // Rapidly switching again to tab-3 while tab-2 is still mounted also evicts tab-2 cleanly.
        activeTabId = "tab-3"
        val tab3 = acquireSimulated("tab-3", SurfaceRole.Tab, shown = true)
        assertNotNull(tab3)
        assertEquals(tab2.slot, tab3!!.slot)
        assertEquals(listOf("tab-1", "tab-2"), evicted)
    }

    @Test fun protectionSemanticsRespectEachSurfaceRole() {
        fun owner(role: SurfaceRole, id: String = "item") = SurfaceOwner("personal", id, role)

        // Tab: protected only by activeTabId or audio, never by stale view visibility.
        assertTrue(isSurfaceProtected(owner(SurfaceRole.Tab, "t1"), activeTabId = "t1", visible = false, audible = false))
        assertFalse(isSurfaceProtected(owner(SurfaceRole.Tab, "t1"), activeTabId = "t2", visible = true, audible = false))
        assertTrue(isSurfaceProtected(owner(SurfaceRole.Tab, "t1"), activeTabId = "t2", visible = false, audible = true))
        assertTrue(
            isSurfaceProtected(
                owner(SurfaceRole.Tab, "t1"),
                activeTabId = "t2",
                visible = false,
                audible = false,
                tabAudible = true,
            ),
        )

        // Pwa: protected when visible or audible.
        assertTrue(isSurfaceProtected(owner(SurfaceRole.Pwa), activeTabId = null, visible = true, audible = false))
        assertTrue(isSurfaceProtected(owner(SurfaceRole.Pwa), activeTabId = null, visible = false, audible = true))
        assertFalse(isSurfaceProtected(owner(SurfaceRole.Pwa), activeTabId = null, visible = false, audible = false))

        // ExtensionPopup & DevTools: protected strictly while visible.
        assertTrue(isSurfaceProtected(owner(SurfaceRole.ExtensionPopup), activeTabId = "item", visible = true, audible = false))
        assertFalse(isSurfaceProtected(owner(SurfaceRole.ExtensionPopup), activeTabId = "item", visible = false, audible = true))
        assertTrue(isSurfaceProtected(owner(SurfaceRole.DevTools), activeTabId = "item", visible = true, audible = false))
        assertFalse(isSurfaceProtected(owner(SurfaceRole.DevTools), activeTabId = "item", visible = false, audible = true))

        // ExtensionBackground: never protected by view.isShown so pool contention can evict it.
        assertFalse(isSurfaceProtected(owner(SurfaceRole.ExtensionBackground), activeTabId = "item", visible = true, audible = true))
        assertFalse(isSurfaceProtected(owner(SurfaceRole.ExtensionBackground), activeTabId = null, visible = false, audible = false))
    }
}
