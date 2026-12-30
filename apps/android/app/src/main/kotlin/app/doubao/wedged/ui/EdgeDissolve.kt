package app.doubao.wedged.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Pure fade fraction calculator for Doc 07 §7 "Scrolling edges dissolve" (reference depth: 24dp).
 * Dissolves ONLY on edges that still have overflowing content, growing smoothly with scroll distance
 * so an edge at its end has fade = 0f (100% crisp and legible).
 */
internal fun computeEdgeDissolveDepths(
    startOverflowPx: Float,
    endOverflowPx: Float,
    maxDepthPx: Float,
): Pair<Float, Float> {
    if (maxDepthPx <= 0f) return 0f to 0f
    val start = startOverflowPx.coerceIn(0f, maxDepthPx)
    val end = endOverflowPx.coerceIn(0f, maxDepthPx)
    return start to end
}

/** Distances from either edge to the first transparent and first opaque pixels. */
internal data class EdgeMask(val cut: Float, val opaque: Float)

internal fun edgeMask(overflow: Float, cut: Float, depth: Float, dockedOverflow: Float = 0f): EdgeMask {
    val travel = if (cut > 0f) dockedOverflow else overflow
    return EdgeMask(cut, cut + travel.coerceIn(0f, depth))
}

internal fun Modifier.verticalEdgeDissolve(
    startOverflowPx: () -> Float,
    endOverflowPx: () -> Float,
    maxDepth: Dp = 24.dp,
    dockedTopCutPx: Float = 0f,
    dockedBottomCutPx: Float = 0f,
    dockedTopOverflowPx: Float = 0f,
    dockedBottomOverflowPx: Float = 0f,
): Modifier = graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
    val h = size.height
    val visible = h - dockedTopCutPx - dockedBottomCutPx
    if (visible <= 0f) return@drawWithContent
    drawContent()
    val depth = maxDepth.toPx().coerceAtMost(visible / 2f)
    val top = edgeMask(startOverflowPx(), dockedTopCutPx, depth, dockedTopOverflowPx)
    val bottom = edgeMask(endOverflowPx(), dockedBottomCutPx, depth, dockedBottomOverflowPx)
    if (top.opaque == 0f && bottom.opaque == 0f) return@drawWithContent
    // Clamp extends transparent endpoints across the full docked row, including its corners.
    drawRect(
        brush = Brush.verticalGradient(
            top.cut / h to if (top.opaque > 0f) Color.Transparent else Color.Black,
            top.opaque / h to Color.Black,
            1f - bottom.opaque / h to Color.Black,
            1f - bottom.cut / h to if (bottom.opaque > 0f) Color.Transparent else Color.Black,
        ),
        blendMode = BlendMode.DstIn,
    )
}

internal fun Modifier.horizontalEdgeDissolve(
    startOverflowPx: () -> Float,
    endOverflowPx: () -> Float,
    maxDepth: Dp = 24.dp,
): Modifier = graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
    drawContent()
    val w = size.width
    if (w <= 2f) return@drawWithContent
    val depthPx = maxDepth.toPx().coerceAtMost(w * 0.45f)
    val (leftPx, rightPx) = computeEdgeDissolveDepths(startOverflowPx(), endOverflowPx(), depthPx)
    if (leftPx <= 0.5f && rightPx <= 0.5f) return@drawWithContent
    val leftStop = (leftPx / w).coerceIn(0f, 0.48f)
    val rightStop = (1f - rightPx / w).coerceIn(0.52f, 1f)
    val stops = buildList {
        if (leftStop > 0f) {
            add(0f to Color.Transparent)
            add(leftStop to Color.Black)
        } else {
            add(0f to Color.Black)
        }
        if (rightPx > 0.5f) {
            add(rightStop to Color.Black)
            add(1f to Color.Transparent)
        } else {
            add(1f to Color.Black)
        }
    }.toTypedArray()
    drawRect(
        brush = Brush.horizontalGradient(colorStops = stops),
        blendMode = BlendMode.DstIn,
    )
}

internal fun Modifier.verticalEdgeDissolve(
    scrollState: ScrollState,
    maxDepth: Dp = 24.dp,
): Modifier = verticalEdgeDissolve(
    startOverflowPx = { scrollState.value.toFloat() },
    endOverflowPx = { (scrollState.maxValue - scrollState.value).coerceAtLeast(0).toFloat() },
    maxDepth = maxDepth,
)

internal fun Modifier.verticalEdgeDissolve(
    listState: LazyListState,
    maxDepth: Dp = 24.dp,
    dockedTopCutPx: Float = 0f,
    dockedBottomCutPx: Float = 0f,
    dockedTopOverflowPx: Float = 0f,
    dockedBottomOverflowPx: Float = 0f,
): Modifier = verticalEdgeDissolve(
    dockedTopCutPx = dockedTopCutPx,
    dockedBottomCutPx = dockedBottomCutPx,
    dockedTopOverflowPx = dockedTopOverflowPx,
    dockedBottomOverflowPx = dockedBottomOverflowPx,
    startOverflowPx = {
        val info = listState.layoutInfo
        val first = info.visibleItemsInfo.firstOrNull() ?: return@verticalEdgeDissolve 0f
        if (first.index > 0) maxDepth.value * 4f + 100f
        else (-first.offset + info.beforeContentPadding).coerceAtLeast(0).toFloat()
    },
    endOverflowPx = {
        val info = listState.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull() ?: return@verticalEdgeDissolve 0f
        if (last.index < info.totalItemsCount - 1) maxDepth.value * 4f + 100f
        else (last.offset + last.size - (info.viewportEndOffset - info.afterContentPadding))
            .coerceAtLeast(0).toFloat()
    },
    maxDepth = maxDepth,
)
