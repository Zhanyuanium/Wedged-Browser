package app.doubao.wedged.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Doc 07 §3 & §4: Single morphing Toolbar (`Back · [Forward] · Spaces · More`) and central-lens
 * Space Switcher synchronized 1:1 with the tab list pager.
 */
@Composable
internal fun BrowserSession.ToolbarAndSpaces(
    stage: Stage,
    frame: State<ChromeLayout>,
) {
    val density = LocalDensity.current
    val layout = frame.value
    val tb = layout.toolbar
    val tab = model.tab
    val canBack = current() != null && tab?.canGoBack == true
    val canForward = current() != null && tab?.canGoForward == true
    val flatInsideSidebar = layout.openProgress * (1f - layout.poseProgress) > 0.6f && motion.editProgress < 0.4f

    val containerColor = if (flatInsideSidebar) {
        MaterialTheme.colorScheme.surfaceContainerHighest
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val elevationPx = with(density) { (if (flatInsideSidebar) 0.dp else skin.elevation.dp).toPx() }
    val btnShape = RoundedCornerShape(50)
    val btnSizeDp = with(density) { stage.barHeightPx.toDp() }

    // 1. Back button (tap -> Back; long-press or right-click -> Forward + History menu; Doc 07 §3)
    if (tb.buttonAlpha > 0.01f) {
        Surface(
            modifier = Modifier
                .requiredSize(with(density) { tb.back.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.back.left
                    translationY = tb.back.top
                    scaleX = tb.buttonScale
                    scaleY = tb.buttonScale
                    alpha = tb.buttonAlpha * (if (canBack) 1f else 0.48f)
                    this.shape = btnShape
                    shadowElevation = elevationPx * tb.buttonAlpha
                }
                .clip(btnShape)
                .combinedClickable(
                    onClick = {
                        floatingMenu = null
                        if (canBack) navigate(Navigation.Back)
                    },
                    onLongClick = {
                        floatingMenu = FloatingMenu.BackHistory(tb.back)
                    },
                )
                .secondaryClick {
                    floatingMenu = FloatingMenu.BackHistory(tb.back)
                },
            shape = btnShape,
            color = containerColor,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = WedgedIcons.ArrowBack,
                    contentDescription = Ui["nav.back"],
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }

    // 2. Forward button (separate button in vertical toolbar ONLY while forward navigation is possible; Doc 07 §3)
    val forwardAlpha = (tb.buttonAlpha * tb.forwardFactor).coerceIn(0f, 1f)
    if (forwardAlpha > 0.01f) {
        val fwScale = lerpFloat(0.7f, 1f, tb.forwardFactor)
        Surface(
            modifier = Modifier
                .requiredSize(with(density) { tb.forward.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.forward.left
                    translationY = tb.forward.top
                    scaleX = fwScale
                    scaleY = fwScale
                    alpha = forwardAlpha
                    this.shape = btnShape
                    shadowElevation = elevationPx * forwardAlpha
                }
                .clip(btnShape)
                .clickable(enabled = canForward && forwardAlpha > 0.5f) {
                    floatingMenu = null
                    navigate(Navigation.Forward)
                },
            shape = btnShape,
            color = containerColor,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = WedgedIcons.ArrowForward,
                    contentDescription = Ui["nav.forward"],
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }

    // 3. Space Switcher Strip: folds horizontally into a single square at mv=0.5, then unfolds vertically (Doc 07 §3 & §4)
    val vertical = tb.useVerticalStrip
    val strip = if (vertical) tb.verticalStrip else tb.horizontalStrip
    val stripAlpha = if (vertical) tb.verticalStripAlpha else tb.horizontalStripAlpha
    val visible = stripAlpha > 0.01f && model.spaces.isNotEmpty()
    SideEffect {
        zones.verticalSpaceStrip = if (visible && vertical) strip.toRect() else Rect.Zero
        zones.horizontalSpaceStrip = if (visible && !vertical) strip.toRect() else Rect.Zero
    }
    if (visible) {
        SpaceStripBar(
            stage = stage,
            bounds = strip,
            frame = frame,
            vertical = vertical,
            lensCenter = if (vertical) tb.lensCenterY else strip.width / 2f,
            containerColor = containerColor.copy(alpha = containerColor.alpha * tb.stripShellAlpha),
            elevationPx = elevationPx * tb.stripShellAlpha,
        )
    }

    // 4. More button (opens canonical Doc 07 §6 More Menu)
    if (tb.buttonAlpha > 0.01f) {
        Surface(
            modifier = Modifier
                .requiredSize(with(density) { tb.more.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.more.left
                    translationY = tb.more.top
                    scaleX = tb.buttonScale
                    scaleY = tb.buttonScale
                    alpha = tb.buttonAlpha
                    this.shape = btnShape
                    shadowElevation = elevationPx * tb.buttonAlpha
                }
                .clip(btnShape)
                .clickable(enabled = tb.buttonAlpha > 0.5f) {
                    floatingMenu = if (floatingMenu is FloatingMenu.More) null else FloatingMenu.More(tb.more)
                },
            shape = btnShape,
            color = containerColor,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = WedgedIcons.MoreHoriz,
                    contentDescription = Ui["menu.more"],
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun BrowserSession.SpaceStripBar(
    stage: Stage,
    bounds: BoxRect,
    frame: State<ChromeLayout>,
    vertical: Boolean,
    containerColor: androidx.compose.ui.graphics.Color,
    elevationPx: Float,
    lensCenter: Float,
) {
    val density = LocalDensity.current
    val spaces = model.spaces
    if (spaces.isEmpty()) return

    val activeIdx = spaces.indexOfFirst { it.id == model.activeSpaceId }.coerceAtLeast(0)
    val continuousIdx by remember(motion, activeIdx, spaces.size) {
        derivedStateOf {
            motion.continuousSpaceIndex(spaces.size, activeIdx).coerceIn(0f, spaces.lastIndex.toFloat())
        }
    }

    val textMeasurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
    val maxVerticalCellTextPx = (bounds.width - 10f * stage.density).coerceAtLeast(18f * stage.density)

    // Doc 07 §4: "The vertical strip shows full names when all of them fit. Otherwise the entire
    // strip switches to Space icons or initials; it never truncates a name."
    val verticalAllNamesFit = remember(spaces, vertical, maxVerticalCellTextPx, labelStyle) {
        if (!vertical) true
        else spaces.all { sp ->
            textMeasurer.measure(sp.name, style = labelStyle, maxLines = 1).size.width <= maxVerticalCellTextPx
        }
    }

    val itemLabels = remember(spaces, vertical, verticalAllNamesFit) {
        spaces.map { sp ->
            if (!vertical || verticalAllNamesFit) {
                sp.name
            } else {
                cleanSpaceGlyph(sp.iconGlyph)
                    ?: sp.name.firstOrNull { !it.isWhitespace() }?.uppercaseChar()?.toString()
                    ?: "S"
            }
        }
    }

    val hCellWidthsPx = remember(itemLabels, labelStyle, stage.density) {
        itemLabels.map { text ->
            val measured = textMeasurer.measure(text, style = labelStyle, maxLines = 1).size.width.toFloat()
            (measured + 26f * stage.density).coerceAtLeast(44f * stage.density)
        } + listOf(42f * stage.density) // trailing '+' New Space slot
    }
    val vCellHeightPx = 40f * stage.density

    val itemSpansPx = remember(vertical, hCellWidthsPx, vCellHeightPx) {
        if (vertical) List(spaces.size + 1) { vCellHeightPx } else hCellWidthsPx
    }
    val itemCentersPx = remember(itemSpansPx) {
        val centers = FloatArray(itemSpansPx.size)
        var cursor = 0f
        for (i in itemSpansPx.indices) {
            centers[i] = cursor + itemSpansPx[i] / 2f
            cursor += itemSpansPx[i]
        }
        centers
    }
    val totalTrackPx = remember(itemSpansPx) { itemSpansPx.sum() }

    val viewportLen = if (vertical) bounds.height else bounds.width
    val trackOffset by remember(itemCentersPx, lensCenter, activeIdx) {
        derivedStateOf {
            val index = continuousIdx.toInt()
            lensCenter - lerpFloat(itemCentersPx[index], itemCentersPx[index + 1], continuousIdx - index)
        }
    }
    val lensSpan by remember(itemSpansPx, viewportLen, activeIdx, stage.density) {
        derivedStateOf {
            val index = continuousIdx.toInt()
            minOf(
                (viewportLen - 6f * stage.density).coerceAtLeast(16f * stage.density),
                lerpFloat(itemSpansPx[index], itemSpansPx[index + 1], continuousIdx - index),
            )
        }
    }
    val maxFadeDp = with(density) { (minOf(24f * stage.density, (viewportLen - 36f * stage.density).coerceAtLeast(0f) * 0.35f)).toDp() }

    val primary = MaterialTheme.colorScheme.primary
    val lensColors = remember(spaces, primary) {
        spaces.map { parseAccentColor(it.accentHex, primary).copy(alpha = 0.32f) }
    }

    val wDp = with(density) { bounds.width.toDp() }
    val hDp = with(density) { bounds.height.toDp() }
    val stripShape = RoundedCornerShape(50)
    val switcher = Ui["a11y.spaceSwitcher"]

    Surface(
        modifier = Modifier
            .requiredSize(wDp, hDp)
            .semantics { contentDescription = switcher }
            .graphicsLayer {
                translationX = bounds.left
                translationY = bounds.top
                val toolbar = frame.value.toolbar
                alpha = if (vertical) toolbar.verticalStripAlpha else toolbar.horizontalStripAlpha
                this.shape = stripShape
                shadowElevation = elevationPx * alpha
            },
        shape = stripShape,
        color = containerColor,
    ) {
        val dissolveMod = if (vertical) {
            Modifier.verticalEdgeDissolve({ -trackOffset }, { totalTrackPx + trackOffset - viewportLen }, maxDepth = maxFadeDp)
        } else {
            Modifier.horizontalEdgeDissolve({ -trackOffset }, { totalTrackPx + trackOffset - viewportLen }, maxDepth = maxFadeDp)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .then(dissolveMod),
        ) {
            // Vary the lens in draw, without measuring the strip or text on each drag sample.
            Canvas(Modifier.matchParentSize()) {
                val width = if (vertical) size.width else lensSpan
                val height = if (vertical) lensSpan else size.height - 8.dp.toPx()
                val x = if (vertical) size.width / 2f else lensCenter
                val y = if (vertical) lensCenter else size.height / 2f
                drawRoundRect(
                    color = lensColors[continuousIdx.roundToInt()],
                    topLeft = Offset(x - width / 2f, y - height / 2f),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(minOf(width, height) / 2f),
                )
            }

            // Moving Space track beneath the central lens (anchored strictly at TopStart = 0,0)
            if (vertical) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight(Alignment.Top, unbounded = true)
                        .height(with(density) { totalTrackPx.toDp() })
                        .graphicsLayer {
                            translationY = trackOffset
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    spaces.forEachIndexed { idx, sp ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(with(density) { vCellHeightPx.toDp() })
                                .railHover()
                                .clickable {
                                    floatingMenu = null
                                    if (sp.id != model.activeSpaceId) perform { core.switchSpace(sp.id) }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = itemLabels[idx],
                                style = labelStyle,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.graphicsLayer {
                                    this.alpha = 0.55f + 0.45f * (1f - abs(idx - continuousIdx)).coerceIn(0f, 1f)
                                },
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(with(density) { vCellHeightPx.toDp() })
                            .railHover()
                            .clickable {
                                floatingMenu = null
                                createNextSpace()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = WedgedIcons.Add,
                            contentDescription = Ui["space.new"],
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .wrapContentWidth(Alignment.Start, unbounded = true)
                        .width(with(density) { totalTrackPx.toDp() })
                        .graphicsLayer {
                            translationX = trackOffset
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    spaces.forEachIndexed { idx, sp ->
                        val cellW = with(density) { itemSpansPx[idx].toDp() }
                        Box(
                            modifier = Modifier
                                .width(cellW)
                                .fillMaxHeight()
                                .clickable {
                                    floatingMenu = null
                                    val sameSpace = sp.id == model.activeSpaceId
                                    if (!sameSpace) perform { core.switchSpace(sp.id) }
                                    val panelOpenProgress = frame.value.openProgress
                                    if (stage.lifted && (sameSpace || panelOpenProgress < 0.5f)) {
                                        motion.settleDrawer(open = panelOpenProgress < 0.5f)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = itemLabels[idx],
                                style = labelStyle,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.graphicsLayer {
                                    this.alpha = 0.55f + 0.45f * (1f - abs(idx - continuousIdx)).coerceIn(0f, 1f)
                                },
                                maxLines = 1,
                                softWrap = false,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    val addW = with(density) { itemSpansPx.last().toDp() }
                    Box(
                        modifier = Modifier
                            .width(addW)
                            .fillMaxHeight()
                            .clickable {
                                floatingMenu = null
                                createNextSpace()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = WedgedIcons.Add,
                            contentDescription = Ui["space.new"],
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Modifier.railHover(): Modifier {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    return clip(MaterialTheme.shapes.large).hoverable(interactions).then(
        if (hovered) Modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)) else Modifier,
    )
}
