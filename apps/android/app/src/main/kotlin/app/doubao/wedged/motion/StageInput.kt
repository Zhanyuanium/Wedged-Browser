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

internal data class DragSite(
    val track: MotionTrack,
    val stride: Float,
    val pullDistance: Float = 0f,
    val pullSign: Float = -1f, // -1f: drag up opens (Bottom bar), +1f: drag down opens (Top bar)
    val multiStep: Boolean = false,
    val verticalTrack: Boolean = false, // True for the vertical Space strip
    val acceptWheel: Boolean = false,
    val allowMouseDrag: Boolean = true,
)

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

internal fun precisionScrollDeltaY(
    gestureScrollYDistance: Float,
    vScroll: Float,
    scrollFactor: Float,
): Float = when {
    gestureScrollYDistance != 0f -> gestureScrollYDistance
    vScroll != 0f -> -vScroll * scrollFactor
    else -> 0f
}

/**
 * Converts a notched mouse wheel scroll event into discrete step direction (`-1`, `0`, `+1`).
 */
internal fun notchedWheelStep(scrollDelta: Offset, verticalTrack: Boolean): Int {
    val primary = if (verticalTrack || abs(scrollDelta.y) >= abs(scrollDelta.x)) {
        scrollDelta.y
    } else {
        scrollDelta.x
    }
    if (primary == 0f || !primary.isFinite()) return 0
    return primary.sign.toInt()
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
    val inFlight = motion.activeFlight?.track == site.track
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
        if (inFlight) motion.beginTrack(site.track, source, 0, site.stride, site.multiStep)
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
            if (site.verticalTrack) {
                val slop = if (precision || source == InputSource.Mouse) 0f else touchSlop
                if (inFlight || distance.getDistance() > slop) {
                    if (!inFlight && abs(distance.x) > abs(distance.y) * 1.4f) return false
                    horizontal = true
                    if (!inFlight) {
                        motion.beginTrack(
                            site.track,
                            if (precision) InputSource.Trackpad else source,
                            (-distance.y).sign.toInt(),
                            site.stride,
                            site.multiStep,
                        )
                    }
                }
            } else {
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
                            motion.beginTrack(
                                site.track,
                                if (precision) InputSource.Trackpad else source,
                                (-distance.x).sign.toInt(),
                                site.stride,
                                site.multiStep,
                            )
                        }
                    }
                    GestureLock.Vertical -> vertical = true
                    GestureLock.Reject -> return false
                    GestureLock.Undecided -> Unit
                }
            }
        }
        val slop = if (captured || inFlight || precision || source == InputSource.Mouse) 0f else touchSlop
        val movement = if (captured) delta else distance
        if (horizontal) {
            val axis = if (site.verticalTrack) movement.y else movement.x
            motion.drag(-axis.sign * (abs(axis) - slop).coerceAtLeast(0f))
        }
        if (vertical) {
            val dy = movement.y.sign * (abs(movement.y) - slop).coerceAtLeast(0f)
            motion.pull(motion.drawerProgress + site.pullSign * dy / site.pullDistance)
        }
        if (horizontal || vertical) {
            captured = true
            consume()
        }
        return pressed
    }

    fun finish(trackedVelocity: Offset) {
        if (horizontal || inFlight) {
            val v = if (site.verticalTrack) {
                releaseVelocity(trackedVelocity.y, distance.y, elapsedMs, released)
            } else {
                releaseVelocity(trackedVelocity.x, distance.x, elapsedMs, released)
            }
            motion.settle(-v)
        }
        if (vertical) {
            motion.settleDrawer(site.pullSign * trackedVelocity.y / site.pullDistance)
        }
    }
}

private fun MotionEvent.precision() = classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE ||
    isFromSource(InputDevice.SOURCE_TOUCHPAD) || device?.supportsSource(InputDevice.SOURCE_TOUCHPAD) == true

/** Some touchpads report unphased ACTION_SCROLL packets rather than a pointer stream.
 * Only a positively identified touchpad uses this path. A mouse wheel is handled as notched steps.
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
    var pulling: Boolean? = null
    try {
        while (true) {
            val native = event.motionEvent ?: return null
            if (event.type != PointerEventType.Scroll || !native.precision()) return event
            val dx = precisionScrollDeltaX(
                native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE),
                native.getAxisValue(MotionEvent.AXIS_HSCROLL), scrollFactor,
            )
            val dy = precisionScrollDeltaY(
                native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE),
                native.getAxisValue(MotionEvent.AXIS_VSCROLL), scrollFactor,
            )
            // Leave vertical list scrolls to LazyColumn. The capsule and grabber
            // explicitly own vertical pulls, including two-finger scroll packets.
            if (pulling == null && !site.verticalTrack && site.pullDistance == 0f && abs(dy) > abs(dx) * 1.2f) {
                return null
            }
            val pull = pulling ?: (site.pullDistance > 0f && abs(dy) > abs(dx))
            val delta = when {
                pull -> -site.pullSign * dy
                site.verticalTrack -> dy
                else -> dx
            }
            if (pulling == null) {
                if (delta == 0f) return null
                pulling = pull
                if (!pull) motion.beginTrack(site.track, InputSource.Trackpad, delta.sign.toInt(), site.stride, site.multiStep)
            }
            total += delta
            velocity.addPosition(native.eventTime, Offset(total, 0f))
            if (pull) motion.pull(motion.drawerProgress + delta / site.pullDistance)
            else motion.drag(delta)
            event.changes.forEach { it.consume() }
            event = withTimeoutOrNull(48L) { awaitPointerEvent(PointerEventPass.Initial) } ?: return null
        }
    } finally {
        when (pulling) {
            true -> motion.settleDrawer(velocity.calculateVelocity().x / site.pullDistance)
            false -> motion.settle(velocity.calculateVelocity().x)
            null -> Unit
        }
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

                first.changes.firstOrNull()?.let { sample ->
                    val isTouch = sample.type == PointerType.Touch && first.motionEvent?.precision() != true
                    if (first.type == PointerEventType.Press || first.type == PointerEventType.Move ||
                        first.type == PointerEventType.Scroll
                    ) {
                        motion.recordPointerKind(isTouch)
                    }
                }

                if (first.type == PointerEventType.Scroll) {
                    val sample = first.changes.firstOrNull() ?: continue
                    val site = hit(sample.position) ?: continue
                    if (first.motionEvent?.precision() == true) {
                        pending = precisionPackets(first, motion, site, scrollFactor)
                    } else if (site.acceptWheel && (site.multiStep || abs(sample.scrollDelta.x) > abs(sample.scrollDelta.y))) {
                        val step = notchedWheelStep(sample.scrollDelta, site.verticalTrack)
                        if (step != 0) {
                            motion.stepByWheel(site.track, step)
                            first.changes.forEach { it.consume() }
                        }
                    }
                    continue
                }
                val down = first.changes.firstOrNull { it.changedToDownIgnoreConsumed() } ?: continue
                // Only primary pointer button starts drag gestures; secondary/right-click passes through to context menus.
                if (down.type == PointerType.Mouse && !first.buttons.isPrimaryPressed && first.buttons.areAnyPressed) {
                    continue
                }
                val site = hit(down.position) ?: continue
                val source = when {
                    first.motionEvent?.precision() == true -> InputSource.Trackpad
                    down.type == PointerType.Mouse -> InputSource.Mouse
                    else -> InputSource.Touch
                }
                if (source == InputSource.Mouse && !site.allowMouseDrag) continue
                val velocity = VelocityTracker()
                val session = StageDragSession(motion, site, source, viewConfiguration.touchSlop)
                velocity.addPosition(down.uptimeMillis, Offset.Zero)
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val native = event.motionEvent
                        if (native?.actionMasked == MotionEvent.ACTION_CANCEL) break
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
                    val v = velocity.calculateVelocity()
                    session.finish(Offset(v.x, v.y))
                }
            }
        }
    }
