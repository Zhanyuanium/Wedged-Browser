package app.doubao.wedged.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import kotlin.math.abs

/**
 * Doc 07 §1: One Panel, Two Widths.
 * The wide sidebar and the narrow tab list are the exact same object: same content, same order,
 * same row design, same gestures. No top button row, no shield button, and active tabs are NEVER
 * hoisted out of their natural tree position.
 */
@Composable
internal fun BrowserSession.NavigationTree(
    stage: Stage,
    layout: ChromeLayout,
    selectedSpaceId: String,
    panelOpenProgress: Float,
) {
    val density = LocalDensity.current
    val wide = stage.wide
    val oc = panelOpenProgress.coerceIn(0f, 1f)

    // Narrow mode exposed webpage tap-to-close overlay (never covers full screen; Doc 07 §1)
    if (!wide && oc > 0.01f) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = 0.24f * oc * (1f - motion.backProgress) }
                .background(MaterialTheme.colorScheme.scrim)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { motion.settleDrawer(open = false) },
        )
    }

    if (wide || oc > 0.005f) {
        val panelW = with(density) { layout.panelRect.width.toDp() }
        val panelH = with(density) { layout.panelRect.height.toDp() }
        val panelShape = when {
            wide -> RoundedCornerShape(0.dp)
            stage.position == AddressBarPosition.Bottom ->
                RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
            else ->
                RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)
        }
        val startContentPad = with(density) { layout.panelContentStartPaddingPx.toDp() }
        val endContentPad = with(density) { (if (wide) stage.outerPadPx else stage.endPadPx).toDp() }
        val topSafePad = with(density) {
            (if (wide || stage.position == AddressBarPosition.Top) stage.safeTopPx else 0f).toDp()
        }
        val bottomSafePad = with(density) {
            val base = if (wide || stage.position == AddressBarPosition.Bottom) stage.safeBottomPx else 0f
            (base + layout.panelContentBottomReservePx).toDp()
        }

        Surface(
            modifier = Modifier
                .requiredSize(panelW, panelH)
                .graphicsLayer {
                    translationX = layout.panelRect.left + layout.panelTranslationX
                    translationY = layout.panelRect.top + layout.panelTranslationY
                    shadowElevation = if (wide) 0f else (14.dp.toPx() * oc)
                }
                .onGloballyPositioned { zones.panelRect = it.boundsInRoot() },
            shape = panelShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Box(Modifier.fillMaxSize()) {
                // Internal vertical toolbar zone tint inside the continuous sidebar surface (Doc 07 §3)
                if (wide && layout.toolbar.columnOpacity > 0.01f) {
                    val colW = with(density) { layout.toolbar.columnWidthPx.toDp() }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(colW)
                            .graphicsLayer { alpha = layout.toolbar.columnOpacity }
                            .background(MaterialTheme.colorScheme.surfaceContainer),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(start = colW)
                            .width(1.dp)
                            .graphicsLayer { alpha = layout.toolbar.columnOpacity * 0.5f }
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                }

                // Right border on wide sidebar
                if (wide) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight()
                            .width(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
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
                        .padding(
                            start = startContentPad,
                            end = endContentPad,
                            top = topSafePad,
                            bottom = bottomSafePad,
                        ),
                ) {
                    if (!wide && !isTopAddress) {
                        PanelGrabber(
                            onTap = { motion.settleDrawer(open = false) },
                            onBounds = { zones.panelGrabber = it },
                        )
                    }
                    if (isTopAddress && addressSlotReserve > 0.dp) {
                        Spacer(Modifier.height(addressSlotReserve))
                    }

                    // Multi-Space synchronized pager with horizontal dissolve while paging
                    val spaces = model.spaces
                    val activeIdx = spaces.indexOfFirst { it.id == selectedSpaceId }.coerceAtLeast(0)
                    val spaceFlight = motion.flight.value?.track == MotionTrack.Spaces
                    val spaceProgress = if (spaceFlight) motion.progress else 0f
                    val spaceSwipeActive = abs(spaceProgress) > 0.004f

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clipToBounds()
                            .horizontalEdgeDissolve(
                                startOverflowPx = {
                                    if (spaceSwipeActive) abs(spaceProgress) * 140f * stage.density else 0f
                                },
                                endOverflowPx = {
                                    if (spaceSwipeActive) abs(spaceProgress) * 140f * stage.density else 0f
                                },
                                maxDepth = 24.dp,
                            ),
                    ) {
                        for (i in -1..1) {
                            val space = spaces.getOrNull(activeIdx + i) ?: continue
                            key(space.id) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            val pagerStride = size.width + 12.dp.toPx()
                                            translationX = (i - spaceProgress) * pagerStride
                                        },
                                ) {
                                    SpacePaneContent(
                                        stage = stage,
                                        space = space,
                                        isCurrentSpace = i == 0,
                                        panelFullyOpen = oc > 0.96f && !spaceSwipeActive && motion.editProgress < 0.04f,
                                    )
                                }
                            }
                        }
                    }

                    if (!isTopAddress && addressSlotReserve > 0.dp) {
                        Spacer(Modifier.height(addressSlotReserve))
                    }
                    if (!wide && isTopAddress) {
                        PanelGrabber(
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
        WideSidebarEdgeHandle(stage = stage, panelOpenProgress = oc)
    }
}

@Composable
private fun PanelGrabber(
    onTap: () -> Unit,
    onBounds: (Rect) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp)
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
                .size(width = 40.dp, height = 4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)),
        )
    }
}

@Composable
private fun BrowserSession.WideSidebarEdgeHandle(
    stage: Stage,
    panelOpenProgress: Float,
) {
    val density = LocalDensity.current
    val handleWidthDp = 28.dp
    val handleWidthPx = with(density) { handleWidthDp.toPx() }
    val handleCenterX = (stage.panelWidthPx * panelOpenProgress).coerceIn(8f * stage.density, stage.width - 8f * stage.density)
    val currentStage by rememberUpdatedState(stage)
    val currentCollapsible by rememberUpdatedState(sidebarCollapsible)

    Box(
        modifier = Modifier
            .fillMaxHeight()
            .padding(vertical = 84.dp)
            .requiredWidth(handleWidthDp)
            .graphicsLayer {
                translationX = handleCenterX - handleWidthPx / 2f
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (!collapsed && !currentCollapsible) return@detectTapGestures
                        collapsed = !collapsed
                    },
                )
            }
            .pointerInput(Unit) {
                var startWidthPx = 0f
                var dragAccumPx = 0f
                var pendingCollapse = false
                detectDragGestures(
                    onDragStart = {
                        motion.beginSidebarResize()
                        startWidthPx = if (collapsed) 0f else currentStage.panelWidthPx
                        dragAccumPx = 0f
                        pendingCollapse = collapsed
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        dragAccumPx += dragAmount.x
                        val rawWidthDp = ((startWidthPx + dragAccumPx - currentStage.safeLeftInsetPx).coerceAtLeast(0f)) / currentStage.density
                        pendingCollapse = motion.dragSidebarTo(rawWidthDp, currentCollapsible)
                        if (!pendingCollapse && collapsed) collapsed = false
                    },
                    onDragEnd = {
                        collapsed = pendingCollapse && currentCollapsible
                        motion.endSidebarResize(collapsed)
                    },
                    onDragCancel = {
                        motion.endSidebarResize(collapsed)
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = 4.dp, height = 46.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
        )
    }
}

@Composable
private fun BrowserSession.SpacePaneContent(
    stage: Stage,
    space: Space,
    isCurrentSpace: Boolean,
    panelFullyOpen: Boolean,
) {
    val density = LocalDensity.current
    val region = remember { SpaceZones() }
    DisposableEffect(region) {
        zones.spaces.add(region)
        onDispose { zones.spaces.remove(region) }
    }

    val isTop = stage.position == AddressBarPosition.Top
    val isIntegrated = stage.style == AddressBarStyle.Integrated
    val activeTabId = model.activeTabId
    val pins = space.pinnedTabs
    val tree = space.treeTabs
    val activePinIndex = pins.indexOfFirst { it.id == activeTabId }
    val activeTreeIndex = tree.indexOfFirst { it.id == activeTabId }

    val listState = rememberLazyListState()
    var listBoundsInRoot by remember { mutableStateOf(Rect.Zero) }
    var tempPinRowBoundsInRoot by remember { mutableStateOf<Rect?>(null) }

    // Scroll active tree row into view when active tab changes
    LaunchedEffect(activeTabId, isCurrentSpace) {
        if (isCurrentSpace && activeTreeIndex >= 0) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val targetItem = visible.firstOrNull { it.index == activeTreeIndex }
            val viewportEnd = listState.layoutInfo.viewportEndOffset
            if (targetItem == null || targetItem.offset < 0 || targetItem.offset + targetItem.size > viewportEnd) {
                try { listState.animateScrollToItem(activeTreeIndex) } catch (_: Exception) {}
            }
        }
    }

    // In Integrated mode, dock the active row at the list edge so it never scrolls out of view (Doc 07 §2.1)
    if (isCurrentSpace) {
        val mergedHeightPx = stage.mergedRowHeightPx
        val computedMergedBounds: BoxRect? = remember(
            isIntegrated,
            activePinIndex,
            activeTreeIndex,
            tempPinRowBoundsInRoot,
            listBoundsInRoot,
            listState.firstVisibleItemIndex,
            listState.firstVisibleItemScrollOffset,
            tree,
        ) {
            if (!isIntegrated) {
                null
            } else if (activePinIndex >= 0) {
                tempPinRowBoundsInRoot?.let { r ->
                    BoxRect(r.left, r.top, r.width, r.height)
                }
            } else if (activeTreeIndex >= 0 && listBoundsInRoot.width > 1f && listBoundsInRoot.height > 1f) {
                val tab = tree[activeTreeIndex]
                val indentPx = (tab.depth.coerceIn(0, 5) * 14f) * stage.density
                val visible = listState.layoutInfo.visibleItemsInfo
                val match = visible.firstOrNull { it.index == activeTreeIndex }
                val maxLocalY = (listBoundsInRoot.height - mergedHeightPx).coerceAtLeast(0f)
                val clampedLocalY = when {
                    match != null -> match.offset.toFloat().coerceIn(0f, maxLocalY)
                    activeTreeIndex < listState.firstVisibleItemIndex -> 0f
                    else -> maxLocalY
                }
                BoxRect(
                    left = listBoundsInRoot.left + indentPx,
                    top = listBoundsInRoot.top + clampedLocalY,
                    width = (listBoundsInRoot.width - indentPx).coerceAtLeast(80f * stage.density),
                    height = mergedHeightPx,
                )
            } else {
                null
            }
        }
        SideEffect {
            activeMergedRowBounds = computedMergedBounds
        }
    }

    @Composable
    fun PinnedTilesSection() {
        if (pins.isEmpty()) {
            SideEffect { region.pins = Rect.Zero }
            return
        }
        val columns = minOf(4, pins.size.coerceAtLeast(1))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { region.pins = it.boundsInRoot() },
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            pins.chunked(4).forEach { rowPins ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowPins.forEach { pin ->
                        val isPinActive = pin.id == activeTabId
                        val tileColor = if (isPinActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
                        }
                        var tileRect by remember { mutableStateOf(Rect.Zero) }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .onGloballyPositioned { tileRect = it.boundsInRoot() }
                                .clip(RoundedCornerShape(18.dp))
                                .background(tileColor)
                                .combinedClickable(
                                    onClick = { choose(pin.id, closeNarrowPanel = !stage.wide) },
                                    onLongClick = {
                                        floatingMenu = FloatingMenu.TabContext(
                                            pin.id,
                                            BoxRect(tileRect.left, tileRect.top, tileRect.width, tileRect.height),
                                        )
                                    },
                                )
                                .secondaryClick {
                                    floatingMenu = FloatingMenu.TabContext(
                                        pin.id,
                                        BoxRect(tileRect.left, tileRect.top, tileRect.width, tileRect.height),
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            SiteBadge(
                                title = pin.title,
                                url = pin.url,
                                insecure = isInsecureWebUrl(pin.url, localLabel(pin) != null),
                                size = 20.dp,
                            )
                        }
                    }
                    repeat((columns - rowPins.size).coerceAtLeast(0)) {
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
        val pointerCol = activePinIndex % 4
        val pointerCount = minOf(4, pins.size).coerceAtLeast(1)
        val pointerFraction = (pointerCol + 0.5f) / pointerCount.toFloat()

        Column(Modifier.fillMaxWidth()) {
            if (isTop) {
                PinnedRowPointerTriangle(fraction = pointerFraction, pointingUp = true)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { stage.mergedRowHeightPx.toDp() })
                    .onGloballyPositioned {
                        if (isCurrentSpace) tempPinRowBoundsInRoot = it.boundsInRoot()
                    },
            ) {
                // When panel is animating or swiping Spaces, render the inline row twin; when settled,
                // the single AddressBar object itself sits seamlessly at these exact coordinates.
                if (!isCurrentSpace || !panelFullyOpen) {
                    MergedActiveTabRowTwin(
                        tab = activePin,
                        displayAddress = formatDisplayAddress(activePin.url, localLabel(activePin)),
                        insecure = isInsecureWebUrl(activePin.url, localLabel(activePin) != null),
                        onReload = { navigate(Navigation.Reload) },
                        onClose = { perform { core.closeTab(activePin.id) } },
                    )
                }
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

        // Tab Tree + trailing "New tab" row: NEVER hoists active tab out of tree order!
        // With address bar at bottom, list gravitates toward bottom while preserving top-to-bottom order (Doc 07 §1).
        LazyColumn(
            state = listState,
            verticalArrangement = if (!isTop) {
                Arrangement.spacedBy(3.dp, Alignment.Bottom)
            } else {
                Arrangement.spacedBy(3.dp, Alignment.Top)
            },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .onGloballyPositioned {
                    val b = it.boundsInRoot()
                    listBoundsInRoot = b
                    region.list = b
                }
                .verticalEdgeDissolve(listState, maxDepth = 24.dp),
        ) {
            itemsIndexed(tree, key = { _, tab -> tab.id }) { _, tab ->
                val isActive = activePinIndex < 0 && tab.id == activeTabId
                val indent = (tab.depth.coerceIn(0, 5) * 14).dp
                if (isActive && isIntegrated) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = indent)
                            .height(with(density) { stage.mergedRowHeightPx.toDp() }),
                    ) {
                        if (!isCurrentSpace || !panelFullyOpen) {
                            MergedActiveTabRowTwin(
                                tab = tab,
                                displayAddress = formatDisplayAddress(tab.url, localLabel(tab)),
                                insecure = isInsecureWebUrl(tab.url, localLabel(tab) != null),
                                onReload = { navigate(Navigation.Reload) },
                                onClose = { perform { core.closeTab(tab.id) } },
                            )
                        }
                    }
                } else {
                    StandardTabTreeRow(
                        tab = tab,
                        isActive = isActive,
                        insecure = isInsecureWebUrl(tab.url, localLabel(tab) != null),
                        closeAlwaysVisible = motion.lastInputIsTouch,
                        modifier = Modifier.padding(start = indent),
                        onSelect = { choose(tab.id, closeNarrowPanel = !stage.wide) },
                        onClose = { perform { core.closeTab(tab.id) } },
                        onContextMenu = { anchor ->
                            floatingMenu = FloatingMenu.TabContext(tab.id, anchor)
                        },
                    )
                }
            }

            item(key = "__new_tab_row__") {
                NewTabTreeRow(
                    onClick = { open("about:blank", focusEditorWhenBlank = true) },
                )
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
    val borderColor = MaterialTheme.colorScheme.outlineVariant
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
        drawPath(path, borderColor)
    }
}

@Composable
private fun StandardTabTreeRow(
    tab: TabNode,
    isActive: Boolean,
    insecure: Boolean,
    closeAlwaysVisible: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onContextMenu: (BoxRect) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val showClose = closeAlwaysVisible || hovered
    var rowRect by remember { mutableStateOf(Rect.Zero) }

    val containerColor = when {
        isActive -> MaterialTheme.colorScheme.secondaryContainer
        hovered -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }
    val contentColor = if (isActive) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val displayTitle = tab.title.takeUnless { it.isBlank() || it == "about:blank" }
        ?: tab.url.takeUnless { it.isBlank() || it == "about:blank" }
        ?: "新标签页"

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .onGloballyPositioned { rowRect = it.boundsInRoot() }
            .clip(RoundedCornerShape(18.dp))
            .background(containerColor)
            .hoverable(interactionSource)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onSelect,
                onLongClick = {
                    onContextMenu(BoxRect(rowRect.left, rowRect.top, rowRect.width, rowRect.height))
                },
            )
            .secondaryClick {
                onContextMenu(BoxRect(rowRect.left, rowRect.top, rowRect.width, rowRect.height))
            }
            .padding(start = 12.dp, end = 4.dp),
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
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(14.dp))
                .graphicsLayer { alpha = if (showClose) 1f else 0f }
                .then(
                    if (showClose) Modifier.clickable(onClick = onClose) else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = WedgedIcons.Close,
                contentDescription = "关闭标签页",
                tint = contentColor.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
internal fun MergedActiveTabRowTwin(
    tab: TabNode,
    displayAddress: String,
    insecure: Boolean,
    onReload: () -> Unit,
    onClose: () -> Unit,
) {
    val displayTitle = tab.title.takeUnless { it.isBlank() || it == "about:blank" } ?: "新标签页"
    val subAddress = displayAddress.ifBlank { "输入网址或搜索" }
    Surface(
        modifier = Modifier.fillMaxSize(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 4.dp),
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
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subAddress,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (insecure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (insecure) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onReload, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = WedgedIcons.Refresh,
                    contentDescription = "刷新",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = WedgedIcons.Close,
                    contentDescription = "关闭标签页",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun NewTabTreeRow(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = WedgedIcons.Add,
            contentDescription = "新建标签页",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = "新建标签页",
            style = MaterialTheme.typography.bodyMedium,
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
