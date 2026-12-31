package app.doubao.wedged.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.doubao.wedged.core.AddressAnchor
import app.doubao.wedged.motion.TrackGeometry
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

internal const val ADDRESS_BAR_STYLE_KEY = "address_bar.style"
internal const val ADDRESS_BAR_POSITION_KEY = "address_bar.position"

internal const val TOOLBAR_VERTICAL_ENTER_DP = 350f
internal const val TOOLBAR_VERTICAL_EXIT_DP = 325f
internal const val DEFAULT_SIDEBAR_WIDTH_DP = 284f
internal const val MIN_SIDEBAR_WIDTH_DP = 220f
internal const val MAX_SIDEBAR_WIDTH_DP = 460f
internal const val MINI_TEXT_SCALE = 0.74f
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

internal fun addressSlotWidth(width: Float, merged: Float, density: Float): Float =
    (width - (84f + 36f * merged) * density).coerceAtLeast(1f)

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
    val lensCenterY: Float,
    val stripShellAlpha: Float,
    val useVerticalStrip: Boolean,
    val buttonAlpha: Float,
    val buttonScale: Float,
    val columnWidthPx: Float,
    val columnOpacity: Float,
)

internal data class ChromeLayout(
    val openProgress: Float,
    val addressInPane: Boolean,
    val poseProgress: Float,
    val panelRect: BoxRect,
    val panelContentEndPaddingPx: Float,
    val panelContentTopPaddingPx: Float,
    val pagerStridePx: Float,
    val textSlotWidthPx: Float,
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
    val addressLineHeightPx: Float = 20f * density,
) {
    val wide: Boolean = width >= 840f * density
    val lifted = !wide || collapsed
    val clampedSidebarDp: Float = sidebarWidthDp.coerceIn(MIN_SIDEBAR_WIDTH_DP, MAX_SIDEBAR_WIDTH_DP)
    val panelWidthPx: Float = if (wide) clampedSidebarDp * density + safeLeftInsetPx else width
    val sidebar: Float = if (wide && !collapsed) panelWidthPx else 0f
    val barHeightPx: Float = 46f * density
    val mergedRowHeightPx: Float = maxOf(56f * density, 2f * addressLineHeightPx + 8f * density).roundToInt().toFloat()
    val miniHeightPx: Float = 24f * density
    private val floatingMarginPx = 14f * density
    val outerPadPx: Float = if (wide) 10f * density else floatingMarginPx
    val gapPx: Float = 8f * density
    val safeTopPx: Float = maxOf(top, 10f * density)
    // Insets already measure from the physical edge. Use one margin on all
    // three sides of the floating bottom group, without a second gap.
    val safeBottomPx = maxOf(bottom, floatingMarginPx)
    private val groupPad = if (wide) outerPadPx else safeBottomPx
    val toolbarTopY: Float = height - safeBottomPx - barHeightPx

    private val topAddress = position == AddressBarPosition.Top
    val pullSign = if (topAddress) 1f else -1f
    private val usableWidth = width - safeLeftInsetPx - safeRightInsetPx
    private val groupWidth = minOf(if (wide) 420f * density else width, usableWidth - 2f * groupPad)
        .coerceAtLeast(80f * density)
    private val groupLeft = safeLeftInsetPx + (usableWidth - groupWidth) / 2f
    // One pin row, three tree rows, the grabber and the address row. A selected
    // pin in integrated mode also needs its pointer and the gap to the tree.
    private val pinAndTree = (44f + 8f + 3 * 44f + 2 * 3f) * density
    private val addressReserve = if (style == AddressBarStyle.Integrated) {
        mergedRowHeightPx + (7f + 8f) * density
    } else barHeightPx + gapPx
    private val toolbarReserve = safeBottomPx + barHeightPx + 10f * density
    val minimumPanelHeight = pinAndTree + addressReserve + 26f * density +
        if (topAddress) safeTopPx else toolbarReserve
    val highPanelHeight = (height - if (topAddress) toolbarReserve else safeTopPx).coerceAtLeast(1f)
    val lowPanelHeight = maxOf(height * 0.4f, minimumPanelHeight).coerceAtMost(highPanelHeight)
    val pullDistance = lowPanelHeight + 24f * density
    val highAnchor = 1f + (highPanelHeight - lowPanelHeight) / pullDistance

    // CSS insets for the document only. The native page stays full height.
    fun documentInsets(shrink: Float, inspecting: Boolean = false): Pair<Int, Int> {
        val address = lerpFloat(barHeightPx, miniHeightPx, shrink.coerceIn(0f, 1f))
        val upper = if (lifted && topAddress) safeTopPx + address + gapPx else top
        val lower = when {
            !wide && inspecting -> gapPx
            !lifted || topAddress && shrink >= 1f -> bottom
            else -> safeBottomPx + (if (topAddress) barHeightPx else address) + gapPx
        }
        return (upper / density).roundToInt() to (lower / density).roundToInt()
    }

    val tabs = TrackGeometry((width - sidebar).coerceAtLeast(1f), 16f * density)

    fun pageStart(open: Float, pose: Float, initialized: Boolean): Int {
        val rail = when {
            !wide -> 0f
            !initialized -> sidebar
            else -> panelWidthPx * open.coerceIn(0f, 1f) * (1f - pose)
        }
        return rail.roundToInt()
    }

    // Only the part of a cutout overlapping the page belongs to the document.
    fun documentSides(inspecting: Boolean): Pair<Int, Int> {
        val left = (safeLeftInsetPx - sidebar).coerceAtLeast(0f)
        val right = if (wide && inspecting) 0f else safeRightInsetPx
        return ceil(left / density).toInt() to ceil(right / density).toInt()
    }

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
        poseProgress: Float = if (lifted) 1f else 0f,
    ): ChromeLayout {
        val oc = panelOpenProgress.coerceIn(0f, 1f)
        val e = editProgress.coerceIn(0f, 1f)
        val m = shrinkProgress.coerceIn(0f, 1f)
        val b = toolbarMorphProgress.coerceIn(0f, 1f)
        val fw = forwardProgress.coerceIn(0f, 1f)

        val h = barHeightPx
        val pose = if (wide) poseProgress.coerceIn(0f, 1f) else 1f
        val docking = 1f - pose
        val dockedAmount = oc * docking
        val colW = 76f * density
        val itemW = 60f * density
        // Fold on the way to the side, then unfold upwards before landing.
        val turn = if (docking < 0.56f) docking / 1.12f else 0.5f + (docking - 0.56f) / 0.88f
        val mv = minOf(b, turn)
        val p1 = (mv * 2f).coerceIn(0f, 1f)
        val p2 = (mv * 2f - 1f).coerceIn(0f, 1f)
        val q = (mv * 3.5f).coerceIn(0f, 1f)
        val up = (p2 * 2f).coerceIn(0f, 1f)
        val liftedHeight = (lowPanelHeight + (panelOpenProgress - 1f).coerceAtLeast(0f) * pullDistance)
            .coerceAtMost(highPanelHeight)
        val liftedPanel = BoxRect(
            groupLeft - groupPad, if (topAddress) 0f else height - liftedHeight,
            groupWidth + 2f * groupPad, liftedHeight,
        )
        val panelRect = lerpBox(BoxRect(0f, 0f, panelWidthPx, height), liftedPanel, pose)
        val panelSlideX = (oc - 1f) * (panelWidthPx + 4f * density) * docking
        val panelSlideY = (oc - 1f) * pullSign * pullDistance * pose
        val startPadding = outerPadPx + safeLeftInsetPx * docking + colW * q
        val topPadding = safeTopPx * (if (topAddress) 1f else docking)
        val reserve = (h + 10f * density) * (1f - (p2 * 1.6f - 0.6f).coerceIn(0f, 1f))
        val bottomPadding = (safeBottomPx + reserve) * (if (topAddress) docking else 1f)
        val contentLeft = panelRect.left + startPadding
        val contentWidth = (panelRect.width - startPadding - outerPadPx).coerceAtLeast(1f)
        // Match Compose's integer measurement of the panel and both padding edges.
        val pagerWidth = panelRect.width.roundToInt() - startPadding.roundToInt() - outerPadPx.roundToInt()

        val colX = panelRect.left + safeLeftInsetPx * docking + (colW - itemW) / 2f
        val railX = colX + panelSlideX
        val colY0 = safeTopPx + 4f * density
        val colY1 = toolbarTopY
        val side = if (topAddress) outerPadPx - groupPad else h + gapPx
        val restRect = BoxRect(
            groupLeft + side, if (topAddress) safeTopPx else toolbarTopY,
            (groupWidth - 2f * side).coerceAtLeast(80f * density), h,
        )
        val backPos = BoxRect(
            lerpFloat(groupLeft, lerpFloat(panelRect.left + groupPad + safeLeftInsetPx * docking, colX, p1), oc),
            lerpFloat(toolbarTopY, colY0, oc * p1.pow(1.3f)),
            lerpFloat(h, itemW, oc * p1), h,
        )
        val moreOpenX = lerpFloat(
            lerpFloat(panelRect.right - groupPad - h, colX + itemW + 6f * density, p1), colX, up,
        )
        val morePos = BoxRect(
            lerpFloat(groupLeft + groupWidth - h, moreOpenX, oc), toolbarTopY,
            lerpFloat(h, itemW, oc * up), h,
        )

        val openHeight = if (style == AddressBarStyle.Integrated) mergedRowHeightPx else h
        val openRect = if (style == AddressBarStyle.Integrated && activeMergedRowInRoot != null) {
            activeMergedRowInRoot
        } else {
            BoxRect(
                contentLeft,
                if (topAddress) panelRect.top + topPadding else panelRect.bottom - bottomPadding - openHeight,
                contentWidth, openHeight,
            )
        }

        val restTextCap = (restRect.width - 84f * density).coerceAtLeast(48f * density)
        val mw = (minOf(addressTextWidthPx, restTextCap) * MINI_TEXT_SCALE + 22f * density)
            .coerceIn(72f * density, restRect.width)
        val mh = miniHeightPx
        val miniTop = if (position == AddressBarPosition.Top) safeTopPx else (height - safeBottomPx - mh)
        val miniRect = BoxRect(
            left = restRect.left + (restRect.width - mw) / 2f,
            top = miniTop,
            width = mw,
            height = mh,
        )

        val closedRect = lerpBox(restRect, miniRect, m)
        val dockedBase = lerpBox(closedRect, openRect, oc)
        val baseRect = when {
            oc == 0f -> closedRect
            oc == 1f -> openRect
            style != AddressBarStyle.Integrated || pose == 0f -> dockedBase
            else -> {
                // Hold the capsule at rest until the moving row reaches it,
                // then follow that row one-to-one for the rest of the pull.
                val movingRowTop = openRect.top + panelSlideY
                val liftedBaseTop = if (topAddress) {
                    maxOf(closedRect.top, movingRowTop)
                } else {
                    minOf(closedRect.top, movingRowTop)
                }
                dockedBase.copy(top = lerpFloat(dockedBase.top, liftedBaseTop, pose))
            }
        }

        // In-place editing expansion toward the page (never flies to window center! Doc 07 §2.2)
        val editWidth = minOf(560f * density, usableWidth - 2f * outerPadPx).coerceAtLeast(120f * density)
        val closedEditLeft = safeLeftInsetPx + (usableWidth - editWidth) / 2f
        val editLeft = lerpFloat(closedEditLeft, contentLeft, dockedAmount)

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
            style == AddressBarStyle.Integrated && oc > 0.5f ->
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
        val merged = if (style == AddressBarStyle.Integrated) oc * (1f - e) else 0f
        val textSlotWidth = if (minimizedWeight > 0f || oc == 0f && e == 0f) restTextCap
            else addressSlotWidth(finalAddressRect.width, merged, density)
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
            left = lerpFloat(backPos.left, railX, p1),
            top = backPos.top + (h + 8f * density) * fb,
            width = itemW,
            height = h,
        )

        // The controls live in the root. Back and More return to the floating
        // group while the rail rides out with the panel. Both strip orientations
        // meet on exactly the same rectangle, even during a partial slide.
        val horizontalStart = lerpFloat(groupLeft, panelRect.left + groupPad + safeLeftInsetPx * docking, oc)
        val horizontalEnd = lerpFloat(groupLeft + groupWidth, panelRect.right - groupPad, oc)
        val stripGap = h + 6f * density
        val hX = lerpFloat(horizontalStart + stripGap, railX, p1)
        val hW = lerpFloat((horizontalEnd - horizontalStart - 2f * stripGap).coerceAtLeast(h), itemW, p1)
        val horizontalStripRect = BoxRect(hX, toolbarTopY, hW, h)
        val reveal = if (topAddress) 1f else (oc * 1.6f - 0.6f).coerceIn(0f, 1f)
        val horizontalStripAlpha = if (mv < 0.5f) buttonOp * lerpFloat(reveal, oc, p1) else 0f

        val vt0 = colY0 + h + gapPx
        val ve = lerpFloat(toolbarTopY + h, colY1 - gapPx, up)
        val v0 = lerpFloat(h, (colY1 - gapPx - vt0).coerceAtLeast(h), p2)
        val vH = (v0 - (h + gapPx) * fw * p2).coerceAtLeast(h)
        val verticalStripRect = BoxRect(railX, ve - vH, itemW, vH)
        val verticalStripAlpha = if (mv >= 0.5f) buttonOp * oc else 0f

        return ChromeLayout(
            openProgress = oc,
            addressInPane = style == AddressBarStyle.Integrated && oc == 1f && e == 0f,
            poseProgress = pose,
            panelRect = panelRect,
            panelContentTopPaddingPx = topPadding,
            panelContentEndPaddingPx = outerPadPx,
            pagerStridePx = pagerWidth.coerceAtLeast(1) + 12f * density,
            textSlotWidthPx = textSlotWidth,
            panelTranslationX = panelSlideX,
            panelTranslationY = panelSlideY,
            panelContentStartPaddingPx = startPadding,
            panelContentBottomReservePx = bottomPadding,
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
                lensCenterY = vH - v0 / 2f,
                stripShellAlpha = 1f - p2,
                useVerticalStrip = mv >= 0.5f,
                buttonAlpha = buttonOp,
                buttonScale = buttonScale,
                columnWidthPx = safeLeftInsetPx * docking + colW * q,
                columnOpacity = q,
            ),
            webStartInsetPx = panelWidthPx * dockedAmount,
        )
    }
}

/** Updated in root coordinates by layout/layer callbacks, never by a moving pointer receiver. */
internal class HitZones {
    val pills = arrayOfNulls<Pill>(3)
    var addressSlot: BoxRect = BoxRect(0f, 0f, 0f, 0f)
    var horizontalSpaceStrip: Rect = Rect.Zero
    var verticalSpaceStrip: Rect = Rect.Zero
    var sidebarHandle: Rect = Rect.Zero
    var panelGrabber: Rect = Rect.Zero

    fun containsPill(point: Offset): Boolean =
        pills.any { it?.contains(point) == true } || addressSlot.toRect().contains(point) ||
            spaces.any { it.address.contains(point) }

    val spaces = mutableSetOf<SpaceZones>()
    fun inSpace(point: Offset): Boolean = spaces.any { it.contains(point) }
}

internal class SpaceZones {
    var list = Rect.Zero
    var pins = Rect.Zero
    var blank = Rect.Zero
    var address = Rect.Zero
    fun contains(point: Offset): Boolean =
        list.contains(point) || pins.contains(point) || blank.contains(point)
}
