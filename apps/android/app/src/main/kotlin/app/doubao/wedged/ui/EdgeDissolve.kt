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

internal fun Modifier.verticalEdgeDissolve(
    startOverflowPx: () -> Float,
    endOverflowPx: () -> Float,
    maxDepth: Dp = 24.dp,
): Modifier = graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
    drawContent()
    val h = size.height
    if (h <= 2f) return@drawWithContent
    val depthPx = maxDepth.toPx().coerceAtMost(h * 0.45f)
    val (topPx, bottomPx) = computeEdgeDissolveDepths(startOverflowPx(), endOverflowPx(), depthPx)
    if (topPx <= 0.5f && bottomPx <= 0.5f) return@drawWithContent
    val topStop = (topPx / h).coerceIn(0f, 0.48f)
    val bottomStop = (1f - bottomPx / h).coerceIn(0.52f, 1f)
    val stops = buildList {
        if (topStop > 0f) {
            add(0f to Color.Transparent)
            add(topStop to Color.Black)
        } else {
            add(0f to Color.Black)
        }
        if (bottomPx > 0.5f) {
            add(bottomStop to Color.Black)
            add(1f to Color.Transparent)
        } else {
            add(1f to Color.Black)
        }
    }.toTypedArray()
    drawRect(
        brush = Brush.verticalGradient(colorStops = stops),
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
): Modifier = verticalEdgeDissolve(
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
