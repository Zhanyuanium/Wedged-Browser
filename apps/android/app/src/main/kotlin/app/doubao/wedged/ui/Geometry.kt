package app.doubao.wedged.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.doubao.wedged.core.AddressAnchor
import app.doubao.wedged.motion.TrackGeometry
import kotlin.math.abs
import kotlin.math.pow

internal const val ADDRESS_BAR_STYLE_KEY = "address_bar.style"
internal const val ADDRESS_BAR_POSITION_KEY = "address_bar.position"

internal const val TOOLBAR_VERTICAL_ENTER_DP = 350f
internal const val TOOLBAR_VERTICAL_EXIT_DP = 325f
internal const val DEFAULT_SIDEBAR_WIDTH_DP = 284f
internal const val MIN_SIDEBAR_WIDTH_DP = 220f
internal const val MAX_SIDEBAR_WIDTH_DP = 460f
internal const val COLLAPSE_DRAG_THRESHOLD_DP = 140f

internal enum class AddressBarStyle(val wire: String) {
    Independent("independent"),
    Integrated("integrated");

    companion object {
        fun fromWire(raw: String?): AddressBarStyle =
            entries.firstOrNull { it.wire == raw } ?: Independent
    }
}

internal enum class AddressBarPosition(val wire: String) {
    Bottom("bottom"),
    Top("top");

    companion object {
        fun fromWire(raw: String?): AddressBarPosition =
            entries.firstOrNull { it.wire == raw } ?: Bottom
    }
}

/**
 * Automatic toolbar orientation switch with 350 / 325 dp hysteresis (Doc 07 §3).
 */
internal fun resolveVerticalToolbarTarget(
    sidebarWidthDp: Float,
    currentlyVertical: Boolean,
    panelOpen: Boolean = true,
): Boolean {
    if (!panelOpen) return false
    return when {
        sidebarWidthDp >= TOOLBAR_VERTICAL_ENTER_DP -> true
        sidebarWidthDp < TOOLBAR_VERTICAL_EXIT_DP -> false
        else -> currentlyVertical
    }
}

internal data class BoxRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
    val centerX: Float get() = left + width / 2f
    val centerY: Float get() = top + height / 2f

    fun toPill(): Pill = Pill(centerX, centerY, width, height)
    fun toRect(): Rect = Rect(left, top, right, bottom)
}

internal fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t

internal fun lerpBox(a: BoxRect, b: BoxRect, t: Float): BoxRect = BoxRect(
    left = lerpFloat(a.left, b.left, t),
    top = lerpFloat(a.top, b.top, t),
    width = lerpFloat(a.width, b.width, t),
    height = lerpFloat(a.height, b.height, t),
)

/**
 * Computes the in-slot squashed geometry for one capsule during a horizontal tab swipe (Doc 07 §2.3).
 * Guarantees `left >= 0f` and `left + visibleWidth <= slotWidth` in every frame so no capsule
 * ever leaves the slot, while `innerOffsetX` keeps contents centered and symmetrically cropped.
 */
internal data class CapsuleSlotSlice(
    val left: Float,
    val visibleWidth: Float,
    val innerOffsetX: Float,
    val alpha: Float,
    val visible: Boolean,
)

internal fun computeCapsuleSlotSlice(
    indexDelta: Float,
    slotWidth: Float,
    slotHeight: Float,
    gapPx: Float,
): CapsuleSlotSlice {
    val w = slotWidth.coerceAtLeast(1f)
    val h = slotHeight.coerceAtLeast(1f)
    val stride = w + gapPx
    val left = (indexDelta * stride).coerceIn(0f, w)
    val right = (indexDelta * stride + w).coerceIn(0f, w)
    val visibleWidth = (right - left).coerceAtLeast(0f)
    val visible = abs(indexDelta) < 1.01f && visibleWidth > 1f
    val innerOffsetX = (visibleWidth - w) / 2f
    val alpha = ((visibleWidth / h) - 0.08f).coerceIn(0f, 1f)
    return CapsuleSlotSlice(
        left = left,
        visibleWidth = visibleWidth,
        innerOffsetX = innerOffsetX,
        alpha = alpha,
        visible = visible,
    )
}

/**
 * Full-size touch target for the scroll-minimized capsule, extended strictly AWAY from the
 * OS gesture area (upward when docked at bottom, downward when docked at top; Doc 07 §5).
 */
internal fun minimizedCapsuleHitPill(
    visualRect: BoxRect,
    position: AddressBarPosition,
    minWidthPx: Float,
    minHeightPx: Float,
): Pill {
    val hitW = maxOf(visualRect.width, minWidthPx)
    val hitH = maxOf(visualRect.height, minHeightPx)
    val hitTop = when (position) {
        AddressBarPosition.Bottom -> visualRect.bottom - hitH
        AddressBarPosition.Top -> visualRect.top
    }
    return Pill(
        x = visualRect.centerX,
        y = hitTop + hitH / 2f,
        width = hitW,
        height = hitH,
    )
}

internal data class Pill(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun contains(point: Offset): Boolean {
        val radius = height / 2f
        val dx = (abs(point.x - x) - (width / 2f - radius).coerceAtLeast(0f)).coerceAtLeast(0f)
        val dy = abs(point.y - y)
        // Allow rectangular body vertically when taller than capsule radius, rounded at ends.
        return dx * dx + dy * dy <= radius * radius || (dx == 0f && dy <= radius)
    }

    fun toBoxRect(): BoxRect = BoxRect(x - width / 2f, y - height / 2f, width, height)
}

internal data class ToolbarLayout(
    val back: BoxRect,
    val forward: BoxRect,
    val forwardFactor: Float,
    val more: BoxRect,
    val horizontalStrip: BoxRect,
    val horizontalStripAlpha: Float,
    val verticalStrip: BoxRect,
    val verticalStripAlpha: Float,
    val useVerticalStrip: Boolean,
    val buttonAlpha: Float,
    val buttonScale: Float,
    val columnWidthPx: Float,
    val columnOpacity: Float,
)

internal data class ChromeLayout(
    val panelRect: BoxRect,
    val panelTranslationX: Float,
    val panelTranslationY: Float,
    val panelContentStartPaddingPx: Float,
    val panelContentBottomReservePx: Float,
    val addressRect: BoxRect,
    val addressHitPill: Pill,
    val restRect: BoxRect,
    val openRect: BoxRect,
    val suggestionsAbove: Boolean,
    val suggestionsMaxHeightPx: Float,
    val toolbar: ToolbarLayout,
    val webStartInsetPx: Float,
    val settledBottomClearanceDp: Int,
)

internal data class Stage(
    val width: Float,
    val height: Float,
    val density: Float,
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val collapsed: Boolean,
    val style: AddressBarStyle = AddressBarStyle.Independent,
    val position: AddressBarPosition = AddressBarPosition.Bottom,
    val sidebarWidthDp: Float = DEFAULT_SIDEBAR_WIDTH_DP,
    val safeLeftInsetPx: Float = 0f,
    val safeRightInsetPx: Float = 0f,
) {
    val wide: Boolean = width >= 840f * density
    val clampedSidebarDp: Float = sidebarWidthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
    val panelWidthPx: Float = if (wide) clampedSidebarDp * density + safeLeftInsetPx else width
    val sidebar: Float = if (wide && !collapsed) panelWidthPx else 0f
    val barHeightPx: Float = 46f * density
    val mergedRowHeightPx: Float = 56f * density
    val miniHeightPx: Float = 24f * density
    val outerPadPx: Float = (if (wide) 10f else 14f) * density
    val startPadPx: Float = safeLeftInsetPx + outerPadPx
    val endPadPx: Float = (if (wide) 0f else safeRightInsetPx) + outerPadPx
    val gapPx: Float = 8f * density
    val safeTopPx: Float = maxOf(top, 10f * density)
    val safeBottomPx: Float = maxOf(bottom, 12f * density)
    val toolbarTopY: Float = height - safeBottomPx - barHeightPx

    // Narrow panel NEVER covers the whole page: leave an explicit exposed page strip on the far side (Doc 07 §1).
    val exposedPageStripPx: Float =
        maxOf(78f * density, (height - safeTopPx - safeBottomPx) * 0.16f).coerceAtMost(140f * density)
    val narrowPanelTopPx: Float =
        if (position == AddressBarPosition.Bottom) safeTopPx + exposedPageStripPx else 0f
    val narrowPanelBottomPx: Float =
        if (position == AddressBarPosition.Bottom) height
        else (toolbarTopY - exposedPageStripPx).coerceAtLeast(safeTopPx + 220f * density)

    val tabs: TrackGeometry = TrackGeometry((width - sidebar).coerceAtLeast(1f), 16f * density)
    val spaces: TrackGeometry = TrackGeometry((if (wide) panelWidthPx else width).coerceAtLeast(1f), 12f * density)

    val restY: Float =
        if (position == AddressBarPosition.Top) safeTopPx + barHeightPx / 2f
        else toolbarTopY + barHeightPx / 2f
    val drawerTop: Float = narrowPanelTopPx
    val stripTop: Float = toolbarTopY
    val activeY: Float = when (position) {
        AddressBarPosition.Bottom -> (toolbarTopY - barHeightPx - 10f * density) + barHeightPx / 2f
        AddressBarPosition.Top -> safeTopPx + barHeightPx / 2f
    }
    val pullDistance: Float = maxOf(220f * density, (narrowPanelBottomPx - narrowPanelTopPx) * 0.65f)

    fun inSpaceStrip(point: Offset): Boolean =
        point.x in outerPadPx..((if (wide) panelWidthPx else width) - outerPadPx) &&
            point.y in (toolbarTopY - 4f * density)..(toolbarTopY + barHeightPx + 4f * density)

    fun safe(point: Offset): Boolean =
        point.x >= left && point.x < width - right && point.y >= top && point.y < height - bottom

    fun anchor(type: AddressAnchor): Pill {
        val layout = resolveLayout(
            panelOpenProgress = if (wide && !collapsed) 1f else 0f,
            editProgress = if (type == AddressAnchor.WideFocused || type == AddressAnchor.NarrowFocused) 1f else 0f,
            shrinkProgress = 0f,
            toolbarMorphProgress = if (wide && !collapsed && clampedSidebarDp >= TOOLBAR_VERTICAL_ENTER_DP) 1f else 0f,
            forwardProgress = 0f,
            imeBottomPx = 0f,
            suggestionsHeightPx = 0f,
            activeMergedRowInRoot = null,
            addressTextWidthPx = 160f * density,
        )
        return layout.addressRect.toPill()
    }

    /**
     * Unified frame-exact geometry solver mirroring `docs/design/one-panel-prototype.html` `Lab.geo()`.
     */
    fun resolveLayout(
        panelOpenProgress: Float,
        editProgress: Float,
        shrinkProgress: Float,
        toolbarMorphProgress: Float,
        forwardProgress: Float,
        imeBottomPx: Float,
        suggestionsHeightPx: Float,
        activeMergedRowInRoot: BoxRect?,
        addressTextWidthPx: Float,
    ): ChromeLayout {
        val oc = panelOpenProgress.coerceIn(0f, 1f)
        val e = editProgress.coerceIn(0f, 1f)
        val m = shrinkProgress.coerceIn(0f, 1f)
        val b = toolbarMorphProgress.coerceIn(0f, 1f)
        val fw = forwardProgress.coerceIn(0f, 1f)

        val h = barHeightPx
        val colW = 58f * density
        val mv = if (wide) b else 0f
        val p1 = (mv * 2f).coerceIn(0f, 1f)
        val p2 = (mv * 2f - 1f).coerceIn(0f, 1f)
        val q = (mv * 3.5f).coerceIn(0f, 1f)
        val up = (p2 * 2f).coerceIn(0f, 1f)

        val listStartOffset = if (wide) q * colW else 0f
        val bottomToolbarRowReserve = when {
            wide -> (1f - ((p2 * 1.6f - 0.6f).coerceIn(0f, 1f))) * (h + 10f * density)
            position == AddressBarPosition.Top -> 0f
            else -> h + 10f * density
        }

        val panelRect = if (wide) {
            BoxRect(0f, 0f, panelWidthPx, height)
        } else {
            BoxRect(0f, narrowPanelTopPx, width, (narrowPanelBottomPx - narrowPanelTopPx).coerceAtLeast(1f))
        }
        val panelSlideX = if (wide) (oc - 1f) * (panelWidthPx + 4f * density) else 0f
        val panelSlideY = if (wide) 0f else {
            val dir = if (position == AddressBarPosition.Top) -1f else 1f
            (1f - panelOpenProgress) * dir * (panelRect.height + 24f * density)
        }

        val colCenterX = safeLeftInsetPx + (colW - h) / 2f
        val colY0 = safeTopPx + 4f * density
        val colY1 = height - safeBottomPx - h

        // Resting address bar & flanking Back / More when panel is closed (oc == 0)
        val restRect: BoxRect
        val backClosedX: Float
        val backClosedY = toolbarTopY
        val moreClosedX: Float
        val moreClosedY = toolbarTopY
        if (wide) {
            val availW = (width - safeLeftInsetPx - safeRightInsetPx - 2f * outerPadPx).coerceAtLeast(h * 3f)
            val rw = minOf(440f * density, availW)
            val rx = safeLeftInsetPx + (width - safeLeftInsetPx - safeRightInsetPx - rw) / 2f
            val ry = if (position == AddressBarPosition.Top) safeTopPx else toolbarTopY
            restRect = BoxRect(
                left = rx + h + gapPx,
                top = ry,
                width = (rw - 2f * h - 2f * gapPx).coerceAtLeast(80f * density),
                height = h,
            )
            backClosedX = rx
            moreClosedX = rx + rw - h
        } else {
            backClosedX = startPadPx
            moreClosedX = width - endPadPx - h
            restRect = if (position == AddressBarPosition.Top) {
                BoxRect(startPadPx, safeTopPx, (width - startPadPx - endPadPx).coerceAtLeast(80f * density), h)
            } else {
                BoxRect(
                    left = startPadPx + h + gapPx,
                    top = toolbarTopY,
                    width = (width - startPadPx - endPadPx - 2f * h - 2f * gapPx).coerceAtLeast(80f * density),
                    height = h,
                )
            }
        }

        val backPos: BoxRect
        val morePos: BoxRect
        if (wide) {
            val openBackX = lerpFloat(startPadPx, colCenterX, p1) + panelSlideX
            val openBackY = lerpFloat(toolbarTopY, colY0, p1.pow(1.3f))
            val openMoreX = lerpFloat(
                lerpFloat(panelWidthPx - outerPadPx - h, colCenterX + h + 6f * density, p1),
                colCenterX,
                up,
            ) + panelSlideX
            val openMoreY = lerpFloat(toolbarTopY, colY1, up)
            val closedBackY = if (position == AddressBarPosition.Top) safeTopPx else backClosedY
            val closedMoreY = if (position == AddressBarPosition.Top) safeTopPx else moreClosedY
            backPos = BoxRect(
                left = lerpFloat(backClosedX, openBackX, oc),
                top = lerpFloat(closedBackY, openBackY, oc),
                width = h,
                height = h,
            )
            morePos = BoxRect(
                left = lerpFloat(moreClosedX, openMoreX, oc),
                top = lerpFloat(closedMoreY, openMoreY, oc),
                width = h,
                height = h,
            )
        } else {
            backPos = BoxRect(backClosedX, backClosedY, h, h)
            morePos = BoxRect(moreClosedX, moreClosedY, h, h)
        }

        // Open address bar position inside the panel (Separate slot or Merged active row)
        val contentLeft = safeLeftInsetPx + listStartOffset + outerPadPx
        val contentEndPad = if (wide) outerPadPx else endPadPx
        val contentWidth = ((if (wide) panelWidthPx else width) - contentLeft - contentEndPad)
            .coerceAtLeast(80f * density)
        val defaultOpenTop = if (position == AddressBarPosition.Top) {
            safeTopPx
        } else {
            height - safeBottomPx - bottomToolbarRowReserve - h
        }
        val openRect = if (style == AddressBarStyle.Integrated && activeMergedRowInRoot != null) {
            activeMergedRowInRoot
        } else {
            BoxRect(
                left = contentLeft + (if (wide) panelSlideX else 0f),
                top = defaultOpenTop,
                width = contentWidth,
                height = if (style == AddressBarStyle.Integrated) mergedRowHeightPx else h,
            )
        }

        // Scroll-minimized capsule (Doc 07 §2.3)
        val miniScale = 0.74f
        val mw = (minOf(addressTextWidthPx, (restRect.width - 72f * density).coerceAtLeast(60f * density)) *
            miniScale + 22f * density).coerceIn(88f * density, restRect.width)
        val mh = miniHeightPx
        val miniTop = if (position == AddressBarPosition.Top) safeTopPx else (height - safeBottomPx - mh)
        val miniRect = BoxRect(
            left = restRect.left + (restRect.width - mw) / 2f,
            top = miniTop,
            width = mw,
            height = mh,
        )

        val baseRect = lerpBox(lerpBox(restRect, miniRect, m), openRect, oc)

        // In-place editing expansion toward the page (never flies to window center! Doc 07 §2.2)
        val editWidth = if (wide) {
            val anchorStart = if (oc > 0.5f) contentLeft else startPadPx
            minOf(560f * density, (width - anchorStart - safeRightInsetPx - outerPadPx).coerceAtLeast(160f * density))
        } else {
            (width - startPadPx - endPadPx).coerceAtLeast(120f * density)
        }
        val closedEditLeft = ((width - editWidth) / 2f).coerceAtLeast(startPadPx)
        val editLeft = if (wide) lerpFloat(closedEditLeft, contentLeft, oc) else startPadPx

        val effectiveKeyboardBottom = maxOf(
            safeBottomPx,
            imeBottomPx + (if (imeBottomPx > safeBottomPx) 8f * density else 0f),
        )
        val usableTop = safeTopPx
        val usableBottom = (height - effectiveKeyboardBottom).coerceAtLeast(usableTop + h + 16f * density)
        val availableSuggestionRoom = (usableBottom - usableTop - h - 10f * density).coerceAtLeast(0f)
        val suggestionsMaxH = minOf(240f * density, availableSuggestionRoom)
        val sugH = suggestionsHeightPx.coerceIn(0f, suggestionsMaxH)

        val preferAbove = when {
            style == AddressBarStyle.Integrated && wide && oc > 0.5f ->
                openRect.centerY > (usableTop + usableBottom) * 0.5f
            position == AddressBarPosition.Bottom -> true
            else -> false
        }
        val roomAbove = baseRect.top - usableTop
        val roomBelow = usableBottom - (baseRect.top + h)
        val suggestionsAbove = if (sugH <= 0f) {
            preferAbove
        } else if (preferAbove && roomAbove < sugH && roomBelow > roomAbove + 32f * density) {
            false
        } else if (!preferAbove && roomBelow < sugH && roomAbove > roomBelow + 32f * density) {
            true
        } else {
            preferAbove
        }

        val sugGap = if (sugH > 0f) sugH + 8f * density else 0f
        val minEditTop = usableTop + (if (suggestionsAbove) sugGap else 0f)
        val maxEditTop = usableBottom - h - (if (suggestionsAbove) 0f else sugGap)
        val editTop = baseRect.top.coerceIn(minEditTop, maxOf(minEditTop, maxEditTop))
        val editTarget = BoxRect(editLeft, editTop, editWidth, h)

        val finalAddressRect = lerpBox(baseRect, editTarget, e)
        val minimizedWeight = m * (1f - oc) * (1f - e)
        val hitPill = if (minimizedWeight > 0.35f) {
            minimizedCapsuleHitPill(
                visualRect = finalAddressRect,
                position = position,
                minWidthPx = minOf(restRect.width, 196f * density),
                minHeightPx = 48f * density,
            )
        } else {
            finalAddressRect.toPill()
        }

        // Toolbar button visibility & continuous horizontal <-> vertical Space strip morph (Doc 07 §3)
        val buttonOp = ((1f - m * (1f - oc)) * (1f - e)).coerceIn(0f, 1f)
        val buttonScale = lerpFloat(0.72f, 1f, buttonOp)
        val fb = (fw * mv * oc).coerceIn(0f, 1f)
        val forwardRect = BoxRect(
            left = backPos.left,
            top = backPos.top + (h + 8f * density) * fb,
            width = h,
            height = h,
        )

        val hx0 = startPadPx + h + 6f * density
        val hw0 = maxOf(h, (if (wide) panelWidthPx - outerPadPx else width - endPadPx) - h - 6f * density - hx0)
        val hW = lerpFloat(hw0, h, p1)
        val hX = lerpFloat(hx0, colCenterX, p1) + (if (wide) panelSlideX else 0f)
        val horizontalStripRect = BoxRect(hX, toolbarTopY, hW, h)
        val horizontalStripAlpha = if (mv >= 0.5f) {
            0f
        } else {
            val reveal = if (wide || position == AddressBarPosition.Bottom) {
                ((oc * 1.6f) - 0.6f).coerceIn(0f, 1f)
            } else {
                1f
            }
            (buttonOp * reveal).coerceIn(0f, 1f)
        }

        val vt = colY0 + h + 8f * density + (h + 8f * density) * fw
        val ve = lerpFloat(toolbarTopY + h, colY1 - 8f * density, up)
        val vH = lerpFloat(h, (colY1 - 8f * density - vt).coerceAtLeast(h), p2)
        val verticalStripRect = BoxRect(colCenterX + panelSlideX, ve - vH, h, vH)
        val verticalStripAlpha = if (mv >= 0.5f) ((1f - e) * oc).coerceIn(0f, 1f) else 0f

        val settledMinimized = m > 0.7f
        val settledPanelOpen = oc > 0.7f
        val settledClearanceDp = when {
            wide && settledPanelOpen -> 0
            wide && position == AddressBarPosition.Top -> 0
            !wide && position == AddressBarPosition.Top && settledMinimized -> 0
            settledMinimized -> 30
            else -> 62
        }

        return ChromeLayout(
            panelRect = panelRect,
            panelTranslationX = panelSlideX,
            panelTranslationY = panelSlideY,
            panelContentStartPaddingPx = safeLeftInsetPx + listStartOffset + outerPadPx,
            panelContentBottomReservePx = bottomToolbarRowReserve,
            addressRect = finalAddressRect,
            addressHitPill = hitPill,
            restRect = restRect,
            openRect = openRect,
            suggestionsAbove = suggestionsAbove,
            suggestionsMaxHeightPx = suggestionsMaxH,
            toolbar = ToolbarLayout(
                back = backPos,
                forward = forwardRect,
                forwardFactor = fb,
                more = morePos,
                horizontalStrip = horizontalStripRect,
                horizontalStripAlpha = horizontalStripAlpha,
                verticalStrip = verticalStripRect,
                verticalStripAlpha = verticalStripAlpha,
                useVerticalStrip = mv >= 0.5f,
                buttonAlpha = buttonOp,
                buttonScale = buttonScale,
                columnWidthPx = safeLeftInsetPx + colW,
                columnOpacity = q,
            ),
            webStartInsetPx = if (wide) panelWidthPx * oc else 0f,
            settledBottomClearanceDp = settledClearanceDp,
        )
    }
}

/** Updated in root coordinates by layout/layer callbacks, never by a moving pointer receiver. */
internal class HitZones {
    val pills = arrayOfNulls<Pill>(3)
    var addressSlot: BoxRect = BoxRect(0f, 0f, 0f, 0f)
    var horizontalSpaceStrip: Rect = Rect.Zero
    var verticalSpaceStrip: Rect = Rect.Zero
    var panelGrabber: Rect = Rect.Zero
    var panelRect: Rect = Rect.Zero

    fun containsPill(point: Offset): Boolean =
        pills.any { it?.contains(point) == true } || addressSlot.toRect().contains(point)

    fun inSpaceStrip(point: Offset): Boolean =
        horizontalSpaceStrip.contains(point) || verticalSpaceStrip.contains(point)

    val spaces = mutableSetOf<SpaceZones>()
    fun inSpace(point: Offset): Boolean = spaces.any { it.contains(point) }
}

internal class SpaceZones {
    var list = Rect.Zero
    var pins = Rect.Zero
    var blank = Rect.Zero
    fun contains(point: Offset): Boolean =
        list.contains(point) || pins.contains(point) || blank.contains(point)
}
