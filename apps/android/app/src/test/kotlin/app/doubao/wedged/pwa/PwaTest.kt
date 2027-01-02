package app.doubao.wedged.pwa

import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class PwaTest {
    private fun samplePwaLease(slot: Int = 1, generation: Long = 1L) =
        WebViewLease(SurfaceOwner("Wedged", "pwa-1", SurfaceRole.Pwa), slot, generation)

    @Test fun adaptivePwaIconFillsFull108dpBleedWithoutWhiteFrameAndKeepsCoreIn66dpSafeCircle() {
        // 1. Rounded gradient monogram-style icon with transparent corners (alpha == 0 at corners)
        val size = 256
        val monogram = IntArray(size * size)
        val cx = size / 2.0
        val cy = size / 2.0
        for (y in 0 until size) {
            val rBg = 0x1E + (y * 16) / size
            val gBg = 0x56 + (y * 28) / size
            val bBg = 0xB8 - (y * 20) / size
            for (x in 0 until size) {
                // Superellipse rounded square (transparent corners)
                val nx = abs(x + 0.5 - cx) / (size * 0.46)
                val ny = abs(y + 0.5 - cy) / (size * 0.46)
                if (nx * nx * nx * nx + ny * ny * ny * ny <= 1.0) {
                    val inGlyph = abs(x - cx) < 28 && abs(y - cy) < 52
                    monogram[y * size + x] = if (inGlyph) {
                        0xFFFFFFFF.toInt()
                    } else {
                        (0xFF shl 24) or (rBg shl 16) or (gBg shl 8) or bBg
                    }
                }
            }
        }
        val outMonogram = composeAdaptiveIconPixels(size, size, monogram, themeColor = null)
        assertEquals(ADAPTIVE_ICON_PX * ADAPTIVE_ICON_PX, outMonogram.size)
        // Every single pixel across the 108dp canvas must be 100% opaque and never dead-white (#FFFFFF) at bleed edges.
        assertTrue(outMonogram.all { (it ushr 24) == 0xFF })
        assertNotEquals(0xFFFFFFFF.toInt(), outMonogram[0])
        assertNotEquals(0xFFFFFFFF.toInt(), outMonogram[outMonogram.lastIndex])
        // White glyph pixels must lie strictly inside the 66dp safe circle (radius <= 132px).
        val mid = ADAPTIVE_ICON_PX / 2.0
        for (y in 0 until ADAPTIVE_ICON_PX) {
            for (x in 0 until ADAPTIVE_ICON_PX) {
                val c = outMonogram[y * ADAPTIVE_ICON_PX + x]
                if (((c shr 16) and 0xFF) > 220 && ((c shr 8) and 0xFF) > 220 && (c and 0xFF) > 220) {
                    val radius = hypot(x + 0.5 - mid, y + 0.5 - mid)
                    assertTrue("Glyph pixel leaked outside 66dp safe circle: $radius", radius <= ADAPTIVE_SAFE_RADIUS_PX)
                }
            }
        }

        // 2. Non-square transparent wordmark (300x80 inside 512x512 transparent canvas) + themeColor
        val wideCanvas = IntArray(512 * 512)
        for (y in 216 until 296) {
            for (x in 106 until 406) {
                wideCanvas[y * 512 + x] = 0xFFF8FAFC.toInt()
            }
        }
        val outWordmark = composeAdaptiveIconPixels(512, 512, wideCanvas, themeColor = "#0F4C81")
        assertTrue(outWordmark.all { (it ushr 24) == 0xFF })
        // Corner bleed adopts the themeColor gradient rather than white
        val cornerB = outWordmark[10 * ADAPTIVE_ICON_PX + 10] and 0xFF
        val cornerR = (outWordmark[10 * ADAPTIVE_ICON_PX + 10] shr 16) and 0xFF
        assertTrue("Expected deep blue theme backdrop", cornerB > cornerR + 50)
        // Bright wordmark ink stays strictly inside 66dp safe circle
        for (y in 0 until ADAPTIVE_ICON_PX) {
            for (x in 0 until ADAPTIVE_ICON_PX) {
                val c = outWordmark[y * ADAPTIVE_ICON_PX + x]
                if (((c shr 16) and 0xFF) > 180) {
                    val radius = hypot(x + 0.5 - mid, y + 0.5 - mid)
                    assertTrue("Wordmark leaked outside 66dp safe circle: $radius", radius <= ADAPTIVE_SAFE_RADIUS_PX)
                }
            }
        }

        // 3. Dark transparent glyph with clashing dark themeColor falls back to soft tonal backdrop (never #FFFFFF)
        val darkGlyph = IntArray(128 * 128)
        for (y in 24 until 104) {
            for (x in 24 until 104) {
                if (hypot(x - 64.0, y - 64.0) <= 36.0) darkGlyph[y * 128 + x] = 0xFF14181F.toInt()
            }
        }
        val outDarkGlyph = composeAdaptiveIconPixels(128, 128, darkGlyph, themeColor = "#000000")
        assertTrue(outDarkGlyph.all { (it ushr 24) == 0xFF })
        val bleed = outDarkGlyph[0]
        assertNotEquals("Must never wrap in stark #FFFFFF frame", 0xFFFFFFFF.toInt(), bleed)
        assertTrue("Clashing black themeColor must fall back to high-contrast light tonal fill", ((bleed shr 16) and 0xFF) > 180)
    }

    @Test fun shortcutIdentityLaunchUriAndScopeAreBoundToTheRecord() {
        assertEquals("app.doubao.wedged.pwa.abc-123", shortcutId("abc-123"))
        assertEquals("wedged://pwa/app.doubao.wedged.pwa.abc-123", expectedLaunchDataString("abc-123"))
        for (badId in listOf("", "../spoof", "abc/def", "abc?x=1", "a".repeat(129))) {
            assertThrows(IllegalArgumentException::class.java) { shortcutId(badId) }
            assertThrows(IllegalArgumentException::class.java) { expectedLaunchDataString(badId) }
        }
        val home = "https://example.org/app/index.html"
        assertTrue(withinScope(home, "/app/", "https://example.org:443/app/next?q=test"))
        assertTrue(withinScope(home, "https://example.org/app", home))
        for (url in listOf(
            "https://example.org/app2",
            "https://example.org.evil/app/",
            "https://example.org/app/%2e%2e/private",
            "https://example.org:444/app/",
            "http://example.org/app/",
            "javascript:alert(1)",
        )) assertFalse(url, withinScope(home, "/app/", url))
        assertFalse(withinScope(home, "https://other.test/", "https://other.test/"))
    }

    @Test fun pwaLeaseGuardNeverLeaksWhenAcquireIsCancelledOrDestroyedMidFlight() = runBlocking {
        // Case 1: Coroutine cancelled while acquire is suspended (before a slot is returned).
        val released1 = mutableListOf<WebViewLease>()
        val guard1 = PwaLeaseGuard { released1 += it }
        val entered = CompletableDeferred<Unit>()
        val neverFinishes = CompletableDeferred<WebViewLease?>()
        val job1 = launch(start = CoroutineStart.UNDISPATCHED) {
            guard1.acquire(
                acquireLease = {
                    entered.complete(Unit)
                    neverFinishes.await()
                },
                bind = { fail("bind must not run after cancellation") },
            )
        }
        entered.await()
        job1.cancelAndJoin()
        assertTrue(guard1.destroyed)
        assertNull(guard1.lease)
        assertTrue(released1.isEmpty())

        // Case 2: Activity enters onDestroy() while acquire is in-flight, and acquire returns a lease.
        val lease2 = samplePwaLease(slot = 0, generation = 2L)
        val released2 = mutableListOf<WebViewLease>()
        val guard2 = PwaLeaseGuard { released2 += it }
        var bindCalled = false
        assertThrows(CancellationException::class.java) {
            runBlocking {
                guard2.acquire(
                    acquireLease = {
                        // Simulate onDestroy() happening right before acquire returns the allocated slot.
                        guard2.destroy()
                        lease2
                    },
                    bind = { bindCalled = true },
                )
            }
        }
        assertFalse(bindCalled)
        assertNull(guard2.lease)
        assertEquals(listOf(lease2), released2)

        // Case 3: Caller coroutine is cancelled at the exact instant acquire returns the allocated lease.
        val lease3 = samplePwaLease(slot = 2, generation = 3L)
        val released3 = mutableListOf<WebViewLease>()
        val guard3 = PwaLeaseGuard { released3 += it }
        val acquireJob = launch(start = CoroutineStart.UNDISPATCHED) {
            guard3.acquire(
                acquireLease = {
                    // Cancel the coroutine without suspending so acquire returns lease3 into a cancelled job.
                    currentCoroutineContext().cancel()
                    lease3
                },
                bind = { fail("bind must not run on a cancelled coroutine") },
            )
        }
        acquireJob.join()
        assertNull(guard3.lease)
        assertEquals(listOf(lease3), released3)
    }

    @Test fun pwaLeaseGuardReleasesOnceOnBindFailureAndOnDestroyInReverseRegistrationOrder() = runBlocking {
        // Bind failure immediately closes registrations and releases the lease once.
        val leaseFail = samplePwaLease(slot = 1, generation = 4L)
        val releasedFail = mutableListOf<WebViewLease>()
        val closedFail = mutableListOf<String>()
        val guardFail = PwaLeaseGuard { releasedFail += it }

        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                guardFail.acquire(
                    acquireLease = { leaseFail },
                    bind = {
                        guardFail.addRegistration(AutoCloseable { closedFail += "nav" })
                        guardFail.addRegistration(AutoCloseable { closedFail += "bridge" })
                        error("Simulated bind failure")
                    },
                )
            }
        }
        assertEquals(listOf("bridge", "nav"), closedFail)
        assertEquals(listOf(leaseFail), releasedFail)
        assertNull(guardFail.lease)
        // Subsequent Activity.onDestroy() is idempotent and does not double-release.
        guardFail.destroy()
        assertEquals(listOf(leaseFail), releasedFail)

        // Normal lifecycle: acquire succeeds, then onDestroy() releases via process callback.
        val leaseOk = samplePwaLease(slot = 2, generation = 5L)
        val releasedOk = mutableListOf<WebViewLease>()
        val closedOk = mutableListOf<String>()
        val guardOk = PwaLeaseGuard { releasedOk += it }

        val acquired = guardOk.acquire(
            acquireLease = { leaseOk },
            bind = { view ->
                assertEquals(leaseOk, view)
                guardOk.addRegistration(AutoCloseable { closedOk += "first" })
                guardOk.addRegistration(AutoCloseable { closedOk += "second" })
            },
        )
        assertEquals(leaseOk, acquired)
        assertEquals(leaseOk, guardOk.lease)
        assertTrue(releasedOk.isEmpty())

        guardOk.destroy()
        assertEquals(listOf("second", "first"), closedOk)
        assertEquals(listOf(leaseOk), releasedOk)
        assertNull(guardOk.lease)
    }
}
