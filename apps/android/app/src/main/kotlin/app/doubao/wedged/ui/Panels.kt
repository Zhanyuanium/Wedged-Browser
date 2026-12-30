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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FiniteAnimationSpec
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.doubao.wedged.core.*
import app.doubao.wedged.devtools.AndroidDevToolsService
import app.doubao.wedged.localfiles.DocumentSource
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

    // Background PWA manifest discovery for the current page
    val pwa = services.pwa
    val activePage = current()
    val activeUrl = model.tab?.url
    var discoveredPwa by remember(activePage, activeUrl) { mutableStateOf<PwaManifestCandidate?>(null) }
    LaunchedEffect(activePage, activeUrl, candidate, model.tab?.isLoading) {
        if (candidate == null && activePage != null && activeUrl != null && pwa != null && model.tab?.isLoading == false) {
            try {
                val link = services.webViewHost?.manifestLink(activePage, activeUrl) ?: return@LaunchedEffect
                discoveredPwa = pwa.discover(activeUrl, link)
            } catch (_: Exception) {}
        }
    }
    val effectivePwaCandidate = candidate ?: discoveredPwa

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
                    FilledTonalButton(onClick = { filePicker.launch(arrayOf("*/*")) }) {
                        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("选择文件打开")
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
            FindInPageBar(stage, Modifier.statusBarsPadding().padding(horizontal = 14.dp, vertical = 8.dp))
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
                .safeDrawingPadding().imePadding().padding(12.dp),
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
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shadowElevation = 10.dp,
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
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = selected.label,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            FilledTonalIconButton(onClick = ::closePanel, modifier = Modifier.size(36.dp)) {
                Icon(WedgedIcons.Close, contentDescription = "关闭", modifier = Modifier.size(18.dp))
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
                verticalArrangement = Arrangement.spacedBy(12.dp),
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
    val margin = 10f * stage.density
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
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 10.dp,
        ) {
            AnimatedContent(
                targetState = checkNotNull(menu),
                transitionSpec = { panelTransition(slide, effects, if (targetState is FloatingMenu.More) -1 else 1) },
                label = "Menu page",
            ) { page ->
                val scroll = rememberScrollState()
                Column(
                    Modifier.fillMaxWidth().verticalEdgeDissolve(scroll).verticalScroll(scroll).padding(6.dp),
                ) {
                    when (page) {
                        is FloatingMenu.Page -> PageMenuContent(page.anchor, page.fromMore, pwaCandidate, context)
                        is FloatingMenu.More -> MoreMenuContent(stage, page.anchor, onOpenFilePicker)
                        is FloatingMenu.BackHistory -> BackHistoryMenuContent()
                        is FloatingMenu.TabContext -> TabContextMenuContent(page.tabId)
                    }
                }
            }
        }
    }
}

/**
 * Doc 07 §6 Page Menu:
 * Share · Copy Link · Pin Tab ▏ Find in Page · Content Blocking · Extensions · Install as Web App ▏ Developer Tools
 */
@Composable
private fun BrowserSession.PageMenuContent(
    anchor: BoxRect,
    fromMore: Boolean,
    pwaCandidate: PwaManifestCandidate?,
    context: Context,
) {
    val tab = model.tab
    val lease = current()
    val rawUrl = localLabel(tab) ?: tab?.url.orEmpty()
    val shareableUrl = tab?.url?.takeUnless { it.isBlank() || it == "about:blank" }
    val copyableText = rawUrl.takeUnless { it.isBlank() || it == "about:blank" }

    if (fromMore) {
        MenuRow(
            title = "返回更多菜单",
            leadingIcon = WedgedIcons.ArrowBack,
            onClick = { floatingMenu = FloatingMenu.More(anchor) },
        )
        MenuDivider()
    }

    MenuRow(
        title = "分享",
        leadingIcon = WedgedIcons.Share,
        enabled = shareableUrl != null,
        onClick = {
            floatingMenu = null
            if (shareableUrl != null) {
                val subject = tab.title
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, subject)
                    putExtra(Intent.EXTRA_TEXT, shareableUrl)
                }
                try {
                    context.startActivity(
                        Intent.createChooser(shareIntent, subject.ifBlank { "分享链接" })
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: Exception) {
                    report(e)
                }
            }
        },
    )
    MenuRow(
        title = "复制链接",
        leadingIcon = WedgedIcons.ContentCopy,
        enabled = copyableText != null,
        onClick = {
            floatingMenu = null
            if (copyableText != null) {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText("URL", copyableText))
                infoBanner = "已复制链接"
            }
        },
    )
    MenuRow(
        title = if (tab?.isPinned == true) "取消固定标签页" else "固定标签页",
        leadingIcon = WedgedIcons.PushPin,
        trailingIcon = if (tab?.isPinned == true) WedgedIcons.Check else null,
        enabled = tab != null,
        onClick = {
            floatingMenu = null
            if (tab != null) perform { core.togglePinTab(tab.id) }
        },
    )

    MenuDivider()

    MenuRow(
        title = "在页面中查找",
        leadingIcon = WedgedIcons.Search,
        enabled = lease != null,
        onClick = { openFindInPage() },
    )
    MenuRow(
        title = "内容拦截",
        leadingIcon = WedgedIcons.Shield,
        trailingText = if (model.adblock.enabled && !model.adblock.currentSiteAllowlisted) "已开启" else "已关闭",
        onClick = {
            floatingMenu = null
            panel = Panel.Shield
        },
    )
    val enabledExtCount = model.extensions.count { it.enabled }
    MenuRow(
        title = "扩展",
        leadingIcon = WedgedIcons.Extension,
        trailingText = if (enabledExtCount > 0) enabledExtCount.toString() else null,
        trailingIcon = WedgedIcons.ChevronRight,
        onClick = {
            floatingMenu = null
            panel = Panel.Extensions
        },
    )
    MenuRow(
        title = "安装为 Web App",
        leadingIcon = WedgedIcons.InstallMobile,
        trailingText = if (pwaCandidate != null) "可安装" else null,
        enabled = services.pwa != null && (pwaCandidate != null || model.pwaApps.isNotEmpty()),
        onClick = {
            floatingMenu = null
            panel = Panel.Apps
        },
    )

    MenuDivider()

    MenuRow(
        title = "开发者工具",
        leadingIcon = WedgedIcons.Code,
        enabled = services.devTools != null && lease != null,
        onClick = {
            floatingMenu = null
            panel = Panel.Inspector
        },
    )
}

/**
 * Doc 07 §6 More Menu:
 * This Page -> | Private Window · History · Downloads (+ Android Local Files tail) | Open / Close Tab List · Settings
 */
@Composable
private fun BrowserSession.MoreMenuContent(
    stage: Stage,
    anchor: BoxRect,
    onOpenFilePicker: () -> Unit,
) {
    MenuRow(
        title = "此页面",
        leadingIcon = WedgedIcons.Language,
        trailingIcon = WedgedIcons.ChevronRight,
        onClick = { floatingMenu = FloatingMenu.Page(anchor, fromMore = true) },
    )

    MenuDivider()

    // Unavailable actions are explicitly disabled per Doc 07 §6 ("Never ship an entry that does nothing")
    MenuRow(
        title = "无痕窗口",
        leadingIcon = WedgedIcons.VisibilityOff,
        enabled = false,
        onClick = {},
    )
    MenuRow(
        title = "历史记录",
        leadingIcon = WedgedIcons.History,
        onClick = {
            floatingMenu = null
            panel = Panel.History
        },
    )
    MenuRow(
        title = "下载内容",
        leadingIcon = WedgedIcons.Download,
        onClick = {
            floatingMenu = null
            panel = Panel.Downloads
        },
    )
    MenuRow(
        title = "打开本地文件",
        leadingIcon = WedgedIcons.Folder,
        onClick = onOpenFilePicker,
    )
    MenuDivider()

    val isPanelOpen = if (stage.wide) !collapsed else motion.drawerProgress > 0.5f
    val canTogglePanel = !stage.wide || collapsed || sidebarCollapsible
    MenuRow(
        title = when {
            stage.wide && collapsed -> "展开侧边栏"
            stage.wide -> "收起侧边栏"
            isPanelOpen -> "收起标签页"
            else -> "展开标签页"
        },
        leadingIcon = WedgedIcons.ViewSidebar,
        enabled = canTogglePanel,
        onClick = { toggleTabPanel(stage.wide) },
    )
    MenuRow(
        title = "设置",
        leadingIcon = WedgedIcons.Settings,
        onClick = {
            floatingMenu = null
            panel = Panel.Settings
        },
    )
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
            title = "前进",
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
            title = "没有更多历史",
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
    var items by remember(tabId) { mutableStateOf<List<ContextMenuItem>?>(null) }
    var moveSubmenu by remember(tabId) { mutableStateOf<List<ContextMenuItem>?>(null) }
    LaunchedEffect(tabId) {
        runCatching { core.getTabContextMenu(tabId) }
            .onSuccess { items = it }
            .onFailure { items = emptyList() }
    }

    val targetTab = model.spaces.asSequence().flatMap { it.tabs.asSequence() }.firstOrNull { it.id == tabId }
    val submenu = moveSubmenu
    if (submenu != null) {
        MenuRow(
            title = "返回",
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
        val label = when (item.actionId) {
            "tab.pin" -> if (targetTab?.isPinned == true) "取消固定标签页" else "固定标签页"
            "tab.duplicate" -> "复制标签页"
            "tab.suspend" -> "立即休眠标签页"
            "tab.move" -> "移动到其他空间"
            "tab.devtools" -> "开发者工具"
            "tab.close" -> "关闭标签页"
            else -> item.label
        }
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
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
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
            .clip(RoundedCornerShape(14.dp))
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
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
                        text = "在页面中查找",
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
                val countText = if (findTotalCount > 0) "${findActiveOrdinal + 1}/$findTotalCount" else "0/0"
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
                Icon(WedgedIcons.ChevronUp, contentDescription = "上一个匹配项", modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = { current()?.let { services.webViewHost?.findNextInPage(it, true) } },
                enabled = findTotalCount > 0,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(WedgedIcons.ChevronDown, contentDescription = "下一个匹配项", modifier = Modifier.size(18.dp))
            }
            IconButton(
                onClick = ::closeFindInPage,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(WedgedIcons.Close, contentDescription = "关闭查找", modifier = Modifier.size(18.dp))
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
    LaunchedEffect(Unit) {
        runCatching { core.queryOmniBar("", 30) }
            .onSuccess { list ->
                indexedHistory = list.filter {
                    it.kind == OmniBarSuggestionKind.History || it.kind == OmniBarSuggestionKind.OpenTab
                }
            }
    }

    if (backForward.isNotEmpty()) {
        Text(
            text = "当前标签页导航历史",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        backForward.forEach { entry ->
            Surface(
                onClick = {
                    closePanel()
                    if (!entry.isCurrent && lease != null) {
                        services.webViewHost?.goBackOrForward(lease, entry.offset)
                    }
                },
                shape = RoundedCornerShape(16.dp),
                color = if (entry.isCurrent) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (entry.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entry.url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    if (indexedHistory.isNotEmpty()) {
        Text(
            text = "最近访问与标签页",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        indexedHistory.forEach { item ->
            Surface(
                onClick = {
                    closePanel()
                    submit(item)
                },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (item.subtitle.isNotBlank()) {
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    if (backForward.isEmpty() && indexedHistory.isEmpty()) {
        Text(
            text = "暂无浏览历史记录",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BrowserSession.DownloadsPanel() {
    val context = LocalContext.current
    val service = services.downloads
    val items = service?.downloads?.collectAsState()?.value.orEmpty()
    LaunchedEffect(service) { service?.refresh() }

    if (items.isEmpty()) {
        Text(
            if (service == null) "可在系统下载目录查看文件" else "暂无下载内容。下载的文件会显示在这里。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    } else if (service != null) {
        items.forEach { item ->
            key(item.id) {
                DownloadCard(
                    item = item,
                    onOpen = { if (!service.openDownload(item.id)) infoBanner = "无法打开此文件" },
                    onRemove = { service.removeDownload(item.id) },
                )
            }
        }
    }
    FilledTonalButton(
        onClick = {
            try {
                context.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: android.content.ActivityNotFoundException) {
                infoBanner = "未找到系统下载管理器"
            }
        },
    ) {
        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("系统下载目录")
    }
}

@Composable
private fun DownloadCard(item: DownloadRecord, onOpen: () -> Unit, onRemove: () -> Unit) {
    val context = LocalContext.current
    val complete = item.state == DownloadState.Succeeded
    val active = item.state == DownloadState.Running || item.state == DownloadState.Queued ||
        item.state == DownloadState.Paused
    val status = when (item.state) {
        DownloadState.Queued -> "等待中"
        DownloadState.Running -> "下载中"
        DownloadState.Paused -> "已暂停"
        DownloadState.Succeeded -> "已完成"
        DownloadState.Failed -> "失败"
        DownloadState.Cancelled -> "已取消"
    }
    val source = remember(item.url) { formatDisplayAddress(item.url, null) }
    Card(
        modifier = Modifier.fillMaxWidth().then(if (complete) Modifier.clickable(onClick = onOpen) else Modifier),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    if (source.isNotBlank()) {
                        Text(source, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = onRemove) {
                    Icon(WedgedIcons.Close, contentDescription = if (active) "取消下载" else "移除下载")
                }
            }
            if (active) {
                if (item.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { (item.bytesDownloaded.toFloat() / item.totalBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (item.state == DownloadState.Failed) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(status, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
                }
                val downloaded = android.text.format.Formatter.formatShortFileSize(context, item.bytesDownloaded)
                val size = if (item.totalBytes > 0) {
                    val total = android.text.format.Formatter.formatShortFileSize(context, item.totalBytes)
                    "$downloaded / $total"
                } else downloaded
                Text(size, style = MaterialTheme.typography.bodySmall)
            }
            item.failureReason?.takeIf { it.isNotBlank() }?.let {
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
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "当前页面已拦截 ${model.tab?.blockedCount ?: 0} 项 · 累计 ${summary.totalBlockedCount} 项",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "${summary.ruleCount} 条过滤规则生效中",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Toggle("拦截广告与追踪器", summary.enabled) { perform { core.setAdblockEnabled(it) } }
    if (!host.isNullOrBlank()) {
        Toggle("在此站点暂停拦截 ($host)", summary.currentSiteAllowlisted) {
            perform { core.toggleSiteAllowlist(host) }
        }
    }
}

@Composable
private fun Toggle(title: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(value, change)
    }
}

private fun localizeChoiceLabel(key: String, choice: String): String = when (key to choice) {
    ADDRESS_BAR_STYLE_KEY to "independent" -> "独立（默认）"
    ADDRESS_BAR_STYLE_KEY to "integrated" -> "融入标签页"
    ADDRESS_BAR_POSITION_KEY to "bottom" -> "底部（默认）"
    ADDRESS_BAR_POSITION_KEY to "top" -> "顶部"
    else -> choice
}

private fun localizeSettingTitle(item: SettingDescriptor): String = when (item.key) {
    ADDRESS_BAR_STYLE_KEY -> "地址栏样式"
    ADDRESS_BAR_POSITION_KEY -> "地址栏位置"
    "adblock.enabled" -> "拦截广告与追踪器"
    "ux.sidebarCollapsible" -> "允许收起侧边栏"
    "ux.searchEngine" -> "搜索引擎网址模板"
    "memory.suspendAfterSeconds" -> "后台休眠等待（秒）"
    "memory.disposeAfterSeconds" -> "休眠释放等待（秒）"
    "sync.enabled" -> "启用同步"
    else -> item.title
}

@Composable
private fun BrowserSession.Settings() {
    var rawSettings by remember { mutableStateOf(emptyList<SettingDescriptor>()) }
    LaunchedEffect(Unit) {
        try {
            val loaded = core.getSettings()
            applySettingsSnapshot(loaded)
            rawSettings = loaded
        } catch (e: Exception) {
            report(e)
        }
    }

    val mergedSettings = remember(rawSettings, addressBarStyle, addressBarPosition) {
        mergeAddressBarSettingDescriptors(rawSettings, addressBarStyle, addressBarPosition)
    }

    for ((index, item) in mergedSettings.withIndex()) key(item.key) {
        fun save(value: String) {
            updateCoreSetting(item.key, value) { refreshed ->
                rawSettings = refreshed
            }
        }
        if (mergedSettings.getOrNull(index - 1)?.section != item.section) {
            Text(
                text = when (item.section) {
                    "Address Bar" -> "地址栏"
                    "Privacy & Shield" -> "隐私与拦截"
                    "Memory Squeeze" -> "内存管理"
                    "Interface" -> "界面"
                    "Search" -> "搜索"
                    "Sync" -> "同步"
                    else -> item.section
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (item.kind) {
                    SettingItemKind.Section -> Text(localizeSettingTitle(item), style = MaterialTheme.typography.titleMedium)
                    SettingItemKind.Toggle -> Toggle(localizeSettingTitle(item), item.boolValue) { save(it.toString()) }
                    SettingItemKind.Choice -> {
                        val effectiveValue = when (item.key) {
                            ADDRESS_BAR_STYLE_KEY -> addressBarStyle.wire
                            ADDRESS_BAR_POSITION_KEY -> addressBarPosition.wire
                            else -> item.stringValue
                        }
                        Text(localizeSettingTitle(item), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item.choices.forEach { choice ->
                                FilterChip(
                                    selected = effectiveValue == choice,
                                    onClick = { save(choice) },
                                    label = { Text(localizeChoiceLabel(item.key, choice)) },
                                )
                            }
                        }
                    }
                    SettingItemKind.Text -> {
                        var draft by remember(item.stringValue) { mutableStateOf(item.stringValue) }
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            label = { Text(localizeSettingTitle(item)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (draft != item.stringValue) {
                            FilledTonalButton(onClick = { save(draft) }) { Text("保存") }
                        }
                    }
                    SettingItemKind.Action -> Button({ save(item.stringValue) }) { Text(localizeSettingTitle(item)) }
                }
                if (item.description.isNotBlank()) {
                    Text(
                        text = item.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    services.webViewHost?.missingFeatures?.collectAsState()?.value?.takeIf { it.isNotEmpty() }?.let {
        Text(
            text = "请更新 Android System WebView 以支持: " + it.joinToString(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun BrowserSession.Extensions() {
    val runtime = services.extensions
    if (runtime == null) Text("扩展服务不可用")
    if (runtime?.supportsPackageImport == true) {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uri = result.data?.data
            if (uri != null && result.resultCode == android.app.Activity.RESULT_OK) {
                perform { runtime.importPackage(uri) }
            }
        }
        FilledTonalButton(
            onClick = { picker.launch(runtime.packagePickerIntent()) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(WedgedIcons.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("导入本地 .crx 或 .zip 扩展包")
        }
    }
    if (runtime?.supportsRemotePackageInstall == true) {
        var packageId by remember { mutableStateOf("") }
        OutlinedTextField(
            value = packageId,
            onValueChange = { packageId = it.trim() },
            singleLine = true,
            label = { Text("扩展 ID (32 位 a-p)") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = isValidExtensionPackageId(packageId),
            onClick = {
                val requested = packageId
                perform { runtime.installRemotePackage(requested) }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("通过扩展 ID 安装") }
    }
    val page = current()
    if (runtime != null && page != null && isEligibleForRuffle(model.tab, model.extensions)) {
        TextButton({
            perform {
                runtime.setRuffleEnabled(page, true)
                if (current() == page) navigate(Navigation.Reload)
            }
        }) { Text("为 Ruffle 放宽 CSP 并重新加载此页面") }
    }
    for (ext in model.extensions) key(ext.extensionId) {
        val id = ext.extensionId
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${ext.name}  ${ext.version}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (ext.description.isNotBlank()) {
                    Text(ext.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (runtime != null) {
                    Toggle("启用", ext.enabled) { perform { runtime.setEnabled(id, it) } }
                    val target = current()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (target != null && ext.enabled && ext.defaultPopupPath != null) {
                            FilledTonalButton({
                                perform {
                                    runtime.openPopup(id, target)
                                    if (current() == target && panel == Panel.Extensions) {
                                        popupTarget = target
                                        panel = Panel.Popup
                                    } else runtime.closePopup()
                                }
                            }) { Text("打开弹窗") }
                        }
                        TextButton({ perform { runtime.remove(id) } }) { Text("移除") }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.Apps(candidate: PwaManifestCandidate?) {
    val pwa = services.pwa
    if (pwa == null) Text("Web 应用服务不可用")
    if (candidate == null) {
        Text("当前页面未检测到可安装的 Web App Manifest", color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Button(
            onClick = { if (pwa != null) perform { pwa.install(candidate) } },
            enabled = pwa != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(WedgedIcons.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("安装 ${candidate.name}")
        }
    }
    for (app in model.pwaApps) key(app.id) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(app.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (pwa != null) {
                    var state by remember { mutableStateOf<PinState?>(null) }
                    LaunchedEffect(app.id) {
                        try { state = pwa.pinState(app.id) } catch (e: Exception) { report(e) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ perform { pwa.launch(app.id) } }) { Text("启动") }
                        TextButton(
                            onClick = { perform { state = pwa.requestPin(app.id) } },
                            enabled = state == PinState.Unpinned,
                        ) {
                            Text(
                                when (state) {
                                    PinState.Requested -> "已请求桌面快捷方式"
                                    PinState.Confirmed -> "已固定到主屏幕"
                                    else -> "固定到主屏幕"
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
            CircularProgressIndicator()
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
                        if (retry == 2) openError = e.message ?: "无法连接到当前页面"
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
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "开发者工具",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (!wide) {
                    TextButton({ fraction = if (fraction > 0.75f) 0.5f else 1f }) {
                        Text(if (fraction > 0.75f) "半屏" else "全屏")
                    }
                }
                IconButton({ closePanel() }) {
                    Icon(WedgedIcons.Close, contentDescription = "关闭开发者工具", modifier = Modifier.size(18.dp))
                }
            }
            val failure = errorMessage ?: openError
            if (!opening && frontend == null && target != null && failure != null) {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("无法连接开发者工具", style = MaterialTheme.typography.titleMedium)
                    Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(onClick = { attempt++ }) { Text("重试") }
                }
            } else {
                Auxiliary(frontend, SurfaceRole.DevTools)
            }
        }
    }
}
