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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.DocumentSource

@Composable
internal fun BrowserSession.Panels(
    stage: Stage,
    parentEntry: String?,
    candidate: PwaManifestCandidate?,
) {
    val context = LocalContext.current
    val projects = services.localProjects
    val prompt = projects?.folderPrompt?.collectAsState()?.value
    val revokedIds = projects?.revokedProjectIds?.collectAsState()?.value.orEmpty()
    var entry by remember { mutableStateOf("index.html") }
    var requested by remember { mutableStateOf<Pair<WebViewLease?, String>?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform { openIncoming(DocumentSource.Location(uri.toString())) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val request = requested
        requested = null
        if (projects != null && request != null && uri != null) perform {
            val (target, path) = request
            if (target != null && target != current()) return@perform
            val activePrompt = projects.folderPrompt.value
            if (target != null && activePrompt?.lease == target) {
                val registration = projects.authorizeAndReload(activePrompt, uri)
                if (target != current()) {
                    try { registration.close() } catch (_: Exception) {}
                    return@perform
                }
                val matchedProject = core.viewModel.value.localProjects.find {
                    it.entryRelativePathOrDefault(activePrompt.entry) == activePrompt.entry
                }
                replaceParentGrant(target, registration, matchedProject?.id)
                return@perform
            }
            val project = projects.authorize(uri, path)
            if (target == null) {
                closePanel()
                open(project.entryUrl)
            } else if (target == current()) {
                val registration = projects.attach(project.id, target)
                if (target != current()) {
                    try { registration.close() } catch (_: Exception) {}
                    return@perform
                }
                replaceParentGrant(target, registration, project.id)
                parentDismissed = target to path
                services.webViewHost?.load(target, project.entryUrl)
            }
        }
    }

    fun authorize(path: String, target: WebViewLease?, initial: Uri? = null) {
        requested = target to path
        picker.launch(initial?.takeIf { it != Uri.EMPTY })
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
        // 1. Scoped Storage single-file fallback & SAF parent-folder prompt banners
        if (panel == null && floatingMenu == null) {
            val failed = localDocument(model.tab)?.failed?.collectAsState()?.value
            if (!focused && activePage != null && failed == true) {
                FilledTonalButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
                ) {
                    Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("选择文件打开")
                }
            }
            val activePrompt = prompt?.takeIf { it.lease == activePage }
            val grantEntry = activePrompt?.entry ?: parentEntry
            if (projects != null && grantEntry != null && activePage != null && parentDismissed != (activePage to grantEntry)) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        modifier = Modifier.padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton({
                            authorize(grantEntry, activePage, activePrompt?.initial?.takeIf { it != Uri.EMPTY })
                        }) { Text("授权父文件夹并重新加载") }
                        IconButton({
                            parentDismissed = activePage to grantEntry
                            activePrompt?.let(projects::dismissPrompt)
                        }) {
                            Icon(WedgedIcons.Close, contentDescription = "关闭提示", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        // 2. Inline Find in Page bar
        if (findVisible) {
            FindInPageBar(
                stage = stage,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        // 3. Canonical Doc 07 §6 Floating Menus (Page Menu / More Menu / Back History / Tab Context)
        val activeMenu = floatingMenu
        if (activeMenu != null) {
            FloatingMenuOverlay(
                stage = stage,
                menu = activeMenu,
                pwaCandidate = effectivePwaCandidate,
                onOpenFilePicker = {
                    floatingMenu = null
                    filePicker.launch(arrayOf("*/*"))
                },
                context = context,
            )
        }

        // 4. Secondary Panels & Split/Bottom DevTools Inspector
        val selected = panel ?: return@Box
        if (selected == Panel.Inspector) {
            Inspector(stage)
            return@Box
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.34f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { closePanel() },
        )

        Surface(
            modifier = Modifier
                .align(if (stage.wide) Alignment.CenterEnd else Alignment.BottomCenter)
                .safeDrawingPadding()
                .imePadding()
                .padding(12.dp)
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .fillMaxHeight(if (stage.wide) 0.92f else 0.78f)
                .graphicsLayer {
                    alpha = 1f - motion.backProgress * 0.45f
                    translationY = size.height * motion.backProgress * 0.28f
                },
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shadowElevation = 10.dp,
        ) {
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
                    FilledTonalIconButton(
                        onClick = { closePanel() },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(WedgedIcons.Close, contentDescription = "关闭", modifier = Modifier.size(18.dp))
                    }
                }

                if (selected == Panel.Popup) {
                    val page = current()
                    LaunchedEffect(page) {
                        if (page == null || page != popupTarget) closePanel()
                    }
                    Auxiliary(services.extensions?.popup?.collectAsState()?.value, SurfaceRole.ExtensionPopup)
                } else {
                    key(selected) {
                        val scrollState = rememberScrollState()
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalEdgeDissolve(scrollState, maxDepth = 24.dp)
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            when (selected) {
                                Panel.Menu -> Settings()
                                Panel.Settings -> Settings()
                                Panel.Extensions -> Extensions()
                                Panel.Shield -> Shield()
                                Panel.History -> HistoryPanel()
                                Panel.Projects -> ProjectsPanel(
                                    entry = entry,
                                    onEntryChange = { entry = it },
                                    revokedIds = revokedIds,
                                    projectsAvailable = projects != null,
                                    onOpenSingleFile = {
                                        closePanel()
                                        filePicker.launch(arrayOf("*/*"))
                                    },
                                    onAuthorizeFolder = { path, target -> authorize(path, target) },
                                    onRevoke = { id -> perform { projects?.revoke(id) } },
                                )
                                Panel.Apps -> Apps(effectivePwaCandidate)
                                Panel.Inspector, Panel.Popup -> Unit
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserSession.FloatingMenuOverlay(
    stage: Stage,
    menu: FloatingMenu,
    pwaCandidate: PwaManifestCandidate?,
    onOpenFilePicker: () -> Unit,
    context: Context,
) {
    val density = LocalDensity.current
    var menuSize by remember { mutableStateOf(IntSize(0, 0)) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { floatingMenu = null },
    ) {
        val anchor = menu.anchor
        val menuWidthDp = 244.dp
        val menuWidthPx = with(density) { menuWidthDp.toPx() }
        val marginPx = 10f * stage.density
        val measuredH = if (menuSize.height > 0) menuSize.height.toFloat() else 300f * stage.density

        val xPx = (anchor.centerX - menuWidthPx / 2f).coerceIn(
            marginPx,
            (stage.width - menuWidthPx - marginPx).coerceAtLeast(marginPx),
        )
        val placeBelow = anchor.centerY < stage.height * 0.48f
        val rawY = if (placeBelow) {
            anchor.bottom + 8f * stage.density
        } else {
            anchor.top - measuredH - 8f * stage.density
        }
        val yPx = rawY.coerceIn(
            stage.safeTopPx + 4f * stage.density,
            (stage.height - stage.safeBottomPx - measuredH - 4f * stage.density)
                .coerceAtLeast(stage.safeTopPx + 4f * stage.density),
        )
        val maxMenuHeightDp = with(density) {
            (stage.height - stage.safeTopPx - stage.safeBottomPx - 24f * stage.density)
                .coerceAtLeast(180f * stage.density).toDp()
        }

        Surface(
            modifier = Modifier
                .requiredWidth(menuWidthDp)
                .heightIn(max = maxMenuHeightDp)
                .onSizeChanged { menuSize = it }
                .graphicsLayer {
                    translationX = xPx
                    translationY = yPx
                    shadowElevation = 10.dp.toPx()
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalEdgeDissolve(scrollState, maxDepth = 24.dp)
                    .verticalScroll(scrollState)
                    .padding(6.dp),
            ) {
                when (menu) {
                    is FloatingMenu.Page -> PageMenuContent(
                        anchor = anchor,
                        fromMore = menu.fromMore,
                        pwaCandidate = pwaCandidate,
                        context = context,
                    )
                    is FloatingMenu.More -> MoreMenuContent(
                        stage = stage,
                        anchor = anchor,
                        onOpenFilePicker = onOpenFilePicker,
                        context = context,
                    )
                    is FloatingMenu.BackHistory -> BackHistoryMenuContent()
                    is FloatingMenu.TabContext -> TabContextMenuContent(tabId = menu.tabId)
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
    context: Context,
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
            val intent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                infoBanner = "未找到系统下载管理器"
            }
        },
    )
    // Android platform tail for direct local document & SAF folder access
    MenuRow(
        title = "打开本地文件",
        leadingIcon = WedgedIcons.Folder,
        onClick = onOpenFilePicker,
    )
    if (services.localProjects != null) {
        MenuRow(
            title = "本地项目目录",
            leadingIcon = WedgedIcons.Folder,
            trailingText = model.localProjects.size.takeIf { it > 0 }?.toString(),
            onClick = {
                floatingMenu = null
                panel = Panel.Projects
            },
        )
    }

    MenuDivider()

    val isPanelOpen = if (stage.wide) !collapsed else motion.drawerProgress > 0.5f
    val canTogglePanel = !stage.wide || collapsed || sidebarCollapsible
    MenuRow(
        title = if (isPanelOpen) "收起标签页" else "展开标签页",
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
                    "tab.devtools" -> {
                        if (tabId != model.activeTabId) perform { core.activateTab(tabId) }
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
private fun BrowserSession.ProjectsPanel(
    entry: String,
    onEntryChange: (String) -> Unit,
    revokedIds: Set<String>,
    projectsAvailable: Boolean,
    onOpenSingleFile: () -> Unit,
    onAuthorizeFolder: (String, WebViewLease?) -> Unit,
    onRevoke: (String) -> Unit,
) {
    FilledTonalButton(
        onClick = onOpenSingleFile,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("直接打开本地单文件 (HTML / SVG / JSON / 文本)")
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    OutlinedTextField(
        value = entry,
        onValueChange = onEntryChange,
        label = { Text("项目入口相对路径") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Button(
        onClick = { onAuthorizeFolder(entry, null) },
        enabled = projectsAvailable && entry.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("授权本地项目文件夹")
    }
    for (project in model.localProjects) key(project.id) {
        val revoked = project.id in revokedIds
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (revoked) {
                    Text(
                        text = "${project.displayName} (权限已失效)",
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = {
                            val projectEntry = project.entryRelativePathOrDefault(entry)
                            val activePage = current()?.takeIf {
                                model.tab?.url?.startsWith("https://${project.virtualHost}/") == true
                            }
                            onAuthorizeFolder(projectEntry, activePage)
                        },
                        enabled = projectsAvailable,
                    ) { Text("重新授权") }
                } else {
                    TextButton(
                        onClick = {
                            closePanel()
                            open(project.entryUrl, focusEditorWhenBlank = false)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(project.displayName) }
                    TextButton(
                        onClick = { onRevoke(project.id) },
                        enabled = projectsAvailable,
                    ) { Text("移除") }
                }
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
    val import = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (runtime != null && uri != null && result.resultCode == android.app.Activity.RESULT_OK) {
            perform { runtime.importPackage(uri) }
        }
    }
    if (runtime == null) Text("扩展服务不可用")
    FilledTonalButton(
        onClick = { runtime?.let { import.launch(it.packagePickerIntent()) } },
        enabled = runtime != null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(WedgedIcons.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text("导入本地 .crx 或 .zip 扩展包")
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
    val target = current()
    val lifecycle = (LocalActivity.current as? androidx.lifecycle.LifecycleOwner)?.lifecycle
    DisposableEffect(tools, target, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) closePanel()
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            tools.close()
        }
    }
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect closePanel()
        try {
            tools.open(target)
            if (target != current()) closePanel()
        } catch (e: Exception) {
            tools.close()
            report(e)
            closePanel()
        }
    }
    var fraction by remember { mutableFloatStateOf(0.5f) }
    var dragging by remember { mutableStateOf(false) }
    val settled by animateFloatAsState(fraction, MaterialTheme.motionScheme.defaultSpatialSpec())
    Box(Modifier.fillMaxSize()) {
        val wide = stage.wide
        val width = if (wide) Modifier.fillMaxWidth(0.42f) else Modifier.fillMaxWidth()
        val visible = if (wide) 1f else (if (dragging) fraction else settled).coerceIn(0f, 1f)
        Surface(
            modifier = width
                .fillMaxHeight(visible)
                .align(Alignment.BottomEnd)
                .graphicsLayer {
                    if (wide) translationX = motion.backProgress * size.width
                    else translationY = motion.backProgress * size.height
                },
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shadowElevation = 8.dp,
        ) {
            Column(Modifier.safeDrawingPadding()) {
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
                Auxiliary(tools.frontend.collectAsState().value, SurfaceRole.DevTools)
            }
        }
    }
}
