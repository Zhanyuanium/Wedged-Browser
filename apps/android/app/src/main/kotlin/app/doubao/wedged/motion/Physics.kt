package app.doubao.wedged.motion

import app.doubao.wedged.core.ScrollDelta
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.sqrt

// Batched input can leave VelocityTracker with too few samples during a fast re-grab.
// Use the measured average only for short, completed flicks, never a hold or cancellation.
internal fun releaseVelocity(tracked: Float, distance: Float, elapsedMs: Long, released: Boolean): Float =
    if (tracked == 0f && released && elapsedMs in 1..150) distance * 1000f / elapsedMs else tracked

internal data class TrackGeometry(val viewportWidth: Float, val gap: Float) {
    val stride = viewportWidth + gap
    fun center(index: Int, progress: Float) = viewportWidth / 2 + (index - progress) * stride
    fun offset(index: Int, progress: Float) = center(index, progress) - viewportWidth / 2
}

/** Exact critical solution. Retargeting changes only the destination, including during resize. */
internal class Spring(initial: Float = 0f) {
    var value = initial
        private set
    var velocity = 0f
        private set
    var target = initial
    val moving get() = velocity != 0f || value != target

    fun snap(position: Float) {
        value = position
        target = position
        velocity = 0f
    }

    fun launch(destination: Float, speed: Float) {
        target = destination
        velocity = speed
    }

    fun advance(seconds: Float, stiffness: Float, epsilon: Float = .0001f): Float {
        if (!moving) return value
        val omega = sqrt(stiffness)
        val error = value - target
        val b = velocity + omega * error
        val decay = exp(-omega * seconds)
        value = target + (error + b * seconds) * decay
        velocity = (velocity - b * omega * seconds) * decay
        if (abs(value - target) < epsilon && abs(velocity) < epsilon * omega) snap(target)
        return value
    }
}

/** Absolute position deduplicates nested callbacks. Only consumed travel counts. */
internal class ScrollShrink {
    private var last: Float? = null
    private var direction = 0f
    private var reverse = 0f
    val follower = Spring()

    fun reset() {
        last = null
        reverse = 0f
        direction = 0f
        follower.snap(0f)
    }

    fun consume(delta: ScrollDelta, density: Float) {
        if (!delta.consumedY.isFinite()) return
        val max = delta.maxScrollY.coerceAtLeast(0).toFloat()
        val y = delta.scrollY.toFloat().coerceIn(0f, max)
        val before = last ?: (delta.scrollY - delta.consumedY).coerceIn(0f, max)
        last = y
        if (max == 0f || y == 0f) {
            reverse = 0f
            direction = 0f
            follower.target = 0f
            return
        }
        val travel = y - before.coerceIn(0f, max)
        if (travel == 0f || delta.consumedY == 0f) return
        var distance = minOf(abs(travel), abs(delta.consumedY))
        if (direction != 0f && travel.sign != direction) {
            reverse += distance
            distance = reverse - 12f * density
            if (distance <= 0f) return
        } else if (reverse > 0f) {
            val retraced = minOf(reverse, distance)
            distance -= retraced
            reverse -= retraced
            if (distance == 0f) return
        }
        direction = travel.sign
        reverse = 0f
        follower.target = (follower.target + direction * distance / (64f * density)).coerceIn(0f, 1f)
    }
}
