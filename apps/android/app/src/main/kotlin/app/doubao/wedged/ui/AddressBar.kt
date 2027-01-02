package app.doubao.wedged.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import app.doubao.wedged.localfiles.DocumentSource
import app.doubao.wedged.motion.NEW_TAB_SENTINEL_ID
import kotlin.math.abs
import kotlinx.coroutines.delay

/**
 * Doc 07 §2: The single unified Address Bar object across all four states and all four
 * (`style` by `position`) user preference combinations.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BrowserSession.AddressBar(
    stage: Stage,
    layout: ChromeLayout,
    swipeSequence: List<String>,
    centerId: String?,
    panelOpenProgress: Float,
    onMeasuredSuggestionsHeight: (Float) -> Unit,
) {
    val density = LocalDensity.current
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val oc = panelOpenProgress.coerceIn(0f, 1f)
    val editing = motion.editProgress.coerceIn(0f, 1f)
    val minimized = (motion.shrink * (1f - oc) * (1f - editing)).coerceIn(0f, 1f)
    val mergedOpenWeight = if (stage.style == AddressBarStyle.Integrated) {
        (oc * (1f - editing)).coerceIn(0f, 1f)
    } else {
        0f
    }

    val addressInPane = layout.addressInPane && !focused
    val rect = layout.addressRect
    SideEffect {
        zones.addressSlot = if (addressInPane) BoxRect(0f, 0f, 0f, 0f) else layout.addressHitPill.toBoxRect()
        zones.pills[1] = layout.addressHitPill.takeUnless { addressInPane }
        zones.pills[0] = null
        zones.pills[2] = null
    }

    var suggestions by remember { mutableStateOf(emptyList<OmniBarSuggestion>()) }
    var resultFor by remember { mutableStateOf("") }

    fun dismissEditor() {
        focused = false
        manager.clearFocus()
        keyboard?.hide()
    }

    LaunchedEffect(focused) {
        if (focused) {
            floatingMenu = null
            focus.requestFocus()
            keyboard?.show()
        } else {
            manager.clearFocus()
            keyboard?.hide()
        }
    }

    val suggestionInput = query.text
    val local = localInput(suggestionInput)
    LaunchedEffect(focused, suggestionInput, lease, local, Ui.locale) {
        if (!focused) return@LaunchedEffect
        if (local) {
            suggestions = listOf(
                OmniBarSuggestion(
                    "local-document",
                    OmniBarSuggestionKind.NavigateUrl,
                    Ui["file.openLocal"],
                    suggestionInput,
                    suggestionInput,
                    100,
                ),
            )
            resultFor = suggestionInput
            return@LaunchedEffect
        }
        delay(50)
        if (!focused || query.text != suggestionInput) return@LaunchedEffect
        try {
            val ranked = core.queryOmniBar(suggestionInput, 8)
            if (focused && query.text == suggestionInput) {
                suggestions = ranked
                resultFor = suggestionInput
            }
        } catch (e: Exception) {
            report(e)
        }
    }

    LaunchedEffect(suggestions.isEmpty(), focused) {
        if (!focused || suggestions.isEmpty()) onMeasuredSuggestionsHeight(0f)
    }

    fun go() {
        val input = query.text
        val target = current()
        if (input.isBlank()) {
            dismissEditor()
            return
        }
        if (localInput(input)) {
            dismissEditor()
            submitLocal(input)
            return
        }
        perform {
            val options = if (resultFor == input && suggestions.isNotEmpty()) {
                suggestions
            } else {
                core.queryOmniBar(input, 1)
            }
            if (focused && query.text == input && target == current()) {
                val chosen = options.firstOrNull() ?: OmniBarSuggestion(
                    id = "direct",
                    kind = OmniBarSuggestionKind.NavigateUrl,
                    title = input.trim(),
                    subtitle = input.trim(),
                    urlOrAction = if ("://" in input) input.trim() else "https://${input.trim()}",
                    score = 1,
                )
                manager.clearFocus()
                keyboard?.hide()
                submit(chosen)
            }
        }
    }

    // Editor background scrim
    if (focused || editing > 0.01f) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = 0.34f * editing * (1f - motion.backProgress) }
                .background(MaterialTheme.colorScheme.scrim)
                .then(
                    if (focused) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { dismissEditor() }
                    } else Modifier,
                ),
        )
    }

    // Ranked suggestions frosted surface with connected list shapes (Doc 07 §2.2 & §8.5)
    val minOneRowPx = 44f * stage.density
    if (suggestions.isNotEmpty() && layout.suggestionsMaxHeightPx >= minOneRowPx && (focused || editing > 0.01f)) {
        val sugWidthDp = with(density) { rect.width.toDp() }
        val suggestionElevation = (skin.elevation + 2).dp
        val suggestionShape = RoundedCornerShape(skin.corners.panel.dp)
        val maxSugHeightDp = with(density) { layout.suggestionsMaxHeightPx.toDp() }
        val listState = rememberLazyListState()
        val vis = (editing * (1f - motion.backProgress)).coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .requiredWidth(sugWidthDp)
                .heightIn(max = maxSugHeightDp)
                .onSizeChanged { onMeasuredSuggestionsHeight(it.height.toFloat()) }
                .graphicsLayer {
                    val gap = 8.dp.toPx()
                    translationX = rect.left
                    val rawTop = if (layout.suggestionsAbove) {
                        rect.top - size.height - gap
                    } else {
                        rect.bottom + gap
                    }
                    translationY = rawTop.coerceAtLeast(stage.safeTopPx)
                    alpha = vis
                    scaleY = 0.90f + 0.10f * vis
                    transformOrigin = TransformOrigin(0.5f, if (layout.suggestionsAbove) 1f else 0f)
                }
                .frostedSurface(
                    shape = suggestionShape,
                    baseColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    translucentAlpha = skin.panelAlpha,
                    elevation = suggestionElevation,
                    visibilityAlpha = vis,
                ),
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalEdgeDissolve(listState, maxDepth = 24.dp),
            ) {
                itemsIndexed(suggestions, key = { _, it -> it.id }) { index, item ->
                    SuggestionRow(
                        item = item,
                        topOuter = index == 0,
                        bottomOuter = index == suggestions.lastIndex,
                        onClick = {
                            if (!focused) return@SuggestionRow
                            manager.clearFocus()
                            keyboard?.hide()
                            if (local) submitLocal(suggestionInput) else submit(item)
                        },
                    )
                }
            }
        }
    }

    // Extended invisible hit target when minimized so taps/drags keep full touch target away from OS gesture zone (Doc 07 §5)
    if (minimized > 0.35f && !focused) {
        val hitBox = layout.addressHitPill.toBoxRect()
        Box(
            modifier = Modifier
                .requiredSize(
                    with(density) { hitBox.width.toDp() },
                    with(density) { hitBox.height.toDp() },
                )
                .graphicsLayer {
                    translationX = hitBox.left
                    translationY = hitBox.top
                }
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { edit() },
                    onLongClick = {
                        motion.restoreMinimized()
                        floatingMenu = FloatingMenu.Page(layout.restRect)
                    },
                ),
        )
    }

    if (addressInPane) return

    val space = model.space
    val allTabsById = remember(space) {
        space?.tabs.orEmpty().associateBy { it.id }
    }
    val tabFlight by remember(motion) { derivedStateOf { motion.activeFlight?.track == MotionTrack.Tabs } }
    val baseIndex = swipeSequence.indexOf(centerId ?: model.activeTabId).coerceAtLeast(0)
    val continuousTabIdx = if (tabFlight && oc < 0.05f && editing < 0.05f) {
        baseIndex + motion.progress
    } else {
        baseIndex.toFloat()
    }

    val dockedFlatWeight = (oc * (1f - layout.poseProgress) * (1f - editing)).coerceIn(0f, 1f)
    val flatInPanel = oc > 0.6f && editing < 0.4f
    val capsuleBaseColor = when {
        editing > 0.5f -> MaterialTheme.colorScheme.surfaceContainer
        mergedOpenWeight > 0.5f -> MaterialTheme.colorScheme.surfaceContainerHighest
        flatInPanel -> MaterialTheme.colorScheme.surfaceContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val capsuleTranslucentAlpha = lerpFloat(
        lerpFloat(skin.floatingAlpha * (1f - minimized * 0.08f), 0.96f, editing),
        1f,
        dockedFlatWeight,
    )
    val capsuleElevation = if (flatInPanel && editing < 0.2f) {
        0.dp
    } else {
        lerpFloat(skin.elevation.toFloat(), (skin.elevation + 3).toFloat(), editing).dp * (1f - minimized * 0.45f)
    }

    val slotWidthDp = with(density) { rect.width.toDp() }
    val slotHeightDp = with(density) { rect.height.toDp() }
    val slotGapPx = 8f * stage.density

    // Outer fixed slot container: capsules squash inside `[0, rect.width]` and NEVER leave it (Doc 07 §2.3)
    Box(
        modifier = Modifier
            .requiredSize(slotWidthDp, slotHeightDp)
            .graphicsLayer {
                translationX = rect.left
                translationY = rect.top
            },
    ) {
        val renderIndices = if (swipeSequence.isEmpty()) {
            listOf(-1)
        } else {
            (maxOf(0, baseIndex - 1)..minOf(swipeSequence.lastIndex, baseIndex + 1))
        }

        for (seqIndex in renderIndices) {
            val id = swipeSequence.getOrNull(seqIndex)
            val isNewTabSlot = id == NEW_TAB_SENTINEL_ID
            val tabNode = if (id != null && !isNewTabSlot) allTabsById[id] else model.tab
            val delta = if (seqIndex < 0) 0f else (seqIndex - continuousTabIdx)
            val slice = computeCapsuleSlotSlice(delta, rect.width, rect.height, slotGapPx)
            if (!slice.visible) continue

            key(id ?: "__empty_slot__") {
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val pressScale = rememberPressScale(pressed && !focused)

                val sliceWidthDp = with(density) { slice.visibleWidth.toDp() }
                val cornerPx = minOf(
                    rect.height / 2f,
                    slice.visibleWidth / 2f,
                ).coerceAtLeast(4f)
                val cornerDp = with(density) { cornerPx.toDp() }
                val capsuleShape = RoundedCornerShape(cornerDp)
                val visAlpha = slice.alpha

                Box(
                    modifier = Modifier
                        .requiredSize(sliceWidthDp, slotHeightDp)
                        .graphicsLayer {
                            translationX = slice.left
                            scaleX = pressScale
                            scaleY = pressScale
                            alpha = visAlpha
                        }
                        .frostedSurface(
                            shape = capsuleShape,
                            baseColor = capsuleBaseColor,
                            translucentAlpha = capsuleTranslucentAlpha,
                            elevation = capsuleElevation,
                            visibilityAlpha = visAlpha,
                            focusAccentColor = MaterialTheme.colorScheme.primary,
                            focusAccentWeight = editing * 0.65f,
                        )
                        .then(
                            if (!focused) {
                                Modifier
                                    .combinedClickable(
                                        interactionSource = interaction,
                                        indication = LocalIndication.current,
                                        onClickLabel = Ui["address.edit"],
                                        onLongClickLabel = Ui["menu.page"],
                                        onClick = ::edit,
                                        onLongClick = {
                                            motion.restoreMinimized()
                                            floatingMenu = FloatingMenu.Page(rect)
                                        },
                                    )
                                    .secondaryClick {
                                        motion.restoreMinimized()
                                        floatingMenu = FloatingMenu.Page(rect)
                                    }
                            } else Modifier,
                        ),
                ) {
                    // Full-slot-width inner content kept strictly centered inside the squashing capsule (Doc 07 §2.3)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                    ) {
                        Box(
                            modifier = Modifier
                                .wrapContentWidth(Alignment.Start, unbounded = true)
                                .width(slotWidthDp)
                                .fillMaxHeight()
                                .graphicsLayer {
                                    translationX = slice.innerOffsetX
                                },
                        ) {
                            val isPrimaryCapsule = abs(delta) <= 0.5f
                            CapsuleInnerContent(
                                tab = tabNode,
                                rect = rect,
                                textSlotWidthPx = layout.textSlotWidthPx,
                                isNewTabSlot = isNewTabSlot,
                                isPrimaryCapsule = isPrimaryCapsule,
                                editing = editing,
                                minimized = minimized,
                                mergedOpenWeight = mergedOpenWeight,
                                focusRequester = focus,
                                onSubmit = ::go,
                                onClearOrCancel = {
                                    if (query.text.isNotEmpty()) {
                                        query = TextFieldValue()
                                    } else {
                                        dismissEditor()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.CapsuleInnerContent(
    tab: TabNode?,
    rect: BoxRect,
    textSlotWidthPx: Float,
    isNewTabSlot: Boolean,
    isPrimaryCapsule: Boolean,
    editing: Float,
    minimized: Float,
    mergedOpenWeight: Float,
    focusRequester: FocusRequester,
    onSubmit: () -> Unit,
    onClearOrCancel: () -> Unit,
) {
    if (!focused || editing < 0.99f) {
        AddressDisplayContent(tab, rect, textSlotWidthPx, isNewTabSlot, editing, minimized, mergedOpenWeight)
    }

    // Active Editor layer: leading-aligned input + trailing Clear/Cancel button (Doc 07 §2.2)
    if (isPrimaryCapsule && (focused || editing > 0.01f)) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = editing }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val picker = androidx.activity.compose.rememberLauncherForActivityResult(
                androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
            ) { uri ->
                if (uri != null) perform {
                    openIncoming(DocumentSource.Location(uri.toString()))
                }
            }
            SkinIconButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.size(36.dp)) {
                Icon(WedgedIcons.Folder, Ui["file.openLocal"], Modifier.size(19.dp))
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.text.isEmpty()) {
                    Text(
                        text = Ui["address.placeholder"],
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                val addressLabel = Ui["a11y.addressBar"]
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = addressLabel }
                        .focusRequester(focusRequester),
                    enabled = focused,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { onSubmit() }),
                )
            }
            SkinIconButton(
                onClick = onClearOrCancel,
                enabled = focused,
                modifier = Modifier.size(38.dp),
            ) {
                Icon(
                    imageVector = WedgedIcons.Close,
                    contentDescription = if (query.text.isNotEmpty()) Ui["common.clear"] else Ui["common.cancel"],
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/** Shared by the moving capsule and the active rows travelling with the Space pager. */
@Composable
internal fun BrowserSession.AddressDisplayContent(
    tab: TabNode?,
    rect: BoxRect,
    textSlotWidthPx: Float,
    isNewTabSlot: Boolean = false,
    editing: Float = 0f,
    minimized: Float = 0f,
    mergedOpenWeight: Float = 1f,
) {
    val localLabel = localLabel(tab)
    val insecure = !isNewTabSlot && isInsecureWebUrl(tab?.url, localLabel != null)
    val shortAddress = remember(tab?.url, localLabel, Ui.locale) { formatDisplayAddress(tab?.url, localLabel) }
    val addressLabel = if (isNewTabSlot) Ui["tab.new"] else shortAddress.ifBlank { Ui["address.placeholder"] }
    val titleLabel = if (isNewTabSlot) Ui["tab.new"] else tab?.displayTitle(shortAddress) ?: Ui["tab.new"]
    val chromeDetailFade = ((1f - minimized) * 1.5f - 0.5f).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = 1f - editing },
    ) {
        if (chromeDetailFade > 0.01f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 16.dp)
                    .graphicsLayer { alpha = chromeDetailFade },
                contentAlignment = Alignment.Center,
            ) {
                if (isNewTabSlot) {
                    Icon(
                        imageVector = WedgedIcons.Add,
                        contentDescription = Ui["tab.new"],
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                } else {
                    SiteBadge(
                        title = titleLabel,
                        url = tab?.url.orEmpty(),
                        insecure = insecure,
                        isNewTab = (tab?.url == "about:blank" || tab?.url.isNullOrBlank()) && localLabel == null,
                        size = 20.dp,
                    )
                }
            }
        }

        val textWidth = with(LocalDensity.current) { textSlotWidthPx.toDp() }
        val textScale = lerpFloat(1f, MINI_TEXT_SCALE, minimized)
        val textLayer = Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
            .widthIn(max = textWidth)
        val rowSplit = (mergedOpenWeight * 1.35f).coerceIn(0f, 1f)
        if (mergedOpenWeight > 0f) {
            Text(
                text = titleLabel,
                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = addressLineHeight),
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = textLayer.graphicsLayer {
                    alpha = ((mergedOpenWeight - 0.45f) / 0.55f).coerceIn(0f, 1f)
                    translationX = 42.dp.toPx()
                    translationY = (rect.height - size.height) / 2f - addressLineHeight.toPx() * 0.5f
                },
            )
        }
        Text(
            text = addressLabel,
            style = addressTextStyle(insecure),
            color = when {
                insecure -> MaterialTheme.colorScheme.error
                shortAddress.isEmpty() -> MaterialTheme.colorScheme.onSurfaceVariant
                else -> lerp(MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.onSurfaceVariant, mergedOpenWeight)
            },
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = textLayer.graphicsLayer {
                scaleX = textScale
                scaleY = textScale
                translationX = lerpFloat((rect.width - size.width) / 2f, 42.dp.toPx(), mergedOpenWeight)
                translationY = (rect.height - size.height) / 2f + addressLineHeight.toPx() * 0.5f * rowSplit
            },
        )

        if (!isNewTabSlot && chromeDetailFade > 0.01f) {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp)
                    .graphicsLayer { alpha = chromeDetailFade },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val isLoading = tab?.isLoading == true
                SkinIconButton(
                    onClick = {
                        if (minimized > 0.45f) {
                            motion.restoreMinimized()
                        } else {
                            navigate(if (isLoading) Navigation.Stop else Navigation.Reload)
                        }
                    },
                    enabled = chromeDetailFade > 0.4f && tab != null && current()?.owner?.id == tab.id,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = if (isLoading) WedgedIcons.Close else WedgedIcons.Refresh,
                        contentDescription = if (isLoading) Ui["nav.stop"] else Ui["nav.reload"],
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (mergedOpenWeight > 0f && tab != null) {
                    SkinIconButton(
                        onClick = { perform { core.closeTab(tab.id) } },
                        enabled = mergedOpenWeight > 0.5f,
                        modifier = Modifier.width(36.dp * mergedOpenWeight).height(36.dp)
                            .graphicsLayer { alpha = mergedOpenWeight },
                    ) {
                        Icon(
                            imageVector = WedgedIcons.Close,
                            contentDescription = Ui["tab.close"],
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    item: OmniBarSuggestion,
    topOuter: Boolean,
    bottomOuter: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = rememberConnectedShape(
        topOuter = topOuter,
        bottomOuter = bottomOuter,
        pressed = pressed,
        outerRadius = (skin.corners.panel - 8).coerceAtLeast(skin.corners.small).dp,
    )
    val scale = rememberPressScale(pressed)
    val icon = when (item.kind) {
        OmniBarSuggestionKind.WebSearch -> WedgedIcons.Search
        OmniBarSuggestionKind.History -> WedgedIcons.History
        OmniBarSuggestionKind.OpenTab -> WedgedIcons.ViewSidebar
        OmniBarSuggestionKind.LocalProject -> WedgedIcons.Folder
        else -> WedgedIcons.Language
    }
    val kindBadge = when (item.kind) {
        OmniBarSuggestionKind.WebSearch -> Ui["address.search"]
        OmniBarSuggestionKind.OpenTab -> Ui["tab.tabs"]
        OmniBarSuggestionKind.History -> Ui["more.history"]
        OmniBarSuggestionKind.Bookmark -> null
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(skin.components.row.color().copy(alpha = 0.88f))
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.subtitle.isNotBlank() && item.subtitle != item.title) {
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (kindBadge != null) {
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Text(
                    text = kindBadge,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}
