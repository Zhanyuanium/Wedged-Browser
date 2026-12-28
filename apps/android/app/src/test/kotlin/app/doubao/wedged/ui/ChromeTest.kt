package app.doubao.wedged.ui

import androidx.compose.ui.geometry.Offset
import app.doubao.wedged.core.AddressAnchor.*
import app.doubao.wedged.motion.BrowserMotionController
import org.junit.Assert.*
import org.junit.Test

class ChromeTest {
    private val narrow = Stage(412f, 900f, 1f, 24f, 32f, 40f, 36f, false)

    @Test fun resizeWhileEditingChangesOnlyTheAnchor() {
        val controller = BrowserMotionController()
        val wide = narrow.copy(width = 1024f)
        controller.updateChrome(wide.wide, false, false)
        assertEquals(WideDocked, controller.anchor.value)
        controller.updateChrome(wide.wide, true, false)
        assertEquals(WideFocused, controller.anchor.value)
        assertEquals(512f, wide.anchor(controller.anchor.value).x, 0f)
        controller.updateChrome(narrow.wide, true, false)
        assertEquals(NarrowFocused, controller.anchor.value)
        assertTrue(controller.canHandleBack.value)
        controller.updateChrome(narrow.wide, false, false)
        assertEquals(NarrowCapsule, controller.anchor.value)
        assertFalse(controller.canHandleBack.value)
        assertEquals(narrow.anchor(NarrowFocused).y, narrow.anchor(NarrowCapsule).y, 0f)
    }

    @Test fun roundedCornersAndSystemInsetsAreOutsideTheHitRegion() {
        val pill = narrow.anchor(NarrowCapsule)
        assertTrue(pill.contains(Offset(pill.x, pill.y)))
        assertFalse(pill.contains(Offset(pill.x - pill.width / 2, pill.y - 20)))
        assertFalse(narrow.safe(Offset(23.99f, pill.y)))
        assertFalse(narrow.safe(Offset(381f, pill.y)))
        assertFalse(narrow.safe(Offset(pill.x, 865f)))
        assertTrue(narrow.safe(Offset(pill.x, pill.y + pill.height / 2)))
        assertEquals(narrow.activeY, pill.y - narrow.pullDistance, .001f)
    }

    @Test fun arrivingPillCanBeRegrabbedBeforeTheFlightFinishes() {
        val zones = HitZones()
        val pill = narrow.anchor(NarrowCapsule)
        for (i in -1..1) {
            zones.pills[i + 1] = pill.copy(x = narrow.tabs.center(i, .78f))
        }
        val point = Offset(pill.x, pill.y)
        assertFalse(zones.pills[1]!!.contains(point))
        assertTrue(zones.containsPill(point))
        assertFalse(zones.containsPill(Offset(pill.x, pill.y - pill.height)))
    }
}
