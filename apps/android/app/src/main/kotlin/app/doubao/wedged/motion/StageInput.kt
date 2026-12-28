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
            val dx = native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE)
                .takeUnless { it == 0f } ?: (native.getAxisValue(MotionEvent.AXIS_HSCROLL) * scrollFactor)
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
                val start = motion.drawerProgress
                val velocity = VelocityTracker()
                var distance = Offset.Zero
                var elapsedMs = 0L
                var released = false
                var horizontal = false
                var vertical = false
                var captured = false
                val inFlight = motion.flight.value?.track == site.track
                val source = when {
                    first.motionEvent?.precision() == true ->
                        InputSource.Trackpad
                    down.type == PointerType.Mouse -> InputSource.Mouse
                    else -> InputSource.Touch
                }
                if (inFlight) motion.begin(site.track, source, 0, site.stride)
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
                            val axes = Offset(
                                -native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE),
                                -native.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE),
                            )
                            if (axes == Offset.Zero) change.position - change.previousPosition else axes
                        } else change.position - change.previousPosition
                        distance += delta
                        elapsedMs = change.uptimeMillis - down.uptimeMillis
                        released = !change.pressed
                        velocity.addPosition(change.uptimeMillis, distance)
                        if (!horizontal && !vertical && distance != Offset.Zero) {
                            val slop = if (precision || inFlight || source == InputSource.Mouse) 0f
                                else viewConfiguration.touchSlop
                            if (distance.getDistance() > slop) {
                                horizontal = abs(distance.x) >= abs(distance.y)
                                vertical = !horizontal && site.pullDistance > 0f && !inFlight
                                if (!vertical && !horizontal) break
                                if (horizontal && !inFlight) {
                                    motion.begin(site.track, if (precision) InputSource.Trackpad else source,
                                        (-distance.x).sign.toInt(), site.stride)
                                }
                            }
                        }
                        if (horizontal) motion.drag(if (captured) -delta.x else -distance.x)
                        if (vertical) motion.pull(start - distance.y / site.pullDistance)
                        if (horizontal || vertical) {
                            captured = true
                            change.consume()
                        }
                        if (!change.pressed) break
                    }
                } finally {
                    // Up, cancellation, pointer loss and disposal all have this same exit.
                    val v = velocity.calculateVelocity()
                    if (horizontal || inFlight) {
                        motion.settle(-releaseVelocity(v.x, distance.x, elapsedMs, released))
                    }
                    if (vertical) motion.settleDrawer(-v.y / site.pullDistance)
                }
            }
        }
    }
