package app.doubao.wedged.motion

import app.doubao.wedged.core.*
import org.junit.Assert.*
import org.junit.Test

class MotionTest {
    private val ids = listOf("a", "b", "c", "d", "e")
    private fun controller() = BrowserMotionController().apply { bind(ids, "b", ids, "b") }

    @Test fun batchedSecondFlickStillAdvancesWhileHeldOrCancelledDragDoesNotAccelerate() {
        assertEquals(0f, releaseVelocity(0f, 760f, 400, true), 0f)
        assertEquals(0f, releaseVelocity(0f, 760f, 96, false), 0f)
        assertEquals(-80f, releaseVelocity(-80f, 760f, 96, true), 0f)
        val motion = controller()
        repeat(3) {
            motion.begin(MotionTrack.Spaces, InputSource.Touch, 1, 1248f)
            motion.drag(760f)
            motion.settle(releaseVelocity(if (it == 1) 0f else 6500f, 760f, 96, true))
            assertEquals(1, motion.flight.value!!.flightTarget)
            repeat(3) { motion.advance(1f / 90) }
        }
        repeat(90) { motion.advance(1f / 90) }
        assertEquals("e", motion.commits.tryReceive().getOrThrow().id)
    }

    @Test fun threeRapidFlicksRebaseEachFrameAndWriteOnlyTheFinalId() {
        for (track in MotionTrack.entries) {
            val motion = controller()
            repeat(3) { step ->
                val before = motion.progress
                motion.begin(track, InputSource.Trackpad, 1, 400f)
                val state = motion.flight.value!!
                assertEquals(ids[step + 1], state.currentId)
                assertEquals(ids[step], state.previousId)
                assertEquals(ids[step + 2], state.nextId)
                assertEquals(if (step == 0) 0f else before - 1, state.progress, 1e-6f)
                motion.drag(78.75f)
                motion.settle(2200f)
                assertEquals(1, motion.flight.value!!.flightTarget)
                repeat(15) { motion.advance(1f / 120) }
                assertTrue(motion.commits.tryReceive().isFailure)
            }
            repeat(150) { motion.advance(1f / 120) }
            val event = motion.commits.tryReceive().getOrThrow()
            assertEquals(track, event.track)
            assertEquals("e", event.id)
            assertEquals(0f, motion.progress, 0f)
            assertTrue(motion.commits.tryReceive().isFailure)
            motion.acknowledge(event, "e")
            assertEquals("e", motion.center?.second)
            motion.bind(ids, "e", ids, "e")
            assertNull(motion.flight.value)
        }
    }

    @Test fun staleAcknowledgementCannotUndoTheNextGrab() {
        val motion = controller()
        motion.begin(MotionTrack.Tabs, InputSource.Touch, -1, 400f)
        motion.drag(-240f)
        motion.settle(-1250f)
        repeat(150) { motion.advance(1f / 120) }
        val first = motion.commits.tryReceive().getOrThrow()
        motion.begin(MotionTrack.Tabs, InputSource.Mouse, 1, 400f)
        motion.drag(120f)
        motion.acknowledge(first, "a")
        motion.bind(ids, "a", ids, "b")
        assertEquals("a", motion.center?.second)
        assertEquals(.3f, motion.progress, 0f)
        motion.settle(1500f)
        repeat(150) { motion.advance(1f / 120) }
        assertEquals("b", motion.commits.tryReceive().getOrThrow().id)
    }

    @Test fun reversalAndCaptureLossPreserveExactPositionAndCancelTheWrite() {
        val motion = controller()
        motion.begin(MotionTrack.Tabs, InputSource.Touch, 1, 400f)
        motion.drag(100f)
        motion.settle(1300f)
        repeat(11) { motion.advance(1f / 120) }
        val before = motion.flight.value!!
        assertEquals(1, before.flightTarget)
        motion.begin(MotionTrack.Tabs, InputSource.Mouse, -1, 400f)
        assertEquals(before.progress, motion.progress, 0f)
        assertTrue(motion.flight.value!!.generation > before.generation)
        motion.drag(-before.progress * 400f)
        motion.settle(0f)
        repeat(150) { motion.advance(1f / 120) }
        assertNull(motion.flight.value)
        assertTrue(motion.commits.tryReceive().isFailure)
        motion.begin(MotionTrack.Tabs, InputSource.Wheel, -1, 400f)
        assertNull(motion.flight.value)
    }

    @Test fun fastReverseBeforeCenterDoesNotSkipOverOriginalPage() {
        for (track in MotionTrack.entries) {
            val motion = controller()
            motion.begin(track, InputSource.Touch, 1, 400f)
            motion.drag(230f)
            motion.settle(2000f)
            repeat(12) { motion.advance(1f / 120) }
            motion.begin(track, InputSource.Touch, 0, 400f)
            motion.drag(-motion.progress * 350f)
            motion.settle(-2400f)
            assertEquals(0, motion.flight.value!!.flightTarget)
            repeat(150) { motion.advance(1f / 120) }
            assertTrue(motion.commits.tryReceive().isFailure)
        }
    }

    @Test fun delayedDirectionRebasesOnlyOnFirstSignedSample() {
        val motion = controller()
        motion.begin(MotionTrack.Tabs, InputSource.Touch, 1, 400f)
        motion.drag(288f)
        motion.settle(100f)
        motion.begin(MotionTrack.Tabs, InputSource.Touch, 0, 400f)
        assertEquals(.72f, motion.progress, 1e-6f)
        motion.drag(.5f)
        assertEquals(-.28f + .5f / 400, motion.progress, 1e-6f)
        assertEquals("c", motion.flight.value!!.currentId)
        motion.drag(-.5f)
        motion.settle(-1600f)
        repeat(150) { motion.advance(1f / 120) }
        assertTrue(motion.commits.tryReceive().isFailure)
    }

    @Test fun capsuleAndPageCentersShareTheWholeStrideRegardlessOfPillWidth() {
        val geometry = TrackGeometry(391.25f, 12.5f)
        for (progress in listOf(-.99f, 0f, .72f, 1f)) {
            for (i in -1..1) {
                val page = geometry.center(i, progress)
                val pill = 391.25f / 2 + geometry.offset(i, progress)
                assertEquals(page, pill, .0001f)
                assertEquals(391.25f / 2 + (i - progress) * 403.75f, pill, .0001f)
            }
        }
    }

    @Test fun hysteresisDeduplicatesClampsAndRequiresTwelveDpOfNetReversal() {
        val filter = ScrollShrink()
        fun scroll(y: Int, consumed: Int) = filter.consume(ScrollDelta(consumed.toFloat(), y, 100), 2f)
        scroll(-20, -20)
        scroll(0, 20)
        assertEquals(0f, filter.follower.target, 0f)
        scroll(100, 100)
        val high = filter.follower.target
        scroll(130, 30)
        scroll(100, -30)
        scroll(88, -12)
        scroll(88, -12)
        scroll(96, 8)
        scroll(76, -20)
        assertEquals(high, filter.follower.target, 0f)
        scroll(74, -2)
        assertEquals(high - 2f / 128, filter.follower.target, .0001f)
        repeat(120) {
            val old = filter.follower.value
            val next = filter.follower.advance(1f / 120, 500f)
            assertTrue(next >= old && next <= filter.follower.target)
        }
    }

    @Test fun resizingRetainsVelocityAndPredictiveCancelDoesNotNavigate() {
        val spring = Spring()
        spring.target = 200f
        spring.advance(.08f, 500f)
        val speed = spring.velocity
        spring.target = -100f
        assertTrue(speed > 0f)
        assertEquals(speed, spring.velocity, 0f)
        val motion = controller()
        var calls = 0
        motion.updateChrome(false, false, true)
        motion.dismiss = { calls++ }
        motion.onBackProgress(.8f)
        motion.onBackCancelled()
        repeat(120) { motion.advance(1f / 120) }
        assertEquals(0f, motion.backProgress, 0f)
        assertEquals(0, calls)
        motion.onBackInvoked()
        assertEquals(1, calls)
    }
}
