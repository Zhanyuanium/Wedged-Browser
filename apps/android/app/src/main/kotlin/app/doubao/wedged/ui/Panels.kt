package app.doubao.wedged.ui

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.doubao.wedged.BuildConfig
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import app.doubao.wedged.devtools.AndroidDevToolsService
import app.doubao.wedged.localfiles.DocumentSource
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@Composable
internal fun BrowserSession.Panels(
    stage: Stage,
    candidate: PwaManifestCandidate?,
) {
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform { openIncoming(DocumentSource.Location(uri.toString())) }
    }

    val activePage = current()
    val effectivePwaCandidate = candidate ?: activePage?.let {
        services.webViewHost?.manifest(it)?.collectAsState()?.value
    }

    Box(Modifier.fillMaxSize()) {
        // Recover inaccessible documents through the single-file picker.
        if (panel == null && floatingMenu == null) {
            val failed = localDocument(model.tab)?.failed?.collectAsState()?.value
            if (!focused && activePage != null && failed == true && (!stage.lifted || motion.drawerProgress < 0.05f)) {
                val density = LocalDensity.current
                val bottomPx = if (stage.lifted) {
                    stage.height - stage.toolbarTopY + 16f * stage.density
                } else {
                    stage.safeBottomPx + 24f * stage.density
                }
                Box(
                    modifier = Modifier.fillMaxSize().padding(
                        start = with(density) { maxOf(stage.sidebar, stage.safeLeftInsetPx).toDp() },
                        end = with(density) { stage.safeRightInsetPx.toDp() },
                        bottom = with(density) { bottomPx.toDp() },
                    ),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    SkinButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(Ui["file.choose"])
                    }
                }
            }
        }

        val scheme = MaterialTheme.motionScheme
        val spatial = scheme.defaultSpatialSpec<IntOffset>()
        val effects = scheme.defaultEffectsSpec<Float>()
        AnimatedVisibility(
            visible = findVisible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = slideInVertically(spatial) { -it } + fadeIn(effects),
            exit = slideOutVertically(spatial) { -it } + fadeOut(effects),
        ) {
            FindInPageBar(stage, Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp))
        }

        FloatingMenuOverlay(stage, effectivePwaCandidate) {
            floatingMenu = null
            filePicker.launch(arrayOf("*/*"))
        }

        val inspecting = panel == Panel.Inspector
        AnimatedVisibility(
            visible = inspecting,
            modifier = Modifier.align(Alignment.BottomEnd).imePadding(),
            enter = if (stage.wide) slideInHorizontally(spatial) { it } else slideInVertically(spatial) { it },
            exit = if (stage.wide) slideOutHorizontally(spatial) { it } else slideOutVertically(spatial) { it },
        ) {
            Inspector(stage)
        }

        val selected = panel?.takeUnless { it == Panel.Inspector }
        val displayed = retainDuringExit(selected)
        AnimatedVisibility(
            visible = selected != null,
            enter = fadeIn(effects),
            exit = fadeOut(effects),
        ) {
            Box(
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.34f))
                    .clickable(remember { MutableInteractionSource() }, indication = null) { closePanel() },
            )
        }

        val scale = if (stage.wide) 0.96f else 0.94f
        val scaleSpec = scheme.defaultSpatialSpec<Float>()
        val enter = if (stage.wide) slideInHorizontally(spatial) { it / 3 } else slideInVertically(spatial) { it / 3 }
        val exit = if (stage.wide) slideOutHorizontally(spatial) { it / 3 } else slideOutVertically(spatial) { it / 3 }
        AnimatedVisibility(
            visible = selected != null,
            modifier = Modifier.align(if (stage.wide) Alignment.CenterEnd else Alignment.BottomCenter)
                .safeDrawingPadding().imePadding().padding(16.dp),
            enter = enter + scaleIn(scaleSpec, initialScale = scale) + fadeIn(effects),
            exit = exit + scaleOut(scaleSpec, targetScale = scale) + fadeOut(effects),
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth()
                    .fillMaxHeight(if (stage.wide) 0.92f else 0.78f)
                    .graphicsLayer {
                        val distance = motion.backProgress * 0.28f
                        alpha = 1f - motion.backProgress * 0.45f
                        if (stage.wide) translationX = size.width * distance
                        else translationY = size.height * distance
                    },
                shape = MaterialTheme.shapes.extraLarge,
                color = skin.components.dialog.color(),
                shadowElevation = skin.elevation.dp,
            ) {
                AnimatedContent(
                    targetState = checkNotNull(displayed),
                    transitionSpec = { panelTransition(spatial, effects) },
                    label = "Secondary panel",
                ) { destination ->
                    PanelContent(destination, effectivePwaCandidate)
                }
            }
        }
    }
}

@Composable
private fun <T : Any> retainDuringExit(current: T?): T? {
    var previous by remember { mutableStateOf(current) }
    if (current != null) SideEffect { previous = current }
    return current ?: previous
}

private fun panelTransition(
    spatial: FiniteAnimationSpec<IntOffset>,
    effects: FiniteAnimationSpec<Float>,
    direction: Int = 1,
): ContentTransform =
    (slideInHorizontally(spatial) { direction * it / 3 } + fadeIn(effects)) togetherWith
        (slideOutHorizontally(spatial) { -direction * it / 3 } + fadeOut(effects))

@Composable
private fun BrowserSession.PanelContent(selected: Panel, candidate: PwaManifestCandidate?) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = Ui[selected.key],
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            FilledTonalIconButton(onClick = ::closePanel, modifier = Modifier.size(36.dp)) {
                Icon(WedgedIcons.Close, contentDescription = Ui["common.close"], modifier = Modifier.size(18.dp))
            }
        }

        if (selected == Panel.Popup) {
            val page = current()
            LaunchedEffect(page) {
                if (panel == Panel.Popup && (page == null || page != popupTarget)) closePanel()
            }
            Auxiliary(services.extensions?.popup?.collectAsState()?.value, SurfaceRole.ExtensionPopup)
        } else {
            val scroll = rememberScrollState()
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalEdgeDissolve(scroll).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (selected) {
                    Panel.Settings -> Settings()
                    Panel.Extensions -> Extensions()
                    Panel.Shield -> Shield()
                    Panel.History -> HistoryPanel()
                    Panel.Downloads -> DownloadsPanel()
                    Panel.Apps -> Apps(candidate)
                    Panel.Inspector, Panel.Popup -> Unit
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun BrowserSession.FloatingMenuOverlay(
    stage: Stage,
    pwaCandidate: PwaManifestCandidate?,
    onOpenFilePicker: () -> Unit,
) {
    val menu = retainDuringExit(floatingMenu)
    val context = LocalContext.current
    val anchor = menu?.anchor ?: BoxRect(0f, 0f, 0f, 0f)
    val margin = 16f * stage.density
    val width = 244f * stage.density
    val x = (anchor.centerX - width / 2f).coerceIn(margin, (stage.width - width - margin).coerceAtLeast(margin))
    val below = anchor.centerY < stage.height * 0.48f
    val pivot = TransformOrigin(((anchor.centerX - x) / width).coerceIn(0f, 1f), if (below) 0f else 1f)
    val scheme = MaterialTheme.motionScheme
    val spatial = scheme.fastSpatialSpec<Float>()
    val slide = scheme.fastSpatialSpec<IntOffset>()
    val effects = scheme.defaultEffectsSpec<Float>()
    val maxHeight = with(LocalDensity.current) {
        (stage.height - stage.safeTopPx - stage.safeBottomPx - 2f * margin).coerceAtLeast(1f).toDp()
    }
    if (floatingMenu != null) {
        Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) {
            floatingMenu = null
        })
    }
    AnimatedVisibility(
        visible = floatingMenu != null,
        modifier = Modifier.layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            val desired = if (below) anchor.bottom + stage.gapPx else anchor.top - child.height - stage.gapPx
            val minY = stage.safeTopPx + margin
            val maxY = (stage.height - stage.safeBottomPx - margin - child.height).coerceAtLeast(minY)
            layout(child.width, child.height) {
                child.place(x.roundToInt(), desired.coerceIn(minY, maxY).roundToInt())
            }
        },
        enter = scaleIn(spatial, initialScale = 0.86f, transformOrigin = pivot) + fadeIn(effects),
        exit = scaleOut(spatial, targetScale = 0.86f, transformOrigin = pivot) + fadeOut(effects),
    ) {
        Surface(
            modifier = Modifier.requiredWidth(244.dp).heightIn(max = maxHeight),
            shape = MaterialTheme.shapes.large,
            color = skin.components.menu.color(),
            shadowElevation = skin.elevation.dp,
        ) {
            AnimatedContent(
                targetState = checkNotNull(menu),
                transitionSpec = { panelTransition(slide, effects, if (targetState is FloatingMenu.More) -1 else 1) },
                label = "Menu page",
            ) { page ->
                val scroll = rememberScrollState()
                Column(
                    Modifier.fillMaxWidth().verticalEdgeDissolve(scroll).verticalScroll(scroll).padding(8.dp),
                ) {
                    when (page) {
                        is FloatingMenu.Page, is FloatingMenu.More ->
                            ChromeMenu(stage, page, pwaCandidate, context, onOpenFilePicker)
                        is FloatingMenu.BackHistory -> BackHistoryMenuContent()
                        is FloatingMenu.TabContext -> TabContextMenuContent(page.tabId)
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.ChromeMenu(
    stage: Stage,
    page: FloatingMenu,
    candidate: PwaManifestCandidate?,
    context: Context,
    openFile: () -> Unit,
) {
    val tab = model.tab
    val url = tab?.url?.takeUnless { it.isBlank() || it == "about:blank" }
    val local = localLabel(tab)
    val request = ChromeContext(
        wide = stage.wide, sidebarOpen = stage.wide && !collapsed,
        liftedOpen = stage.lifted && motion.drawerProgress > .5f,
        sidebarCollapsible = sidebarCollapsible, hasTab = tab != null,
        isPinned = tab?.isPinned == true, hasUrl = url != null,
        canShare = url != null && local == null && !tab.isLocalProject,
        canInstallPwa = services.pwa != null && candidate != null,
        canDevtools = services.devTools != null && current() != null,
        directDist = BuildConfig.DIRECT_DIST,
        hasExtensions = model.extensions.isNotEmpty(), hasPwaApps = model.pwaApps.isNotEmpty(),
    )
    var tree by remember { mutableStateOf<ChromeMenus?>(null) }
    LaunchedEffect(request, Ui.locale) {
        try { tree = core.chromeMenus(request) } catch (e: Exception) { report(e) }
    }
    val menus = tree ?: return
    val entries = when {
        page is FloatingMenu.More -> menus.moreMenu
        page is FloatingMenu.Page && page.fromMore -> {
            MenuRow(Ui["menu.more"], WedgedIcons.ArrowBack, onClick = ::back)
            MenuDivider()
            menus.moreMenu.first { it.id == "more.thisPage" }.children
        }
        else -> menus.pageMenu
    }
    for (entry in entries) {
        if (!entry.visible) continue
        if (entry.isSeparator) {
            MenuDivider()
            continue
        }
        val icon = when (entry.id) {
            "page.share" -> WedgedIcons.Share
            "page.copyLink" -> WedgedIcons.ContentCopy
            "tab.pin" -> WedgedIcons.PushPin
            "page.find" -> WedgedIcons.Search
            "page.contentBlocking" -> WedgedIcons.Shield
            "page.extensions" -> WedgedIcons.Extension
            "page.installPwa", "more.webApps" -> WedgedIcons.InstallMobile
            "page.devtools" -> WedgedIcons.Code
            "more.privateWindow" -> WedgedIcons.VisibilityOff
            "more.history" -> WedgedIcons.History
            "more.downloads" -> WedgedIcons.Download
            "more.settings" -> WedgedIcons.Settings
            "more.openFile" -> WedgedIcons.Folder
            "more.thisPage" -> WedgedIcons.Language
            else -> WedgedIcons.ViewSidebar
        }
        MenuRow(
            title = entry.label, leadingIcon = icon,
            enabled = entry.enabled && entry.id != "more.privateWindow" &&
                (entry.id != "page.find" || current() != null),
            trailingIcon = when {
                entry.children.isNotEmpty() -> WedgedIcons.ChevronRight
                entry.id == "tab.pin" && request.isPinned -> WedgedIcons.Check
                else -> null
            },
            onClick = {
                floatingMenu = null
                when (entry.id) {
                    "more.thisPage" -> floatingMenu = FloatingMenu.Page(page.anchor, fromMore = true)
                    "page.share" -> perform {
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, tab?.title)
                            .putExtra(Intent.EXTRA_TEXT, url)
                        context.startActivity(Intent.createChooser(send, entry.label))
                    }
                    "page.copyLink" -> {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(entry.label, local ?: url))
                        infoBanner = Ui["page.linkCopied"]
                    }
                    "tab.pin" -> if (tab != null) perform { core.togglePinTab(tab.id) }
                    "page.find" -> openFindInPage()
                    "page.contentBlocking" -> panel = Panel.Shield
                    "page.extensions" -> panel = Panel.Extensions
                    "page.installPwa", "more.webApps" -> panel = Panel.Apps
                    "page.devtools" -> panel = Panel.Inspector
                    "more.history" -> panel = Panel.History
                    "more.downloads" -> panel = Panel.Downloads
                    "more.openFile" -> openFile()
                    "more.openSidebar", "more.closeSidebar", "more.openTabList", "more.closeTabList" ->
                        toggleTabPanel(stage.wide)
                    "more.settings" -> panel = Panel.Settings
                }
            },
        )
    }
}

@Composable
private fun BrowserSession.BackHistoryMenuContent() {
    val lease = current()
    val tab = model.tab
    val history = remember(lease, tab?.url, tab?.canGoBack, tab?.canGoForward) {
        if (lease != null) services.webViewHost?.backForwardHistory(lease).orEmpty() else emptyList()
    }
    if (lease != null && tab?.canGoForward == true) {
        MenuRow(
            title = Ui["nav.forward"],
            leadingIcon = WedgedIcons.ArrowForward,
            onClick = {
                floatingMenu = null
                navigate(Navigation.Forward)
            },
        )
        if (history.isNotEmpty()) MenuDivider()
    }
    val navigableHistory = history.filter { !it.isCurrent }
    if (navigableHistory.isEmpty() && tab?.canGoForward != true) {
        MenuRow(
            title = Ui["history.noMore"],
            leadingIcon = WedgedIcons.History,
            enabled = false,
            onClick = {},
        )
    } else {
        navigableHistory.take(10).forEach { entry ->
            MenuRow(
                title = entry.title,
                leadingIcon = if (entry.offset > 0) WedgedIcons.ArrowForward else WedgedIcons.History,
                onClick = {
                    floatingMenu = null
                    if (lease != null) services.webViewHost?.goBackOrForward(lease, entry.offset)
                },
            )
        }
    }
}

@Composable
private fun BrowserSession.TabContextMenuContent(tabId: String) {
    var items by remember(tabId, Ui.locale) { mutableStateOf<List<ContextMenuItem>?>(null) }
    var moveSubmenu by remember(tabId, Ui.locale) { mutableStateOf<List<ContextMenuItem>?>(null) }
    LaunchedEffect(tabId, Ui.locale) {
        runCatching { core.getTabContextMenu(tabId) }
            .onSuccess { items = it }
            .onFailure { items = emptyList() }
    }

    val targetTab = model.spaces.asSequence().flatMap { it.tabs.asSequence() }.firstOrNull { it.id == tabId }
    val submenu = moveSubmenu
    if (submenu != null) {
        MenuRow(
            title = Ui["nav.back"],
            leadingIcon = WedgedIcons.ArrowBack,
            onClick = { moveSubmenu = null },
        )
        MenuDivider()
        submenu.forEach { child ->
            MenuRow(
                title = child.label,
                leadingIcon = WedgedIcons.ViewSidebar,
                enabled = child.isEnabled,
                onClick = {
                    floatingMenu = null
                    val targetSpaceId = child.actionId.removePrefix("tab.move:")
                    perform { core.moveTab(tabId, targetSpaceId, null, 0) }
                },
            )
        }
        return
    }

    val loaded = items ?: return
    for (item in loaded) {
        if (item.isSeparator) {
            MenuDivider()
            continue
        }
        val label = item.label
        val icon = when (item.actionId) {
            "tab.pin" -> WedgedIcons.PushPin
            "tab.duplicate" -> WedgedIcons.ContentCopy
            "tab.move" -> WedgedIcons.ViewSidebar
            "tab.devtools" -> WedgedIcons.Code
            "tab.close" -> WedgedIcons.Close
            else -> WedgedIcons.Language
        }
        MenuRow(
            title = label,
            leadingIcon = icon,
            trailingIcon = when {
                item.children.isNotEmpty() -> WedgedIcons.ChevronRight
                item.isChecked -> WedgedIcons.Check
                else -> null
            },
            enabled = item.isEnabled && (item.actionId != "tab.devtools" || services.devTools != null),
            onClick = {
                if (item.children.isNotEmpty()) {
                    moveSubmenu = item.children
                    return@MenuRow
                }
                floatingMenu = null
                when (item.actionId) {
                    "tab.pin" -> perform { core.togglePinTab(tabId) }
                    "tab.duplicate" -> if (targetTab != null) {
                        open(targetTab.url, focusEditorWhenBlank = false)
                    }
                    "tab.suspend" -> perform { core.setTabMemoryTier(tabId, TabMemoryTier.Suspended) }
                    "tab.devtools" -> perform {
                        if (tabId != model.activeTabId) core.activateTab(tabId)
                        panel = Panel.Inspector
                    }
                    "tab.close" -> perform { core.closeTab(tabId) }
                }
            },
        )
    }
}

@Composable
private fun MenuDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
    )
}

@Composable
private fun MenuRow(
    title: String,
    leadingIcon: ImageVector,
    trailingText: String? = null,
    trailingIcon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val contentAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = leadingIcon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
            modifier = Modifier.size(19.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailingText != null) {
            Text(
                text = trailingText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
            )
        }
        if (trailingIcon != null) {
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = contentAlpha),
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

@Composable
private fun BrowserSession.FindInPageBar(
    stage: Stage,
    modifier: Modifier = Modifier,
) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(Unit) { requester.requestFocus() }

    Surface(
        modifier = modifier
            .padding(start = if (stage.wide && !collapsed) with(LocalDensity.current) { stage.panelWidthPx.toDp() } else 0.dp)
            .widthIn(max = 460.dp)
            .fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = skin.elevation.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = WedgedIcons.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (findQuery.isEmpty()) {
                    Text(
                        text = Ui["find.placeholder"],
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = findQuery,
                    onValueChange = ::updateFindQuery,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = { current()?.let { services.webViewHost?.findNextInPage(it, true) } },
                    ),
                    modifier = Modifier.fillMaxWidth().focusRequester(requester),
                )
            }
            if (findQuery.isNotEmpty()) {
                val countText = if (findTotalCount > 0)
                    Ui.format("find.count", "current" to findActiveOrdinal + 1, "total" to findTotalCount)
                else Ui["find.noMatches"]
                Text(
                    text = countText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { current()?.let { services.webViewHost?.findNextInPage(it, false) } },
                enabled = findTotalCount > 0,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(WedgedIcons.ChevronUp, contentDescription = Ui["find.previous"], modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = { current()?.let { services.webViewHost?.findNextInPage(it, true) } },
                enabled = findTotalCount > 0,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(WedgedIcons.ChevronDown, contentDescription = Ui["find.next"], modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = ::closeFindInPage,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(WedgedIcons.Close, contentDescription = Ui["find.close"], modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun BrowserSession.HistoryPanel() {
    val lease = current()
    val backForward = remember(lease, model.tab?.url) {
        if (lease != null) services.webViewHost?.backForwardHistory(lease).orEmpty() else emptyList()
    }
    var indexedHistory by remember { mutableStateOf<List<OmniBarSuggestion>>(emptyList()) }
    LaunchedEffect(Ui.locale) {
        runCatching { core.queryOmniBar("", 30) }
            .onSuccess { list ->
                indexedHistory = list.filter {
                    it.kind == OmniBarSuggestionKind.History || it.kind == OmniBarSuggestionKind.OpenTab
                }
            }
    }

    if (backForward.isNotEmpty()) {
        Text(
            text = Ui["a11y.activeTab"],
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            backForward.forEachIndexed { index, entry ->
                HistoryRow(index, backForward.size, entry.title, entry.url, entry.url, entry.isCurrent) {
                    closePanel()
                    if (!entry.isCurrent && lease != null) services.webViewHost?.goBackOrForward(lease, entry.offset)
                }
            }
        }
    }

    if (indexedHistory.isNotEmpty()) {
        Text(
            text = Ui["more.history"],
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            indexedHistory.forEachIndexed { index, item ->
                HistoryRow(index, indexedHistory.size, item.title, item.subtitle, item.urlOrAction, false) {
                    closePanel()
                    submit(item)
                }
            }
        }
    }

    if (backForward.isEmpty() && indexedHistory.isEmpty()) {
        Text(
            text = Ui["history.empty"],
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HistoryRow(
    index: Int, count: Int, title: String, subtitle: String, url: String,
    selected: Boolean, onClick: () -> Unit,
) {
    SegmentedListItem(
        selected = selected, onClick = onClick,
        shapes = ListItemDefaults.segmentedShapes(index, count, ListItemDefaults.shapes(
            shape = MaterialTheme.shapes.extraSmall,
            selectedShape = MaterialTheme.shapes.large,
            pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
        )),
        colors = ListItemDefaults.segmentedColors(containerColor = skin.components.row.color()),
        leadingContent = { SiteBadge(title, url, false) },
        supportingContent = { Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    ) { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun BrowserSession.DownloadsPanel() {
    val context = LocalContext.current
    val service = services.downloads
    val items = service?.downloads?.collectAsState()?.value.orEmpty()
    LaunchedEffect(service) { service?.refresh() }

    if (items.isEmpty()) {
        Text(
            if (service == null) Ui["downloads.folder"] else Ui["downloads.empty"],
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    } else if (service != null) {
        items.forEach { item ->
            key(item.id) {
                DownloadCard(
                    item = item,
                    onOpen = { if (!service.openDownload(item.id)) infoBanner = Ui["file.failed"] },
                    onRemove = { service.removeDownload(item.id) },
                )
            }
        }
    }
    SkinButton(
        onClick = {
            try {
                context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: android.content.ActivityNotFoundException) {
                infoBanner = Ui["file.failed"]
            }
        },
    ) {
        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(Ui["downloads.folder"])
    }
}

@Composable
private fun DownloadCard(item: DownloadRecord, onOpen: () -> Unit, onRemove: () -> Unit) {
    val context = LocalContext.current
    val complete = item.state == DownloadState.Succeeded
    val active = item.state == DownloadState.Running || item.state == DownloadState.Queued ||
        item.state == DownloadState.Paused
    val status = when (item.state) {
        DownloadState.Queued -> Ui["downloads.pending"]
        DownloadState.Running -> Ui["downloads.active"]
        DownloadState.Paused -> Ui["downloads.paused"]
        DownloadState.Succeeded -> Ui["downloads.completed"]
        DownloadState.Failed -> Ui["downloads.failed"]
        DownloadState.Cancelled -> Ui["downloads.cancelled"]
    }
    val source = remember(item.url) { formatDisplayAddress(item.url, null) }
    Card(
        modifier = Modifier.fillMaxWidth().then(if (complete) Modifier.clickable(onClick = onOpen) else Modifier),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    if (source.isNotBlank()) {
                        Text(source, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = onRemove) {
                    Icon(WedgedIcons.Close, contentDescription = if (active) Ui["common.cancel"] else Ui["common.remove"])
                }
            }
            if (active) {
                if (item.totalBytes > 0) {
                    LinearProgressIndicator(color = skin.components.progress.color(),
                        progress = { (item.bytesDownloaded.toFloat() / item.totalBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(color = skin.components.progress.color(), modifier = Modifier.fillMaxWidth())
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (item.state == DownloadState.Failed) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(status, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                }
                val downloaded = android.text.format.Formatter.formatShortFileSize(context, item.bytesDownloaded)
                val size = if (item.totalBytes > 0) {
                    val total = android.text.format.Formatter.formatShortFileSize(context, item.totalBytes)
                    Ui.format("downloads.progress", "received" to downloaded, "total" to total)
                } else downloaded
                Text(size, style = MaterialTheme.typography.bodySmall)
            }
            item.failureReason?.takeIf { it.toIntOrNull() != null }?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun BrowserSession.Shield() {
    val summary = model.adblock
    val host = model.tab?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = skin.components.card.color(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = Ui.format("blocking.blocked", "count" to (model.tab?.blockedCount ?: 0)) +
                    " · " + Ui.format("blocking.blocked", "count" to summary.totalBlockedCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = Ui.format("blocking.rules", "count" to summary.ruleCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Toggle(Ui["adblock.enabled.title"], summary.enabled) { perform { core.setAdblockEnabled(it) } }
    if (!host.isNullOrBlank()) {
        Toggle(Ui["blocking.allowlist"] + " · " + host, summary.currentSiteAllowlisted) {
            perform { core.toggleSiteAllowlist(host) }
        }
    }
}

@Composable
internal fun Toggle(title: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(value, change, colors = SwitchDefaults.colors(checkedTrackColor = skin.components.switch.color()))
    }
}

@Composable
private fun BrowserSession.Settings() {
    SettingsList()
    services.webViewHost?.missingFeatures?.collectAsState()?.value?.takeIf { it.isNotEmpty() }?.let {
        Text(
            text = Ui["error.webView"] + " · " + it.joinToString(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun BrowserSession.Extensions() {
    val runtime = services.extensions
    if (runtime == null) Text(Ui["extensions.unavailable"])
    else if (model.extensions.isEmpty()) Text(Ui["extensions.empty"])
    if (runtime?.supportsPackageImport == true) {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data
            if (uri != null && result.resultCode == android.app.Activity.RESULT_OK) {
                perform { runtime.importPackage(uri) }
            }
        }
        SkinButton(
            onClick = { picker.launch(runtime.packagePickerIntent()) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(WedgedIcons.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(Ui["extensions.installPackage"])
        }
    }
    if (runtime?.supportsRemotePackageInstall == true) {
        var packageId by remember { mutableStateOf("") }
        OutlinedTextField(
            value = packageId,
            onValueChange = { packageId = it.trim() },
            singleLine = true,
            label = { Text(Ui["extensions.id"]) },
            shape = MaterialTheme.shapes.small,
            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = skin.components.field.color()),
            modifier = Modifier.fillMaxWidth(),
        )
        SkinButton(
            enabled = isValidExtensionPackageId(packageId),
            onClick = {
                val requested = packageId
                perform { runtime.installRemotePackage(requested) }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(Ui["extensions.installById"]) }
    }
    val page = current()
    if (runtime != null && page != null && isEligibleForRuffle(model.tab, model.extensions)) {
        TextButton({
            perform {
                runtime.setRuffleEnabled(page, true)
                if (current() == page) navigate(Navigation.Reload)
            }
        }) { Text(Ui["extensions.ruffleCsp"]) }
    }
    for (ext in model.extensions) key(ext.extensionId) {
        val id = ext.extensionId
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = skin.components.card.color(),
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${ext.name}  ${ext.version}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (ext.description.isNotBlank()) {
                    Text(ext.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (runtime != null) {
                    Toggle(Ui["common.enabled"], ext.enabled) { perform { runtime.setEnabled(id, it) } }
                    val target = current()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (target != null && ext.enabled && ext.defaultPopupPath != null) {
                            SkinButton({
                                perform {
                                    runtime.openPopup(id, target)
                                    if (current() == target && panel == Panel.Extensions) {
                                        popupTarget = target
                                        panel = Panel.Popup
                                    } else runtime.closePopup()
                                }
                            }) { Text(Ui["extensions.popup"]) }
                        }
                        TextButton({ perform { runtime.remove(id) } }) { Text(Ui["common.remove"]) }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.Apps(candidate: PwaManifestCandidate?) {
    val pwa = services.pwa
    if (pwa == null) Text(Ui["pwa.unavailable"])
    if (candidate == null) {
        Text(Ui["pwa.noManifest"], color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        SkinButton(
            onClick = { if (pwa != null) perform { pwa.requestPin(pwa.install(candidate).id) } },
            enabled = pwa != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(WedgedIcons.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(Ui["common.install"] + " · " + candidate.name)
        }
    }
    for (app in model.pwaApps) key(app.id) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = skin.components.card.color(),
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(app.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (pwa != null) {
                    var state by remember { mutableStateOf<PinState?>(null) }
                    val lifecycle = (LocalActivity.current as? androidx.lifecycle.LifecycleOwner)?.lifecycle
                    DisposableEffect(app.id, lifecycle) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) perform { state = pwa.pinState(app.id) }
                        }
                        lifecycle?.addObserver(observer)
                        onDispose { lifecycle?.removeObserver(observer) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkinButton({ perform { pwa.launch(app.id) } }) { Text(Ui["pwa.launch"]) }
                        TextButton(
                            onClick = { perform { state = pwa.requestPin(app.id) } },
                            enabled = state != null && state != PinState.Confirmed,
                        ) {
                            Text(
                                when (state) {
                                    PinState.Confirmed -> Ui["pwa.installed"]
                                    else -> Ui["pwa.shortcut"]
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
private fun BrowserSession.Auxiliary(surface: WebViewLease?, role: SurfaceRole) {
    val host = services.webViewHost
    if (surface != null && surface.owner.role == role && surface.owner.profile == profile && host?.isCurrent(surface) == true) {
        host.Viewport(surface, Modifier.fillMaxSize()) {}
    } else {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = skin.components.progress.color())
        }
    }
}

@Composable
private fun BrowserSession.Inspector(stage: Stage) {
    val tools = services.devTools ?: return
    val frontend by tools.frontend.collectAsState()
    val errorMessage = (tools as? AndroidDevToolsService)?.errorMessage?.collectAsState()?.value
    // The core may have activated a different tab before Compose receives its
    // projection. Wait for that tab's lease instead of opening on the old one.
    val target = current()?.takeIf { it.owner.id == core.viewModel.value.activeTabId }
    var attempt by remember { mutableIntStateOf(0) }
    var openError by remember(target) { mutableStateOf<String?>(null) }
    var opening by remember(target) { mutableStateOf(false) }
    if (panel == Panel.Inspector) {
        val lifecycle = (LocalActivity.current as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        var resumed by remember(lifecycle) { mutableStateOf(lifecycle == null) }
        DisposableEffect(tools, target, lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> resumed = true
                    Lifecycle.Event.ON_PAUSE -> resumed = false
                    Lifecycle.Event.ON_STOP -> tools.close()
                    else -> Unit
                }
            }
            lifecycle?.addObserver(observer)
            onDispose {
                lifecycle?.removeObserver(observer)
                tools.close()
            }
        }
        LaunchedEffect(tools, target, resumed, attempt) {
            if (!resumed || target == null || tools.frontend.value != null || panel != Panel.Inspector) {
                return@LaunchedEffect
            }
            openError = null
            opening = true
            try {
                for (retry in 0..2) {
                    if (retry > 0) delay(250)
                    if (panel != Panel.Inspector || !resumed || current()?.owner?.id != target.owner.id) {
                        return@LaunchedEffect
                    }
                    try {
                        tools.open(target)
                        return@LaunchedEffect
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        tools.close()
                        if (retry == 2) openError = Ui["devtools.failed"]
                    }
                }
            } finally {
                opening = false
            }
        }
    }
    var fraction by remember { mutableFloatStateOf(0.5f) }
    var dragging by remember { mutableStateOf(false) }
    val wide = stage.wide
    val density = LocalDensity.current
    val imeOpen = WindowInsets.ime.getBottom(density) > stage.bottom + 24f * stage.density
    val settled by animateFloatAsState(
        if (!wide && imeOpen) maxOf(fraction, 0.86f) else fraction,
        MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    val width = if (wide) Modifier.fillMaxWidth(0.42f) else Modifier.fillMaxWidth()
    val visible = if (wide) 1f else (if (dragging) fraction else settled).coerceIn(0f, 1f)
    val effectiveVisible = if (!wide && imeOpen) maxOf(visible, 0.86f) else visible
    Surface(
        modifier = width
            .fillMaxHeight(effectiveVisible)
            .graphicsLayer {
                if (wide) translationX = motion.backProgress * size.width
                else translationY = motion.backProgress * size.height
            },
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = 8.dp,
    ) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .then(if (wide || effectiveVisible > 0.88f) Modifier.statusBarsPadding() else Modifier)
                .then(if (!imeOpen) Modifier.navigationBarsPadding() else Modifier),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .draggable(
                        rememberDraggableState {
                            fraction = (fraction - it / stage.height).coerceIn(0f, 1f)
                        },
                        Orientation.Vertical,
                        enabled = !wide,
                        onDragStarted = { dragging = true },
                        onDragStopped = { velocity ->
                            dragging = false
                            val projected = fraction - 0.18f * velocity / stage.height
                            if (projected < 0.25f) closePanel()
                            else fraction = if (projected > 0.75f) 1f else 0.5f
                        },
                    )
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = Ui["page.devtools"],
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (!wide) {
                    TextButton({ fraction = if (fraction > 0.75f) 0.5f else 1f }) {
                        Text(if (fraction > 0.75f) Ui["window.restore"] else Ui["window.fullScreen"])
                    }
                }
                IconButton({ closePanel() }) {
                    Icon(WedgedIcons.Close, contentDescription = Ui["devtools.close"], modifier = Modifier.size(18.dp))
                }
            }
            val failure = errorMessage ?: openError
            if (!opening && frontend == null && target != null && failure != null) {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(Ui["devtools.failed"], style = MaterialTheme.typography.titleMedium)
                    SkinButton(onClick = { attempt++ }) { Text(Ui["common.retry"]) }
                }
            } else {
                Auxiliary(frontend, SurfaceRole.DevTools)
            }
        }
    }
}
