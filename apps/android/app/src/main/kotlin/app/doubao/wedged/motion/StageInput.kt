package app.doubao.wedged.motion

import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import app.doubao.wedged.core.InputSource
import app.doubao.wedged.core.MotionTrack
import kotlin.math.abs
import kotlin.math.sign

internal data class DragSite(val track: MotionTrack, val stride: Float, val pullDistance: Float = 0f)

internal enum class GestureLock { Undecided, Horizontal, Vertical, Reject }

internal fun classifyStageGesture(
    distance: Offset,
    touchSlop: Float,
    inFlight: Boolean,
    immediateSlop: Boolean,
    canPullDrawer: Boolean,
): GestureLock {
    if (inFlight) return GestureLock.Horizontal
    if (distance == Offset.Zero) return GestureLock.Undecided
    val slop = if (immediateSlop) 0f else touchSlop
    if (distance.getDistance() <= slop) return GestureLock.Undecided
    if (abs(distance.x) >= abs(distance.y)) return GestureLock.Horizontal
    return if (canPullDrawer) GestureLock.Vertical else GestureLock.Reject
}

/**
 * Converts precision touchpad scroll axes into [BrowserMotionController] drag pixels
 * (positive towards Next). [MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE] reports viewport
 * travel towards Next as positive, whereas [MotionEvent.AXIS_HSCROLL] reports wheel/finger
 * travel (negative when scrolling right towards Next, matching View's horizontal scroll sign).
 */
internal fun precisionScrollDeltaX(
    gestureScrollXDistance: Float,
    hScroll: Float,
    scrollFactor: Float,
): Float = when {
    gestureScrollXDistance != 0f -> gestureScrollXDistance
    hScroll != 0f -> -hScroll * scrollFactor
    else -> 0f
}

/** Converts precision pointer-stream gesture axes into finger-space deltas (`-dragPx`). */
internal fun precisionPointerStreamAxes(
    gestureScrollXDistance: Float,
    gestureScrollYDistance: Float,
): Offset = Offset(-gestureScrollXDistance, -gestureScrollYDistance)

internal class StageDragSession(
    private val motion: BrowserMotionController,
    private val site: DragSite,
    private val source: InputSource,
    private val touchSlop: Float,
) {
    private val startDrawer = motion.drawerProgress
    val inFlight = motion.flight.value?.track == site.track
    var distance = Offset.Zero
        private set
    var horizontal = false
        private set
    var vertical = false
        private set
    var captured = false
        private set
    private var elapsedMs = 0L
    private var released = false

    init {
        if (inFlight) motion.begin(site.track, source, 0, site.stride)
    }

    /**
     * Processes one pointer move/release sample. Returns true to continue tracking the pointer
     * stream, or false when the stream should exit (rejected to children or pointer released).
     */
    fun onSample(
        delta: Offset,
        uptimeDeltaMs: Long,
        pressed: Boolean,
        precision: Boolean,
        consume: () -> Unit = {},
    ): Boolean {
        distance += delta
        elapsedMs = uptimeDeltaMs
        released = !pressed
        if (!horizontal && !vertical) {
            when (
                classifyStageGesture(
                    distance = distance,
                    touchSlop = touchSlop,
                    inFlight = inFlight,
                    immediateSlop = precision || source == InputSource.Mouse,
                    canPullDrawer = site.pullDistance > 0f,
                )
            ) {
                GestureLock.Horizontal -> {
                    horizontal = true
                    if (!inFlight) {
                        motion.begin(
                            site.track,
                            if (precision) InputSource.Trackpad else source,
                            (-distance.x).sign.toInt(),
                            site.stride,
                        )
                    }
                }
                GestureLock.Vertical -> vertical = true
                GestureLock.Reject -> return false
                GestureLock.Undecided -> Unit
            }
        }
        if (horizontal) motion.drag(if (captured) -delta.x else -distance.x)
        if (vertical) motion.pull(startDrawer - distance.y / site.pullDistance)
        if (horizontal || vertical) {
            captured = true
            consume()
        }
        return pressed
    }

    fun finish(trackedVelocity: Offset) {
        if (horizontal || inFlight) {
            motion.settle(-releaseVelocity(trackedVelocity.x, distance.x, elapsedMs, released))
        }
        if (vertical) {
            motion.settleDrawer(-trackedVelocity.y / site.pullDistance)
        }
    }
}

private fun MotionEvent.precision() = classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE ||
    isFromSource(InputDevice.SOURCE_TOUCHPAD) || device?.supportsSource(InputDevice.SOURCE_TOUCHPAD) == true

/** Some touchpads report unphased ACTION_SCROLL packets rather than a pointer stream.
 * Only a positively identified touchpad uses this path. A mouse wheel is left to the child.
 */
private suspend fun AwaitPointerEventScope.precisionPackets(
    first: PointerEvent,
    motion: BrowserMotionController,
    site: DragSite,
    scrollFactor: Float,
): PointerEvent? {
    val velocity = VelocityTracker()
    var event = first
    var total = 0f
    var started = false
    try {
        while (true) {
            val native = event.motionEvent ?: return null
            if (event.type != PointerEventType.Scroll || !native.precision()) return event
            val dx = precisionScrollDeltaX(
                gestureScrollXDistance = native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE),
                hScroll = native.getAxisValue(MotionEvent.AXIS_HSCROLL),
                scrollFactor = scrollFactor,
            )
            if (dx == 0f) return null
            if (!started) {
                motion.begin(site.track, InputSource.Trackpad, dx.sign.toInt(), site.stride)
                started = true
            }
            total += dx
            velocity.addPosition(native.eventTime, Offset(total, 0f))
            motion.drag(dx)
            event.changes.forEach { it.consume() }
            event = withTimeoutOrNull(48L) { awaitPointerEvent(PointerEventPass.Initial) } ?: return null
        }
    } finally {
        if (started) motion.settle(velocity.calculateVelocity().x)
    }
}

/** Installed once on the untransformed root. Children still receive taps and DOM drags. */
internal fun Modifier.stageInput(motion: BrowserMotionController, scrollFactor: Float, hit: (Offset) -> DragSite?) =
    pointerInput(motion) {
        awaitPointerEventScope {
            var pending: PointerEvent? = null
            while (true) {
                val first = pending ?: awaitPointerEvent(PointerEventPass.Initial)
                pending = null
                if (first.type == PointerEventType.Scroll && first.motionEvent?.precision() == true) {
                    val site = hit(first.changes.first().position) ?: continue
                    pending = precisionPackets(first, motion, site, scrollFactor)
                    continue
                }
                val down = first.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
                val site = hit(down.position) ?: continue
                val velocity = VelocityTracker()
                val source = when {
                    first.motionEvent?.precision() == true ->
                        InputSource.Trackpad
                    down.type == PointerType.Mouse -> InputSource.Mouse
                    else -> InputSource.Touch
                }
                val session = StageDragSession(motion, site, source, viewConfiguration.touchSlop)
                velocity.addPosition(down.uptimeMillis, Offset.Zero)
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val native = event.motionEvent
                        if (native?.actionMasked == MotionEvent.ACTION_CANCEL) break
                        // ACTION_SCROLL notches never start or accelerate a drag. Precision
                        // two-finger streams have native down/move/up and pixel distances.
                        if (event.type == PointerEventType.Scroll) continue
                        val precision = native?.precision() == true
                        val delta = if (precision && change.pressed) {
                            val axes = precisionPointerStreamAxes(
                                native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE),
                                native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE),
                            )
                            if (axes == Offset.Zero) change.position - change.previousPosition else axes
                        } else change.position - change.previousPosition
                        val nextDistance = session.distance + delta
                        velocity.addPosition(change.uptimeMillis, nextDistance)
                        val keepTracking = session.onSample(
                            delta = delta,
                            uptimeDeltaMs = change.uptimeMillis - down.uptimeMillis,
                            pressed = change.pressed,
                            precision = precision,
                            consume = change::consume,
                        )
                        if (!keepTracking) break
                    }
                } finally {
                    // Up, cancellation, pointer loss and disposal all have this same exit.
                    val v = velocity.calculateVelocity()
                    session.finish(Offset(v.x, v.y))
                }
            }
        }
    }
