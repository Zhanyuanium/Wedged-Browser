package app.doubao.wedged.core

import app.doubao.wedged.BuildConfig
import org.junit.Assert.*
import org.junit.Test

class ContractsTest {
    @Test fun slotReuseAndProfileChangesInvalidateCallbacks() {
        val owner = SurfaceOwner("personal", "tab", SurfaceRole.Tab)
        val lease = WebViewLease(owner, 2, 1)
        assertTrue(lease.matches(lease.copy()))
        assertFalse(lease.matches(null))
        assertFalse(lease.matches(lease.copy(generation = 2)))
        assertFalse(lease.matches(lease.copy(owner = owner.copy(profile = "work"))))
        assertFalse(lease.matches(lease.copy(owner = owner.copy(id = "another"))))
        assertThrows(IllegalArgumentException::class.java) { WebViewLease(owner, 3, 1) }
    }

    @Test fun repeatRebasesButReversalKeepsExactOffset() {
        val flight = FlightState(MotionTrack.Tabs, "a", "b", "c", 0.72f, 1, 1)
        assertEquals("c", flight.targetId)
        assertEquals(-0.28f, flight.offsetOnGrab(1), 0.0001f)
        assertEquals(0.72f, flight.offsetOnGrab(-1), 0f)
        assertThrows(IllegalArgumentException::class.java) { flight.copy(flightTarget = 2) }
        assertThrows(IllegalArgumentException::class.java) { flight.copy(nextId = null) }
    }

    @Test fun sourceSetMatchesBuildFlags() {
        assertEquals(BuildConfig.STORE_COMPLIANT, Distribution.localImportsOnly)
        assertEquals(BuildConfig.FLAVOR == "directDist", BuildConfig.DIRECT_DIST)
        assertNotEquals(BuildConfig.DIRECT_DIST, BuildConfig.STORE_COMPLIANT)
    }
}
