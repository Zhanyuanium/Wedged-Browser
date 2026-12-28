package app.doubao.wedged.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.doubao.wedged.core.AddressAnchor
import app.doubao.wedged.motion.TrackGeometry
import kotlin.math.abs

internal data class Pill(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun contains(point: Offset): Boolean {
        val radius = height / 2
        val dx = (abs(point.x - x) - (width / 2 - radius)).coerceAtLeast(0f)
        val dy = point.y - y
        return dx * dx + dy * dy <= radius * radius
    }
}

internal data class Stage(
    val width: Float,
    val height: Float,
    val density: Float,
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val collapsed: Boolean,
) {
    val wide = width >= 840 * density
    val sidebar = if (wide && !collapsed) 304 * density else 0f
    val tabs = TrackGeometry(width - sidebar, 12 * density)
    val spaces = TrackGeometry(if (wide) sidebar else width, 8 * density)
    val restY = height - bottom - 40 * density
    val drawerTop = top + ((height - top - bottom) * .12f).coerceAtMost(100 * density)
    val stripTop = if (wide) top + 68 * density else drawerTop
    fun inSpaceStrip(point: Offset): Boolean =
        point.x in (12 * density)..((if (wide) sidebar else width) - 12 * density) &&
            point.y in stripTop..(stripTop + 64 * density)
    val activeY = minOf(drawerTop + 164 * density, restY - 40 * density)
    val pullDistance = (restY - activeY).coerceAtLeast(1f)
    fun safe(point: Offset) = point.x >= left && point.x < width - right &&
        point.y >= top && point.y < height - bottom

    fun anchor(type: AddressAnchor): Pill {
        val pillHeight = 56 * density
        val middle = width / 2
        val available = (width - 2 * maxOf(left, right)).coerceAtLeast(1f)
        return when (type) {
            AddressAnchor.WideFocused -> Pill(middle, top + 84 * density,
                minOf(700 * density, available), pillHeight)
            AddressAnchor.WideDocked -> if (collapsed) {
                Pill(42 * density, top + 32 * density, 48 * density, 48 * density)
            } else {
                Pill(sidebar / 2, top + 34 * density, sidebar - 32 * density, 48 * density)
            }
            AddressAnchor.NarrowCapsule -> Pill(middle, restY, minOf(520 * density, available), pillHeight)
            AddressAnchor.NarrowFocused -> Pill(middle, restY, width - 24 * density, pillHeight)
        }
    }
}

/** Updated in root coordinates by layout/layer callbacks, never by a moving pointer receiver. */
internal class HitZones {
    val pills = arrayOfNulls<Pill>(3)
    fun containsPill(point: Offset) = pills.any { it?.contains(point) == true }
    val spaces = mutableSetOf<SpaceZones>()
    fun inSpace(point: Offset) = spaces.any { it.contains(point) }
}

internal class SpaceZones {
    var list = Rect.Zero
    var pins = Rect.Zero
    fun contains(point: Offset) = list.contains(point) || pins.contains(point)
}
