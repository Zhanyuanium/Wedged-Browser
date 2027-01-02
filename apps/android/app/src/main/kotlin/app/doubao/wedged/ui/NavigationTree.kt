package app.doubao.wedged.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.motion.releaseVelocity
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.collectLatest

private const val PIN_GRID_COLUMNS = 4

/**
 * Doc 07 §1: One Panel, Two Poses.
 * The wide sidebar and the narrow tab list are the exact same object: same content, same order,
 * same row design, same gestures. No top button row, no shield button, and active tabs are NEVER
 * hoisted out of their natural tree position.
 */
@Composable
internal fun BrowserSession.NavigationTree(
    stage: Stage,
    frame: State<ChromeLayout>,
    selectedSpaceId: String,
) {
    val density = LocalDensity.current
    val wide = stage.wide
    val pose by remember(frame) { derivedStateOf { frame.value.poseProgress } }
    val openProgress by remember(frame) { derivedStateOf { frame.value.openProgress } }
    val rect by remember(frame) { derivedStateOf { frame.value.panelRect } }
    val chromePadding by remember(frame, density) {
        derivedStateOf {
            val layout = frame.value
            with(density) {
                PaddingValues(
                    start = layout.panelContentStartPaddingPx.toDp(),
                    end = layout.panelContentEndPaddingPx.toDp(),
                    top = layout.panelContentTopPaddingPx.toDp(),
                    bottom = layout.panelContentBottomReservePx.toDp(),
                )
            }
        }
    }
    val scrimVisible by remember(frame) {
        derivedStateOf { frame.value.openProgress * frame.value.poseProgress > 0.01f }
    }
    if (scrimVisible) {
        val scrim = MaterialTheme.colorScheme.scrim
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind { drawRect(scrim, alpha = 0.28f * frame.value.openProgress * pose) }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { motion.settleDrawer(open = false) },
        )
    }

    // Keep the pager and its scroll state alive across the entire pose transition.
    Box(Modifier.fillMaxSize()) {
        val panelW = with(density) { rect.width.toDp() }
        val panelH = with(density) { rect.height.toDp() }
        val radius = with(density) { (stage.barHeightPx / 2f + stage.gapPx).toDp() } * pose
        val panelShape = if (stage.wide && pose > 0f) {
            RoundedCornerShape(radius)
        } else if (stage.position == AddressBarPosition.Bottom) {
            RoundedCornerShape(topStart = radius, topEnd = radius)
        } else {
            RoundedCornerShape(bottomStart = radius, bottomEnd = radius)
        }
        // Smoothly morphs from solid tonal sidebar (pose == 0f) to frosted translucent lifted sheet (pose == 1f).
        val panelTranslucentAlpha = lerpFloat(1f, skin.panelAlpha, pose)
        val panelElevation = (skin.elevation * 1.25f).dp * (openProgress * pose)

        Box(
            modifier = Modifier
                .requiredSize(panelW, panelH)
                .graphicsLayer {
                    val layout = frame.value
                    translationX = layout.panelRect.left + layout.panelTranslationX
                    translationY = layout.panelRect.top + layout.panelTranslationY
                }
                .frostedSurface(
                    shape = panelShape,
                    baseColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    translucentAlpha = panelTranslucentAlpha,
                    elevation = panelElevation,
                    visibilityAlpha = (openProgress * pose).coerceIn(0f, 1f),
                    specularAlpha = skin.specularAlpha * pose,
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = openProgress > 0.05f,
                ) { /* Consume taps on panel surface so they don't pass through to scrim */ },
        ) {
            Box(Modifier.fillMaxSize()) {
                // Distinct tonal vertical toolbar rail inside the continuous sidebar surface (Doc 07 §3 & §7: zero divider lines!)
                if (wide && pose < 1f && frame.value.toolbar.columnOpacity > 0.01f) {
                    val layout = frame.value
                    val colW = with(density) { layout.toolbar.columnWidthPx.toDp() }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(colW)
                            .graphicsLayer { alpha = layout.toolbar.columnOpacity }
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.78f)),
                    )
                }

                val isTopAddress = stage.position == AddressBarPosition.Top
                val isIntegrated = stage.style == AddressBarStyle.Integrated
                val addressSlotReserve = if (isIntegrated) 0.dp else with(density) {
                    (stage.barHeightPx + 8f * stage.density).toDp()
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(chromePadding),
                ) {
                    if (!isTopAddress) {
                        PanelGrabber(
                            pose = pose,
                            onTap = { motion.settleDrawer(open = false) },
                            onBounds = { zones.panelGrabber = it },
                        )
                    }
                    if (isTopAddress && addressSlotReserve > 0.dp) {
                        Spacer(Modifier.height(addressSlotReserve))
                    }

                    SpacePager(stage, frame, selectedSpaceId, Modifier.weight(1f).fillMaxWidth())

                    if (!isTopAddress && addressSlotReserve > 0.dp) {
                        Spacer(Modifier.height(addressSlotReserve))
                    }
                    if (isTopAddress) {
                        PanelGrabber(
                            pose = pose,
                            onTap = { motion.settleDrawer(open = false) },
                            onBounds = { zones.panelGrabber = it },
                        )
                    }
                }
            }
        }
    }

    // Wide mode edge handle: drag to resize (with 350/325dp toolbar hysteresis) or collapse, tap to toggle (Doc 07 §1 & §3)
    if (wide) {
        val webStart by remember(frame) { derivedStateOf { frame.value.webStartInsetPx } }
        WideSidebarEdgeHandle(stage, webStart)
    }
}

/** The strip, list and integrated row share one continuous coordinate. The
 * three page identities change only when crossing a space, never mid-frame. */
@Composable
private fun BrowserSession.SpacePager(
    stage: Stage,
    frame: State<ChromeLayout>,
    selectedSpaceId: String,
    modifier: Modifier,
) {
    val spaces = model.spaces
    val center = spaces.indexOfFirst { it.id == selectedSpaceId }.coerceAtLeast(0)
    // Own scroll states outside the moving three-page window. A page can
    // leave the window entirely and still return to the same pixel.
    val lists = remember { mutableMapOf<String, LazyListState>() }
    LaunchedEffect(spaces) { lists.keys.retainAll(spaces.map { it.id }.toSet()) }
    val addressInPane by remember(frame) { derivedStateOf { frame.value.addressInPane } }
    val position by remember(motion, center, spaces.size) {
        derivedStateOf { motion.continuousSpaceIndex(spaces.size, center) }
    }
    val fade = { abs(motion.spaceProgress()) * 140f * stage.density }

    Box(modifier.clipToBounds().horizontalEdgeDissolve(fade, fade)) {
        for (index in maxOf(center - 1, 0)..minOf(center + 1, spaces.lastIndex)) {
            val space = spaces[index]
            key(space.id) {
                val activeId = remember(space, model.activeTabId) { space.hero(model.activeTabId)?.id }
                val list = lists.getOrPut(space.id) {
                    LazyListState(space.treeTabs.indexOfFirst { it.id == activeId }.coerceAtLeast(0))
                }
                Box(
                    Modifier.fillMaxSize().graphicsLayer {
                        translationX = (index - position) * frame.value.pagerStridePx
                    },
                ) {
                    SpacePaneContent(
                        stage = stage,
                        frame = frame,
                        space = space,
                        activeTabId = activeId,
                        listState = list,
                        isCurrentSpace = index == center,
                        showAddress = index != center || (addressInPane && !focused),
                    )
                }
            }
        }
    }
}

@Composable
private fun PanelGrabber(
    pose: Float,
    onTap: () -> Unit,
    onBounds: (Rect) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp * pose)
            .graphicsLayer { alpha = pose }
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onTap,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 42.dp, height = 4.5.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.52f)),
        )
    }
}

internal data class WideSidebarHandleGeometry(
    val touchLeftPx: Float,
    val touchRightPx: Float,
    val topPx: Float,
    val heightPx: Float,
    val indicatorStartInBoxPx: Float,
    val exclusionBounds: IntRect?,
) {
    // Keep the pixel calculation independent of the Android framework on the JVM.
    val exclusionRect: android.graphics.Rect?
        get() = exclusionBounds?.toAndroidRect()
}

internal fun computeWideSidebarHandleGeometry(
    webStartInsetPx: Float,
    safeLeftInsetPx: Float,
    systemGestureLeftPx: Float,
    viewportHeightPx: Float,
    density: Float,
): WideSidebarHandleGeometry {
    val heightPx = minOf(180f * density, viewportHeightPx).coerceAtLeast(1f)
    val topPx = ((viewportHeightPx - heightPx) / 2f).coerceAtLeast(0f)
    val nearEdge = webStartInsetPx <= maxOf(safeLeftInsetPx, systemGestureLeftPx) + 20f * density
    val touchLeftPx = if (nearEdge) 0f else (webStartInsetPx - 16f * density).coerceAtLeast(0f)
    val touchRightPx = if (nearEdge) {
        maxOf(
            webStartInsetPx + 16f * density,
            safeLeftInsetPx + 32f * density,
            systemGestureLeftPx + 16f * density,
        )
    } else {
        webStartInsetPx + 16f * density
    }
    // Only the visible grip needs to clear the cutout. The hit target reaches the physical edge.
    val indicatorCenterXPx = maxOf(webStartInsetPx, safeLeftInsetPx + 10f * density)
    val exclusionBounds = if (touchLeftPx <= systemGestureLeftPx) {
        val top = topPx.roundToInt()
        IntRect(
            left = 0,
            top = top,
            right = maxOf(touchRightPx, systemGestureLeftPx).roundToInt(),
            bottom = minOf((topPx + heightPx).roundToInt(), top + (200f * density).toInt()),
        )
    } else null
    return WideSidebarHandleGeometry(
        touchLeftPx = touchLeftPx,
        touchRightPx = touchRightPx,
        topPx = topPx,
        heightPx = heightPx,
        indicatorStartInBoxPx = (indicatorCenterXPx - touchLeftPx - 2f * density).coerceAtLeast(0f),
        exclusionBounds = exclusionBounds,
    )
}

@Composable
private fun BrowserSession.WideSidebarEdgeHandle(
    stage: Stage,
    webStartInsetPx: Float,
) {
    val hostView = LocalView.current
    val density = LocalDensity.current
    val geo = computeWideSidebarHandleGeometry(
        webStartInsetPx = webStartInsetPx,
        safeLeftInsetPx = stage.safeLeftInsetPx,
        systemGestureLeftPx = WindowInsets.systemGestures.getLeft(density, LocalLayoutDirection.current).toFloat(),
        viewportHeightPx = stage.height,
        density = stage.density,
    )
    LaunchedEffect(hostView, geo.exclusionBounds) {
        ViewCompat.setSystemGestureExclusionRects(hostView, listOfNotNull(geo.exclusionRect))
    }
    DisposableEffect(hostView) {
        onDispose { ViewCompat.setSystemGestureExclusionRects(hostView, emptyList()) }
    }
    val handleLabel = Ui["a11y.resizeTabList"]
    val currentStage by rememberUpdatedState(stage)
    val currentCollapsible by rememberUpdatedState(sidebarCollapsible)

    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        Box(
            modifier = Modifier
                .requiredSize(
                    width = with(density) { (geo.touchRightPx - geo.touchLeftPx).toDp() },
                    height = with(density) { geo.heightPx.toDp() },
                )
                .graphicsLayer {
                    translationX = geo.touchLeftPx
                    translationY = geo.topPx
                }
                .semantics { contentDescription = handleLabel }
                .systemGestureExclusion()
                .onGloballyPositioned { zones.sidebarHandle = it.boundsInRoot() }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            toggleTabPanel(wide = true)
                        },
                    )
                }
                .pointerInput(Unit) {
                    val velocity = VelocityTracker()
                    var downTimeMs = 0L
                    var startWidthPx = 0f
                    var dragAccumPx = 0f
                    var pendingCollapse = false
                    try {
                        detectDragGestures(
                            orientationLock = Orientation.Horizontal,
                            shouldAwaitTouchSlop = { true },
                            onDragStart = { down, trigger, overSlop ->
                                motion.beginSidebarResize()
                                startWidthPx = if (collapsed) currentStage.safeLeftInsetPx else currentStage.panelWidthPx
                                // The first drag callback only reports travel beyond touch slop.
                                dragAccumPx = trigger.position.x - down.position.x - overSlop.x
                                pendingCollapse = collapsed
                                downTimeMs = down.uptimeMillis
                                velocity.resetTracking()
                                velocity.addPosition(downTimeMs, Offset.Zero)
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                dragAccumPx += dragAmount.x
                                velocity.addPosition(change.uptimeMillis, Offset(dragAccumPx, 0f))
                                val rawWidthDp = (startWidthPx + dragAccumPx - currentStage.safeLeftInsetPx)
                                    .coerceAtLeast(0f) / currentStage.density
                                pendingCollapse = motion.dragSidebarTo(rawWidthDp, currentCollapsible)
                                if (!pendingCollapse && collapsed) collapsed = false
                            },
                            onDragEnd = { up ->
                                dragAccumPx += up.position.x - up.previousPosition.x
                                if (collapsed && pendingCollapse && dragAccumPx > 0f) {
                                    velocity.addPosition(up.uptimeMillis, Offset(dragAccumPx, 0f))
                                    val speed = releaseVelocity(
                                        tracked = velocity.calculateVelocity().x,
                                        distance = dragAccumPx,
                                        elapsedMs = up.uptimeMillis - downTimeMs,
                                        released = true,
                                    )
                                    // Match the pager's 180 ms projection for short outward flicks.
                                    val projectedPx = dragAccumPx + speed * 0.18f
                                    pendingCollapse = projectedPx < COLLAPSE_DRAG_THRESHOLD_DP * currentStage.density
                                }
                                collapsed = pendingCollapse && currentCollapsible
                                motion.endSidebarResize(collapsed)
                            },
                            onDragCancel = {
                                motion.endSidebarResize(collapsed)
                            },
                        )
                    } finally {
                        motion.endSidebarResize(collapsed)
                    }
                },
            contentAlignment = AbsoluteAlignment.CenterLeft,
        ) {
            Box(
                modifier = Modifier
                    .size(width = 4.dp, height = 46.dp)
                    .graphicsLayer { translationX = geo.indicatorStartInBoxPx }
                    .clip(CircleShape)
                    .background(skin.components.slider.color().copy(alpha = 0.62f)),
            )
        }
    }
}

private fun LayoutCoordinates.panelTargetBounds(layout: ChromeLayout): Rect {
    // boundsInRoot clips to the window during a pull. Preserve the full measured size.
    // Ignore the pager's horizontal transform. Its motion must never feed
    // back into the address geometry or invalidate the root during a swipe.
    val origin = Offset(
        layout.panelRect.left + layout.panelContentStartPaddingPx,
        positionInRoot().y - layout.panelTranslationY,
    )
    return Rect(origin, androidx.compose.ui.geometry.Size(size.width.toFloat(), size.height.toFloat()))
}

private class PanelEdgeScroll(
    private val motion: BrowserMotionController,
    private val list: LazyListState,
    private val sign: Float,
    private val travel: Float,
) : NestedScrollConnection {
    var captured by mutableStateOf(false)
        private set

    private fun consume(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || available.y == 0f || !motion.lifted) return Offset.Zero
        if (!captured) {
            val atEdge = if (sign < 0f) !list.canScrollBackward else !list.canScrollForward
            if (!atEdge || available.y * sign >= 0f) return Offset.Zero
            captured = true
        }
        motion.pull(motion.drawerProgress + available.y * sign / travel)
        return Offset(0f, available.y)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource) = consume(available, source)

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        consume(available, source)

    fun finish(velocity: Float = 0f) {
        if (!captured) return
        captured = false
        motion.settleDrawer(velocity * sign / travel)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!captured) return Velocity.Zero
        finish(available.y)
        return Velocity(0f, available.y)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BrowserSession.SpacePaneContent(
    stage: Stage,
    frame: State<ChromeLayout>,
    space: Space,
    activeTabId: String?,
    listState: LazyListState,
    isCurrentSpace: Boolean,
    showAddress: Boolean,
) {
    val density = LocalDensity.current
    val region = remember { SpaceZones() }
    DisposableEffect(region) {
        zones.spaces.add(region)
        onDispose { zones.spaces.remove(region) }
    }

    val isTop = stage.position == AddressBarPosition.Top
    val isIntegrated = stage.style == AddressBarStyle.Integrated
    val pins = space.pinnedTabs
    val tree = space.treeTabs
    val activePinIndex = pins.indexOfFirst { it.id == activeTabId }
    val emptyAddress = isIntegrated && activeTabId == null
    val activeTreeIndex = if (emptyAddress) 0 else tree.indexOfFirst { it.id == activeTabId }

    var listBoundsInRoot by remember { mutableStateOf(Rect.Zero) }
    var tempPinRowBoundsInRoot by remember { mutableStateOf<Rect?>(null) }

    // Re-entering a space must preserve the user's scroll position. Only
    // reveal a newly selected tab within the already visible space.
    var previousSelection by remember { mutableStateOf(model.activeSpaceId to model.activeTabId) }
    LaunchedEffect(model.activeSpaceId, model.activeTabId) {
        val previous = previousSelection
        previousSelection = model.activeSpaceId to model.activeTabId
        if (previous.first == space.id && model.activeSpaceId == space.id &&
            previous.second != model.activeTabId && activeTreeIndex >= 0
        ) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val targetItem = visible.firstOrNull { it.index == activeTreeIndex }
            val viewportEnd = listState.layoutInfo.viewportEndOffset
            if (targetItem == null || targetItem.offset < 0 || targetItem.offset + targetItem.size > viewportEnd) {
                listState.animateScrollToItem(activeTreeIndex)
            }
        }
    }

    val rowHeight = stage.mergedRowHeightPx
    val activeOffset by remember(listState, activeTreeIndex, isIntegrated, rowHeight) {
        derivedStateOf {
            if (!isIntegrated || activeTreeIndex < 0) null
            else listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeTreeIndex }?.offset?.toFloat()
                ?: if (activeTreeIndex < listState.firstVisibleItemIndex) -rowHeight else listBoundsInRoot.height
        }
    }
    val maxY = (listBoundsInRoot.height - rowHeight).coerceAtLeast(0f)
    val topOverflow = (-(activeOffset ?: 0f)).coerceAtLeast(0f)
    val bottomOverflow = ((activeOffset ?: 0f) - maxY).coerceAtLeast(0f)
    val dockedTop = topOverflow > 0f
    val dockedBottom = bottomOverflow > 0f
    if (!isIntegrated || !showAddress) SideEffect { region.address = Rect.Zero }
    if (isCurrentSpace && isIntegrated) {
        val indent = (tree.getOrNull(activeTreeIndex)?.depth ?: 0).coerceIn(0, 5) * 16f * stage.density
        DisposableEffect(space.id, activeTreeIndex, activePinIndex, indent, rowHeight) {
            val bounds = {
                val list = listBoundsInRoot
                when {
                    activePinIndex >= 0 -> tempPinRowBoundsInRoot?.let { BoxRect(it.left, it.top, it.width, it.height) }
                    list.isEmpty -> null
                    else -> activeOffset?.let { offset ->
                        BoxRect(
                            list.left + indent,
                            list.top + offset.coerceIn(0f, (list.height - rowHeight).coerceAtLeast(0f)),
                            (list.width - indent).coerceAtLeast(1f),
                            rowHeight,
                        )
                    }
                }
            }
            mergedRowBounds = bounds
            onDispose { if (mergedRowBounds === bounds) mergedRowBounds = null }
        }
    }
    val nested = remember(listState, stage.pullSign, stage.pullDistance) {
        PanelEdgeScroll(motion, listState, stage.pullSign, stage.pullDistance)
    }

    val canPull = stage.lifted && isCurrentSpace
    if (canPull) {
        LaunchedEffect(nested) {
            try {
                snapshotFlow { nested.captured && !listState.isScrollInProgress }.collectLatest { idle ->
                    if (idle) {
                        withFrameNanos { }
                        nested.finish()
                    }
                }
            } finally {
                nested.finish()
            }
        }
    }

    @Composable
    fun PinnedTilesSection() {
        if (pins.isEmpty()) {
            SideEffect { region.pins = Rect.Zero }
            return
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { region.pins = it.boundsInRoot() },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            pins.chunked(PIN_GRID_COLUMNS).forEach { rowPins ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowPins.forEach { pin ->
                        key(pin.id) {
                            val isPinActive = pin.id == activeTabId
                            val interaction = remember { MutableInteractionSource() }
                            val pressed by interaction.collectIsPressedAsState()
                            val shapeSpec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
                            val corner by animateDpAsState(
                                targetValue = when {
                                    pressed -> skin.corners.pressed.dp
                                    isPinActive -> 22.dp
                                    else -> skin.corners.small.dp
                                },
                                animationSpec = shapeSpec,
                                label = "pinCorner",
                            )
                            val tileShape = RoundedCornerShape(corner)
                            val scale = rememberPressScale(pressed)
                            val choiceTone = skin.components.choice.color()
                            val tileColor = if (isPinActive) choiceTone else skin.components.card.color()
                            val anchor = remember { MenuAnchor() }
                            val shadowTint = MaterialTheme.colorScheme.scrim
                            val pinElevation = skin.elevation

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                                    .onPlaced { anchor.coordinates = it }
                                    .graphicsLayer { scaleX = scale; scaleY = scale }
                                    .then(
                                        if (isPinActive && pinElevation > 0) {
                                            Modifier.dropShadow(tileShape) {
                                                radius = (pinElevation * 0.9f).dp.toPx()
                                                offset = Offset(0f, 2.dp.toPx())
                                                color = shadowTint
                                                alpha = 0.14f
                                            }
                                        } else Modifier,
                                    )
                                    .clip(tileShape)
                                    .background(tileColor)
                                    .combinedClickable(
                                        interactionSource = interaction,
                                        indication = LocalIndication.current,
                                        onClick = { choose(pin.id) },
                                        onLongClick = {
                                            floatingMenu = FloatingMenu.TabContext(
                                                pin.id,
                                                anchor.bounds(),
                                            )
                                        },
                                    )
                                    .secondaryClick {
                                        floatingMenu = FloatingMenu.TabContext(
                                            pin.id,
                                            anchor.bounds(),
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                SiteBadge(
                                    title = pin.displayTitle(formatDisplayAddress(pin.url, localLabel(pin))),
                                    url = pin.url,
                                    insecure = isInsecureWebUrl(pin.url, localLabel(pin) != null),
                                    size = 20.dp,
                                )
                            }
                        }
                    }
                    repeat((PIN_GRID_COLUMNS - rowPins.size).coerceAtLeast(0)) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }

    @Composable
    fun TemporaryMergedPinnedRow() {
        val activePin = pins.getOrNull(activePinIndex)
        if (!isIntegrated || activePin == null) {
            SideEffect { if (isCurrentSpace) tempPinRowBoundsInRoot = null }
            return
        }
        val pointerCol = activePinIndex % PIN_GRID_COLUMNS
        val pointerFraction = (pointerCol + 0.5f) / PIN_GRID_COLUMNS

        Column(Modifier.fillMaxWidth()) {
            if (isTop) {
                PinnedRowPointerTriangle(fraction = pointerFraction, pointingUp = true)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { stage.mergedRowHeightPx.toDp() })
                    .onGloballyPositioned {
                        tempPinRowBoundsInRoot = it.panelTargetBounds(frame.value)
                    },
            ) {
                if (showAddress) MergedAddressRow(activePin, region)
            }
            if (!isTop) {
                PinnedRowPointerTriangle(fraction = pointerFraction, pointingUp = false)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { region.blank = it.boundsInRoot() },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (isTop) {
            PinnedTilesSection()
            TemporaryMergedPinnedRow()
        }

        // Connected Tab Tree + trailing "New tab" card: 2.dp M3E segmented gap with neighbor-aware rounded corners!
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                verticalArrangement = if (!isTop) {
                    Arrangement.spacedBy(2.dp, Alignment.Bottom)
                } else {
                    Arrangement.spacedBy(2.dp, Alignment.Top)
                },
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned {
                        listBoundsInRoot = it.panelTargetBounds(frame.value)
                        region.list = it.boundsInRoot()
                    }
                    .then(if (canPull) Modifier.nestedScroll(nested) else Modifier)
                    .verticalEdgeDissolve(
                        listState,
                        dockedTopCutPx = if (dockedTop) rowHeight else 0f,
                        dockedBottomCutPx = if (dockedBottom) rowHeight else 0f,
                        dockedTopOverflowPx = topOverflow,
                        dockedBottomOverflowPx = bottomOverflow,
                    ),
            ) {
                if (emptyAddress) {
                    item(key = "__empty_address__") { Spacer(Modifier.height(with(density) { rowHeight.toDp() })) }
                }
                itemsIndexed(tree, key = { _, tab -> tab.id }) { index, tab ->
                    val isActive = activePinIndex < 0 && tab.id == activeTabId
                    val indent = (tab.depth.coerceIn(0, 5) * 16).dp
                    if (isActive && isIntegrated) {
                        Spacer(Modifier.height(with(density) { rowHeight.toDp() }))
                    } else {
                        val prev = tree.getOrNull(index - 1)
                        val next = tree.getOrNull(index + 1)
                        val prevIsActive = activePinIndex < 0 && prev?.id == activeTabId
                        val nextIsActive = activePinIndex < 0 && next?.id == activeTabId
                        val topOuter = prev == null || prevIsActive || prev.depth != tab.depth
                        val bottomOuter = next == null || nextIsActive || next.depth != tab.depth
                        StandardTabTreeRow(
                            tab = tab,
                            topOuter = topOuter,
                            bottomOuter = bottomOuter,
                            isActive = isActive,
                            displayTitle = tab.displayTitle(formatDisplayAddress(tab.url, localLabel(tab))),
                            insecure = isInsecureWebUrl(tab.url, localLabel(tab) != null),
                            closeAlwaysVisible = motion.lastInputIsTouch,
                            modifier = Modifier
                                .padding(start = indent)
                                .then(if (isActive) Modifier.padding(vertical = 3.dp) else Modifier),
                            onSelect = { choose(tab.id) },
                            onClose = { perform { core.closeTab(tab.id) } },
                            onContextMenu = { anchor ->
                                floatingMenu = FloatingMenu.TabContext(tab.id, anchor)
                            },
                        )
                    }
                }

                item(key = "__new_tab_row__") {
                    NewTabTreeRow(
                        modifier = Modifier.padding(top = 6.dp),
                        onClick = { open("about:blank", focusEditorWhenBlank = true) },
                    )
                }
            }
            if (showAddress && isIntegrated && activeTreeIndex >= 0) {
                val tab = tree.getOrNull(activeTreeIndex)
                val indent = ((tab?.depth ?: 0).coerceIn(0, 5) * 16).dp
                Box(
                    Modifier.fillMaxWidth()
                        .padding(start = indent)
                        .height(with(density) { rowHeight.toDp() })
                        .graphicsLayer { translationY = (activeOffset ?: 0f).coerceIn(0f, maxY) },
                ) {
                    MergedAddressRow(tab, region, docked = dockedTop || dockedBottom)
                }
            }
        }

        if (!isTop) {
            TemporaryMergedPinnedRow()
            PinnedTilesSection()
        }
    }
}

@Composable
private fun PinnedRowPointerTriangle(fraction: Float, pointingUp: Boolean) {
    val fill = MaterialTheme.colorScheme.surfaceContainerHighest
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(7.dp),
    ) {
        val cx = (size.width * fraction).coerceIn(14.dp.toPx(), (size.width - 14.dp.toPx()).coerceAtLeast(14.dp.toPx()))
        val halfW = 6.dp.toPx()
        val h = size.height
        val path = Path().apply {
            if (pointingUp) {
                moveTo(cx, 0f)
                lineTo(cx - halfW, h)
                lineTo(cx + halfW, h)
            } else {
                moveTo(cx, h)
                lineTo(cx - halfW, 0f)
                lineTo(cx + halfW, 0f)
            }
            close()
        }
        drawPath(path, fill)
    }
}

private class MenuAnchor {
    lateinit var coordinates: LayoutCoordinates

    fun bounds(): BoxRect {
        val rect = coordinates.boundsInRoot()
        return BoxRect(rect.left, rect.top, rect.width, rect.height)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun StandardTabTreeRow(
    tab: TabNode,
    topOuter: Boolean,
    bottomOuter: Boolean,
    isActive: Boolean,
    displayTitle: String,
    insecure: Boolean,
    closeAlwaysVisible: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onContextMenu: (BoxRect) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val rowShape = rememberConnectedShape(
        topOuter = topOuter,
        bottomOuter = bottomOuter,
        selected = isActive,
        pressed = pressed,
        outerRadius = skin.corners.row.dp,
        selectedRadius = 23.dp,
    )
    val scale = rememberPressScale(pressed)
    val showClose = closeAlwaysVisible || hovered
    val anchor = remember { MenuAnchor() }

    val activeBg = skin.components.choice.color()
    val baseRowBg = skin.components.row.color()
    val containerColor = when {
        isActive -> activeBg
        hovered -> androidx.compose.ui.graphics.lerp(baseRowBg, MaterialTheme.colorScheme.onSurface, 0.06f)
        else -> baseRowBg
    }
    val contentColor = if (isActive) {
        contentColorFor(activeBg)
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val shadowTint = MaterialTheme.colorScheme.scrim
    val rowElevation = skin.elevation

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(45.dp)
            .onPlaced { anchor.coordinates = it }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .then(
                if (isActive && rowElevation > 0) {
                    Modifier.dropShadow(rowShape) {
                        radius = (rowElevation * 0.9f).dp.toPx()
                        offset = Offset(0f, 2.dp.toPx())
                        color = shadowTint
                        alpha = 0.14f
                    }
                } else Modifier,
            )
            .clip(rowShape)
            .background(containerColor)
            .hoverable(interactionSource)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onSelect,
                onLongClick = { onContextMenu(anchor.bounds()) },
            )
            .secondaryClick { onContextMenu(anchor.bounds()) }
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SiteBadge(
            title = displayTitle,
            url = tab.url,
            insecure = insecure,
            isNewTab = tab.url == "about:blank" && tab.title.isBlank(),
            size = 20.dp,
        )
        Text(
            text = displayTitle,
            color = contentColor,
            style = if (isActive) MaterialTheme.typography.bodyMediumEmphasized else MaterialTheme.typography.bodyMedium,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showClose) {
            SkinIconButton(
                onClick = onClose,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = WedgedIcons.Close,
                    contentDescription = Ui.format("a11y.closeTab", "title" to displayTitle),
                    tint = contentColor.copy(alpha = 0.72f),
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            Spacer(Modifier.size(34.dp))
        }
    }
}

@Composable
private fun BrowserSession.MergedAddressRow(tab: TabNode?, region: SpaceZones, docked: Boolean = false) {
    val anchor = remember { MenuAnchor() }
    val pageMenu = { floatingMenu = FloatingMenu.Page(anchor.bounds()) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = rememberPressScale(pressed)
    val pillShape = RoundedCornerShape(50)
    val elevation = if (docked) (skin.elevation * 0.85f).dp else (skin.elevation * 0.45f).dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                anchor.coordinates = it
                region.address = it.boundsInRoot()
            }
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .frostedSurface(
                shape = pillShape,
                baseColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                translucentAlpha = 0.96f,
                elevation = elevation,
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = ::edit,
                onLongClick = pageMenu,
            )
            .secondaryClick { pageMenu() },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = constraints.maxWidth.toFloat()
            AddressDisplayContent(
                tab = tab,
                rect = BoxRect(0f, 0f, width, constraints.maxHeight.toFloat()),
                textSlotWidthPx = addressSlotWidth(width, 1f, LocalDensity.current.density),
            )
        }
    }
}

@Composable
private fun NewTabTreeRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = rememberConnectedShape(
        topOuter = true,
        bottomOuter = true,
        pressed = pressed,
        outerRadius = skin.corners.row.dp,
    )
    val scale = rememberPressScale(pressed)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(skin.components.row.color().copy(alpha = 0.72f))
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = WedgedIcons.Add,
            contentDescription = Ui["tab.new"],
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = Ui["tab.new"],
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

internal fun Modifier.secondaryClick(onSecondaryClick: (Offset) -> Unit): Modifier =
    pointerInput(onSecondaryClick) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    val pos = event.changes.firstOrNull()?.position ?: Offset.Zero
                    event.changes.forEach { it.consume() }
                    onSecondaryClick(pos)
                }
            }
        }
    }
