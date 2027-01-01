package app.doubao.wedged.motion

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import app.doubao.wedged.core.*
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class MotionTest {
    private val ids = listOf("a", "b", "c", "d", "e")
    private fun controller() = BrowserMotionController().apply { bind(ids, "b", ids, "b") }

    @Test fun bothStripAxesPublishTheFirstPixelBeyondSlopAndKeepSnapshotInSync() {
        for (vertical in listOf(false, true)) {
            val motion = controller()
            assertNull(motion.activeFlight)
            assertEquals(1f, motion.continuousSpaceIndex(ids.size, 1), 0f)
            val site = DragSite(MotionTrack.Spaces, 40f, multiStep = true, verticalTrack = vertical)
            val session = StageDragSession(motion, site, InputSource.Touch, 8f)
            val step = if (vertical) Offset(0f, -3f) else Offset(-3f, 0f)
            repeat(3) { session.onSample(step, (it + 1) * 8L, pressed = true, precision = false) }
            assertEquals(1f / 40f, motion.progress, 1e-6f)
            assertEquals(1.025f, motion.continuousSpaceIndex(ids.size, 1), 1e-6f)
            assertEquals(motion.activeFlight, motion.flight.value)
            session.onSample(step, 32L, pressed = true, precision = false)
            assertEquals(4f / 40f, motion.progress, 1e-6f)
            session.finish(Offset.Zero)
            repeat(180) {
                motion.advance(1f / 120)
                assertEquals(motion.activeFlight, motion.flight.value)
            }
            assertNull(motion.activeFlight)
        }
    }

    @Test fun liftedPanelFollowsEachPixelIncludingReversalThenTurnsWhileDocking() {
        for (sign in listOf(-1f, 1f)) {
            val motion = controller()
            motion.syncAuxTargets(wide = true, collapsed = true, canGoForward = false)
            val site = DragSite(MotionTrack.Tabs, 200f, pullDistance = 500f, pullSign = sign)
            val session = StageDragSession(motion, site, InputSource.Touch, 8f)
            session.onSample(Offset(0f, sign * 108f), 10L, pressed = true, precision = false)
            assertEquals(100f, motion.drawerProgress * 500f, 0.001f)
            assertFalse(motion.isMotionSettled)
            session.onSample(Offset(0f, -sign * 20f), 20L, pressed = true, precision = false)
            assertEquals(80f, motion.drawerProgress * 500f, 0.001f)
            session.finish(Offset(0f, sign * 2200f))
            repeat(180) { motion.advance(1f / 120) }
            assertEquals(1f, motion.drawerProgress, 0f)
            assertEquals(1f, motion.poseProgress, 0f)
            assertTrue(motion.isMotionSettled)

            motion.beginSidebarResize()
            assertTrue(motion.dragSidebarTo(80f, collapsible = true))
            assertEquals(1f, motion.drawerProgress, 0f)
            assertFalse(motion.dragSidebarTo(380f, collapsible = true))
            motion.endSidebarResize(collapsed = false)
            repeat(12) { motion.advance(1f / 120) }
            assertTrue(motion.poseProgress > 0f && motion.poseProgress < 1f)
            assertEquals(1f - motion.poseProgress, motion.toolbarMorphProgress, 0.001f)
            repeat(180) { motion.advance(1f / 120) }
            assertEquals(0f, motion.poseProgress, 0f)
            assertEquals(1f, motion.toolbarMorphProgress, 0f)
            assertEquals(1f, motion.drawerProgress, 0f)
            assertTrue(motion.isMotionSettled)
        }
    }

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

    @Test fun midFlightRegrabWithVerticalJitterStaysInDragLoopWithoutPrematureSettle() {
        val motion = controller()
        val site = DragSite(MotionTrack.Tabs, stride = 400f, pullDistance = 320f)
        motion.begin(MotionTrack.Tabs, InputSource.Touch, 1, site.stride)
        motion.drag(160f)
        motion.settle(1400f)
        repeat(8) { motion.advance(1f / 120) }
        assertTrue(motion.isFlying)
        val grabbedProgress = motion.progress

        val session = StageDragSession(motion, site, InputSource.Touch, touchSlop = 18f)
        assertTrue(session.inFlight)
        assertTrue(motion.isDragging)
        assertFalse(motion.isFlying)

        // Small vertical contact jitter (|dy| > |dx|, dx = 0.5f, dy = 2f) while inFlight == true:
        // must classify as Horizontal, stay inside the tracking loop, and never settle early.
        assertEquals(
            GestureLock.Horizontal,
            classifyStageGesture(
                distance = Offset(0.5f, 2f),
                touchSlop = 18f,
                inFlight = true,
                immediateSlop = false,
                canPullDrawer = true,
            ),
        )
        var consumed = 0
        val keepAfterJitter = session.onSample(
            delta = Offset(0.5f, 2f),
            uptimeDeltaMs = 8L,
            pressed = true,
            precision = false,
            consume = { consumed++ },
        )
        assertTrue("Vertical contact jitter during mid-flight catch must not exit drag loop", keepAfterJitter)
        assertTrue(motion.isDragging)
        assertFalse("Mid-flight catch must not prematurely trigger settle on vertical jitter", motion.isFlying)
        assertEquals(1, consumed)
        // First signed sample (-0.5f) reverses against flightTarget=+1, keeping exact re-grabbed base.
        assertEquals(grabbedProgress - 0.5f / 400f, motion.progress, 1e-6f)

        // Subsequent horizontal drag continues smoothly under finger control until true release.
        val keepAfterDrag = session.onSample(
            delta = Offset(-60f, 3f),
            uptimeDeltaMs = 24L,
            pressed = true,
            precision = false,
            consume = { consumed++ },
        )
        assertTrue(keepAfterDrag)
        assertTrue(motion.isDragging)
        assertFalse(motion.isFlying)
        assertEquals(2, consumed)
        assertEquals(grabbedProgress + 59.5f / 400f, motion.progress, 1e-5f)

        val keepAfterRelease = session.onSample(
            delta = Offset(-20f, 0f),
            uptimeDeltaMs = 40L,
            pressed = false,
            precision = false,
            consume = { consumed++ },
        )
        assertFalse(keepAfterRelease)
        session.finish(Offset(-1800f, 0f))
        assertFalse(motion.isDragging)
        assertTrue(motion.isFlying)
        repeat(150) { motion.advance(1f / 120) }
        assertEquals("c", motion.commits.tryReceive().getOrThrow().id)
    }

    @Test fun dampingRatioFromSpatialSpecControlsUnderdampedAndOverdampedResponse() {
        val underdamped = Spring(0f).apply { target = 1f }
        var peakUnderdamped = 0f
        repeat(180) {
            peakUnderdamped = maxOf(peakUnderdamped, underdamped.advance(1f / 120, stiffness = 380f, dampingRatio = 0.6f))
        }
        assertTrue("Underdamped spatial spring should overshoot target", peakUnderdamped > 1.05f)
        assertEquals(1f, underdamped.value, 1e-3f)

        val critical = Spring(0f).apply { target = 1f }
        var peakCritical = 0f
        repeat(180) {
            peakCritical = maxOf(peakCritical, critical.advance(1f / 120, stiffness = 380f, dampingRatio = 1f))
        }
        assertTrue("Critically damped spring from rest must not overshoot", peakCritical <= 1f + 1e-5f)
        assertEquals(1f, critical.value, 1e-3f)

        val overdamped = Spring(0f).apply { target = 1f }
        val midCritical = Spring(0f).apply { target = 1f }.advance(0.08f, stiffness = 380f, dampingRatio = 1f)
        val midOverdamped = overdamped.advance(0.08f, stiffness = 380f, dampingRatio = 1.6f)
        assertTrue("Overdamped spring approaches slower than critical damping", midOverdamped < midCritical)

        // Controller forwards real dampingRatio to spatial springs while keeping scroll shrink monotonic.
        val expressiveMotion = controller().apply {
            stiffness = 380f
            dampingRatio = 0.55f
        }
        expressiveMotion.begin(MotionTrack.Tabs, InputSource.Touch, -1, 400f)
        expressiveMotion.drag(-160f) // progress = -0.4f, both neighbors exist so [-1, 1] does not clip 0f
        expressiveMotion.settle(0f)
        expressiveMotion.onScroll(ScrollDelta(128f, 128, 500))

        val criticalMotion = controller().apply {
            stiffness = 380f
            dampingRatio = 1f
        }
        criticalMotion.begin(MotionTrack.Tabs, InputSource.Touch, -1, 400f)
        criticalMotion.drag(-160f)
        criticalMotion.settle(0f)

        var prevShrink = 0f
        var maxExpressiveOvershoot = 0f
        var maxCriticalOvershoot = 0f
        repeat(180) {
            expressiveMotion.advance(1f / 120)
            criticalMotion.advance(1f / 120)
            assertTrue("Scroll shrink follower must stay monotonic", expressiveMotion.shrink >= prevShrink)
            prevShrink = expressiveMotion.shrink
            maxExpressiveOvershoot = maxOf(maxExpressiveOvershoot, expressiveMotion.progress)
            maxCriticalOvershoot = maxOf(maxCriticalOvershoot, criticalMotion.progress)
        }
        assertTrue("Underdamped controller spring must cross 0f with elastic overshoot", maxExpressiveOvershoot > 0.02f)
        assertEquals(0f, maxCriticalOvershoot, 1e-5f)
        assertEquals(0f, expressiveMotion.progress, 1e-4f)
    }

    @Test fun runFramesUsesUnifiedFrameClockAndClampsLargeFrameGapsToFiftyMilliseconds() = runBlocking {
        assertEquals(0.05f, clampFrameDeltaSeconds(100_000_000L, 4_100_000_000L), 0f)
        assertEquals(0f, clampFrameDeltaSeconds(500_000_000L, 100_000_000L), 0f)

        val clamped = controller()
        clamped.begin(MotionTrack.Tabs, InputSource.Touch, 1, 400f)
        clamped.drag(220f)
        clamped.settle(800f)
        clamped.advance(5.0f)

        val reference = controller()
        reference.begin(MotionTrack.Tabs, InputSource.Touch, 1, 400f)
        reference.drag(220f)
        reference.settle(800f)
        reference.advance(MAX_FRAME_DELTA_SECONDS)
        assertEquals(reference.progress, clamped.progress, 0f)

        // Verify runFrames() uses exclusively withFrameNanos timestamps (even far from System.nanoTime())
        // and clamps a multi-second resume gap to 50 ms.
        val inspectedProgress = Channel<Float>(Channel.UNLIMITED)
        val live = controller()
        var frameCount = 0
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                val currentFrame = frameCount++
                if (currentFrame == 2) inspectedProgress.trySend(live.progress)
                val nanos = when (currentFrame) {
                    0 -> 100_000_000L
                    1 -> 4_100_000_000L // +4.0 s resume gap -> must clamp to 0.05 s
                    else -> 4_100_000_000L + (currentFrame - 1) * 10_000_000L
                }
                return onFrame(nanos)
            }
        }
        val job = launch { withContext(clock) { live.runFrames() } }
        live.begin(MotionTrack.Tabs, InputSource.Touch, 1, 400f)
        live.drag(220f)
        live.settle(800f)

        val progressAfterFourSecondGap = inspectedProgress.receive()
        assertEquals(reference.progress, progressAfterFourSecondGap, 1e-6f)
        job.cancelAndJoin()
    }

    @Test fun precisionTrackpadHScrollAndGestureScrollXShareUnifiedDirectionSign() {
        // Scrolling right towards Next Tab:
        // - Precision gesture axis reports +32 px viewport scroll distance
        // - Unphased HSCROLL axis reports -0.5 wheel/finger units (negative = scroll right in Android View)
        val fromGestureAxis = precisionScrollDeltaX(gestureScrollXDistance = 32f, hScroll = 0f, scrollFactor = 64f)
        val fromHScrollAxis = precisionScrollDeltaX(gestureScrollXDistance = 0f, hScroll = -0.5f, scrollFactor = 64f)
        assertEquals(32f, fromGestureAxis, 0f)
        assertEquals(32f, fromHScrollAxis, 0f)

        // Scrolling left towards Previous Tab:
        assertEquals(-32f, precisionScrollDeltaX(gestureScrollXDistance = -32f, hScroll = 0f, scrollFactor = 64f), 0f)
        assertEquals(-32f, precisionScrollDeltaX(gestureScrollXDistance = 0f, hScroll = 0.5f, scrollFactor = 64f), 0f)
        assertEquals(0f, precisionScrollDeltaX(gestureScrollXDistance = 0f, hScroll = 0f, scrollFactor = 64f), 0f)

        // Pointer-stream precision gesture axes feed StageDragSession with the exact same direction.
        val motion = controller()
        val session = StageDragSession(motion, DragSite(MotionTrack.Tabs, 400f), InputSource.Trackpad, touchSlop = 18f)
        val streamDelta = precisionPointerStreamAxes(gestureScrollXDistance = 32f, gestureScrollYDistance = 0f)
        assertTrue(session.onSample(streamDelta, uptimeDeltaMs = 8L, pressed = true, precision = true))
        assertEquals(32f / 400f, motion.progress, 1e-6f)
    }

    @Test fun reversingTheWheelReturnsToOriginEvenAtTheFirstSpace() {
        for (origin in listOf("a", "b")) {
            val motion = controller()
            motion.bind(ids, "b", ids, origin)
            motion.stepByWheel(MotionTrack.Spaces, 1)
            repeat(6) { motion.advance(1f / 120) }
            val before = motion.continuousSpaceIndex(ids.size, ids.indexOf(origin))
            motion.stepByWheel(MotionTrack.Spaces, -1)
            assertEquals(origin, motion.activeFlight?.targetId)
            assertEquals(before, motion.continuousSpaceIndex(ids.size, ids.indexOf(origin)), 0.0001f)
            repeat(180) { motion.advance(1f / 120) }
            assertNull(motion.activeFlight)
            assertTrue(motion.commits.tryReceive().isFailure)
        }
    }

    @Test fun spacePagesFollowTheFingerAndKeepTheDestinationThroughAsyncCommit() {
        val motion = controller()
        motion.bind(ids, "b", ids, "b")
        motion.begin(MotionTrack.Spaces, InputSource.Touch, 1, 400f)
        fun offset(page: Int, active: Int = 1) = (page - motion.continuousSpaceIndex(ids.size, active)) * 400f
        for ((delta, distance) in listOf(130f to 130f, -50f to 80f, 200f to 280f)) {
            motion.drag(delta)
            assertEquals(-400f - distance, offset(0), 0.001f)
            assertEquals(-distance, offset(1), 0.001f)
            assertEquals(400f - distance, offset(2), 0.001f)
        }
        motion.settle(0f)
        repeat(150) { motion.advance(1f / 120) }
        val event = motion.commits.tryReceive().getOrThrow()
        assertEquals("c", event.id)
        assertEquals(0f, offset(2), 0f)
        motion.acknowledge(event, "c")
        assertEquals(0f, offset(2), 0f)
        motion.bind(ids, "b", ids, "c")
        assertEquals(0f, offset(2, 2), 0f)
    }

    @Test fun fastSpaceDragStopsOnTheLastRealItem() {
        val motion = controller()
        motion.beginTrack(MotionTrack.Spaces, InputSource.Touch, 1, 40f, multiStep = true)
        motion.drag(800f)
        motion.settle(6000f)
        repeat(180) { motion.advance(1f / 120) }
        assertEquals(ids.last(), motion.commits.tryReceive().getOrThrow().id)
    }

    @Test fun interruptedCollapseLiftsWithoutSnappingThePanelOrRail() {
        for (drag in listOf(false, true)) {
            val motion = controller()
            motion.syncAuxTargets(wide = true, collapsed = false, canGoForward = false)
            motion.dragSidebarTo(380f, collapsible = true)
            motion.endSidebarResize(collapsed = false)
            repeat(180) { motion.advance(1f / 120) }
            motion.syncAuxTargets(wide = true, collapsed = true, canGoForward = false)
            repeat(6) { motion.advance(1f / 120) }
            val before = motion.drawerProgress
            assertTrue(before > 0.01f && before < 1f)
            if (drag) motion.pull(before)
            motion.settleDrawer(open = true)
            assertEquals(0f, motion.poseProgress, 0f)
            assertEquals(before, motion.drawerProgress, 0f)
            repeat(6) { motion.advance(1f / 120) }
            assertTrue(motion.poseProgress > 0f && motion.poseProgress < 1f)
            val rail = motion.toolbarMorphProgress
            motion.dock()
            assertEquals(rail, motion.toolbarMorphProgress, 0f)
            motion.syncAuxTargets(wide = true, collapsed = true, canGoForward = false)
            motion.settleDrawer(open = true)
            repeat(180) { motion.advance(1f / 120) }
            assertEquals(1f, motion.poseProgress, 0f)
            assertEquals(1f, motion.drawerProgress, 0f)
            assertTrue(motion.isMotionSettled)
        }
    }

    @Test fun restoreMinimizedKeepsItsFirstFrameAndReturnsBySpring() {
        val motion = controller()
        motion.onScroll(ScrollDelta(100f, 100, 500))
        repeat(180) { motion.advance(1f / 120) }
        assertEquals(1f, motion.shrink, 0f)
        motion.restoreMinimized()
        assertEquals(1f, motion.shrink, 0f)
        repeat(6) { motion.advance(1f / 120) }
        assertTrue(motion.shrink > 0f && motion.shrink < 1f)
        repeat(180) { motion.advance(1f / 120) }
        assertEquals(0f, motion.shrink, 0f)
    }

    @Test fun multiSpaceStripDragAndNotchedWheelCrossTenPlusSpaces() {
        val twelveSpaces = (1..12).map { "s$it" }
        val motion = BrowserMotionController().apply { bind(ids, "b", twelveSpaces, "s2") }

        // Multi-space continuous drag across 5 spaces in one gesture on the Space strip (Doc 07 §4 & §8.6)
        motion.beginTrack(MotionTrack.Spaces, InputSource.Touch, 1, stridePx = 50f, multiStep = true)
        repeat(10) { motion.drag(26f) } // +260px / 50px = +5.2 spaces -> from s2 to s7 (+0.2)
        assertEquals("s7", motion.flight.value!!.currentId)
        motion.settle(0f)
        repeat(120) { motion.advance(1f / 120) }
        val landed = motion.commits.tryReceive().getOrThrow()
        assertEquals("s7", landed.id)
        motion.acknowledge(landed, "s7")
        motion.bind(ids, "b", twelveSpaces, "s7")

        // Notched mouse wheel steps exactly one Space per notch
        assertEquals(1, notchedWheelStep(Offset(0f, 1f), verticalTrack = true))
        assertEquals(-1, notchedWheelStep(Offset(-1f, 0f), verticalTrack = false))
        motion.stepByWheel(MotionTrack.Spaces, 1)
        repeat(6) {
            motion.advance(1f / 120)
            motion.bind(ids, "b", twelveSpaces, "s7")
        }
        motion.stepByWheel(MotionTrack.Spaces, 1) // rapid second notch mid-flight!
        repeat(140) { motion.advance(1f / 120) }
        assertEquals("s9", motion.commits.tryReceive().getOrThrow().id)
    }

    @Test fun interruptibleToolbarMorphAndPointerKindImmediateUpdate() {
        val motion = controller()
        assertTrue(motion.lastInputIsTouch)
        motion.recordPointerKind(isTouch = false)
        assertFalse(motion.lastInputIsTouch)
        motion.recordPointerKind(isTouch = true)
        assertTrue(motion.lastInputIsTouch)

        // Drag sidebar past 350dp -> morph starts rising toward 1f; interrupt mid-way below 325dp -> smoothly reverses
        motion.dragSidebarTo(380f, collapsible = true)
        motion.endSidebarResize(collapsed = false)
        assertTrue(motion.verticalToolbarLatched)
        repeat(12) { motion.advance(1f / 120) }
        val midMorph = motion.toolbarMorphProgress
        assertTrue(midMorph in 0.05f..0.95f)

        motion.dragSidebarTo(284f, collapsible = true)
        motion.endSidebarResize(collapsed = false)
        assertFalse(motion.verticalToolbarLatched)
        // Immediate frame after reversal has zero jump from midMorph
        assertEquals(midMorph, motion.toolbarMorphProgress, 1e-5f)
        repeat(180) { motion.advance(1f / 120) }
        assertEquals(0f, motion.toolbarMorphProgress, 1e-3f)
    }
}
