package app.doubao.wedged.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Doc 07 §3 & §4: Single morphing Toolbar (`Back · [Forward] · Spaces · More`) and central-lens
 * Space Switcher synchronized 1:1 with the tab list pager.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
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
    val flatProgress = (layout.openProgress * (1f - layout.poseProgress)).coerceIn(0f, 1f)
    val flatInsideSidebar = flatProgress > 0.6f && motion.editProgress < 0.4f

    val floatingBaseColor = if (flatInsideSidebar) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val translucentAlpha = lerpFloat(skin.floatingAlpha, 1f, flatProgress)
    val buttonElevation = if (flatInsideSidebar) 0.dp else skin.elevation.dp
    val btnSizeDp = with(density) { stage.barHeightPx.toDp() }
    val pillRadiusDp = btnSizeDp / 2
    val shapeSpec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()

    // 1. Back button (tap -> Back; long-press or right-click -> Forward + History menu; Doc 07 §3)
    if (tb.buttonAlpha > 0.01f) {
        val backInteraction = remember { MutableInteractionSource() }
        val backPressed by backInteraction.collectIsPressedAsState()
        val backHistoryOpen = floatingMenu is FloatingMenu.BackHistory
        val backCorner by animateDpAsState(
            targetValue = when {
                backPressed -> skin.corners.pressed.dp
                backHistoryOpen -> skin.corners.small.dp
                else -> pillRadiusDp
            },
            animationSpec = shapeSpec,
            label = "backCorner",
        )
        val backShape = RoundedCornerShape(backCorner)
        val backPressScale = rememberPressScale(backPressed)
        val backTintBase = if (backHistoryOpen) skin.components.choice.color() else floatingBaseColor
        val backIconColor = if (backHistoryOpen) {
            contentColorFor(backTintBase)
        } else {
            MaterialTheme.colorScheme.onSurface.copy(alpha = if (canBack) 1f else 0.38f)
        }

        Box(
            modifier = Modifier
                .requiredSize(with(density) { tb.back.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.back.left
                    translationY = tb.back.top
                    scaleX = tb.buttonScale * backPressScale
                    scaleY = tb.buttonScale * backPressScale
                    alpha = tb.buttonAlpha
                }
                .frostedSurface(
                    shape = backShape,
                    baseColor = backTintBase,
                    translucentAlpha = translucentAlpha,
                    elevation = buttonElevation,
                    visibilityAlpha = tb.buttonAlpha,
                )
                .combinedClickable(
                    interactionSource = backInteraction,
                    indication = LocalIndication.current,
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
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = WedgedIcons.ArrowBack,
                contentDescription = Ui["nav.back"],
                tint = backIconColor,
                modifier = Modifier.size(20.dp),
            )
        }
    }

    // 2. Forward button (separate button in vertical toolbar ONLY while forward navigation is possible; Doc 07 §3)
    val forwardAlpha = (tb.buttonAlpha * tb.forwardFactor).coerceIn(0f, 1f)
    if (forwardAlpha > 0.01f) {
        val fwInteraction = remember { MutableInteractionSource() }
        val fwPressed by fwInteraction.collectIsPressedAsState()
        val fwCorner by animateDpAsState(
            targetValue = if (fwPressed) skin.corners.pressed.dp else pillRadiusDp,
            animationSpec = shapeSpec,
            label = "fwCorner",
        )
        val fwShape = RoundedCornerShape(fwCorner)
        val fwPressScale = rememberPressScale(fwPressed)
        val fwScale = lerpFloat(0.7f, 1f, tb.forwardFactor) * fwPressScale

        Box(
            modifier = Modifier
                .requiredSize(with(density) { tb.forward.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.forward.left
                    translationY = tb.forward.top
                    scaleX = fwScale
                    scaleY = fwScale
                    alpha = forwardAlpha
                }
                .frostedSurface(
                    shape = fwShape,
                    baseColor = floatingBaseColor,
                    translucentAlpha = translucentAlpha,
                    elevation = buttonElevation,
                    visibilityAlpha = forwardAlpha,
                )
                .clickable(
                    interactionSource = fwInteraction,
                    indication = LocalIndication.current,
                    enabled = canForward && forwardAlpha > 0.5f,
                ) {
                    floatingMenu = null
                    navigate(Navigation.Forward)
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = WedgedIcons.ArrowForward,
                contentDescription = Ui["nav.forward"],
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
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
            baseColor = floatingBaseColor,
            translucentAlpha = translucentAlpha,
            shellAlpha = tb.stripShellAlpha,
            elevation = buttonElevation * tb.stripShellAlpha,
        )
    }

    // 4. More button (opens canonical Doc 07 §6 More Menu, morphs shape & tone while open!)
    if (tb.buttonAlpha > 0.01f) {
        val moreInteraction = remember { MutableInteractionSource() }
        val morePressed by moreInteraction.collectIsPressedAsState()
        val moreOpen = floatingMenu is FloatingMenu.More ||
            (floatingMenu as? FloatingMenu.Page)?.fromMore == true
        val moreCorner by animateDpAsState(
            targetValue = when {
                morePressed -> skin.corners.pressed.dp
                moreOpen -> skin.corners.small.dp
                else -> pillRadiusDp
            },
            animationSpec = shapeSpec,
            label = "moreCorner",
        )
        val moreShape = RoundedCornerShape(moreCorner)
        val morePressScale = rememberPressScale(morePressed)
        val moreBaseColor = if (moreOpen) skin.components.choice.color() else floatingBaseColor
        val moreIconColor = if (moreOpen) contentColorFor(moreBaseColor) else MaterialTheme.colorScheme.onSurface

        Box(
            modifier = Modifier
                .requiredSize(with(density) { tb.more.width.toDp() }, btnSizeDp)
                .graphicsLayer {
                    translationX = tb.more.left
                    translationY = tb.more.top
                    scaleX = tb.buttonScale * morePressScale
                    scaleY = tb.buttonScale * morePressScale
                    alpha = tb.buttonAlpha
                }
                .frostedSurface(
                    shape = moreShape,
                    baseColor = moreBaseColor,
                    translucentAlpha = if (moreOpen) 0.94f else translucentAlpha,
                    elevation = buttonElevation,
                    visibilityAlpha = tb.buttonAlpha,
                )
                .clickable(
                    interactionSource = moreInteraction,
                    indication = LocalIndication.current,
                    enabled = tb.buttonAlpha > 0.5f,
                ) {
                    floatingMenu = if (floatingMenu is FloatingMenu.More) null else FloatingMenu.More(tb.more)
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = WedgedIcons.MoreHoriz,
                contentDescription = Ui["menu.more"],
                tint = moreIconColor,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BrowserSession.SpaceStripBar(
    stage: Stage,
    bounds: BoxRect,
    frame: State<ChromeLayout>,
    vertical: Boolean,
    baseColor: Color,
    translucentAlpha: Float,
    shellAlpha: Float,
    elevation: Dp,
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
    val labelStyle = MaterialTheme.typography.labelLargeEmphasized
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
        } + listOf(42f * stage.density)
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
    val dark = isSystemInDarkTheme()
    val lensColors = remember(spaces, primary, dark) {
        spaces.map { parseAccentColor(it.accentHex, primary).copy(alpha = if (dark) 0.44f else 0.36f) }
    }
    val lensStrokeColors = remember(spaces, primary, dark) {
        spaces.map { parseAccentColor(it.accentHex, primary).copy(alpha = if (dark) 0.55f else 0.42f) }
    }

    val wDp = with(density) { bounds.width.toDp() }
    val hDp = with(density) { bounds.height.toDp() }
    val stripShape = RoundedCornerShape(50)
    val switcher = Ui["a11y.spaceSwitcher"]
    val toolbar = frame.value.toolbar
    val stripVisibility = if (vertical) toolbar.verticalStripAlpha else toolbar.horizontalStripAlpha

    val shellModifier = if (shellAlpha > 0.02f) {
        Modifier.frostedSurface(
            shape = stripShape,
            baseColor = baseColor,
            translucentAlpha = translucentAlpha * shellAlpha,
            elevation = elevation,
            visibilityAlpha = stripVisibility * shellAlpha,
            specularAlpha = skin.specularAlpha * shellAlpha,
        )
    } else {
        Modifier.clip(stripShape)
    }

    Box(
        modifier = Modifier
            .requiredSize(wDp, hDp)
            .semantics { contentDescription = switcher }
            .graphicsLayer {
                translationX = bounds.left
                translationY = bounds.top
                alpha = stripVisibility
            }
            .then(shellModifier),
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
            // Concentric central lens pill with vibrant space accent tint & subtle inner highlight rim.
            Canvas(Modifier.matchParentSize()) {
                val inset = 3.5.dp.toPx()
                val width = if (vertical) (size.width - inset * 2f).coerceAtLeast(12f) else lensSpan
                val height = if (vertical) lensSpan else (size.height - inset * 2f).coerceAtLeast(12f)
                val x = if (vertical) size.width / 2f else lensCenter
                val y = if (vertical) lensCenter else size.height / 2f
                val idx = continuousIdx.roundToInt().coerceIn(0, lensColors.lastIndex)
                val cr = CornerRadius(minOf(width, height) / 2f)
                val topLeft = Offset(x - width / 2f, y - height / 2f)
                val boxSize = Size(width, height)
                drawRoundRect(
                    color = lensColors[idx],
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = cr,
                )
                drawRoundRect(
                    color = lensStrokeColors[idx],
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = cr,
                    style = Stroke(width = 0.85.dp.toPx()),
                )
            }

            if (vertical) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight(Alignment.Top, unbounded = true)
                        .height(with(density) { totalTrackPx.toDp() })
                        .graphicsLayer { translationY = trackOffset },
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
                                    this.alpha = 0.52f + 0.48f * (1f - abs(idx - continuousIdx)).coerceIn(0f, 1f)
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
                        .graphicsLayer { translationX = trackOffset },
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
                                    this.alpha = 0.52f + 0.48f * (1f - abs(idx - continuousIdx)).coerceIn(0f, 1f)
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
