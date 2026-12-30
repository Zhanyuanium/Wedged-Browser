package app.doubao.wedged.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.LocalDocument
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.motion.NEW_TAB_SENTINEL_ID
import app.doubao.wedged.webview.AndroidWebViewHost
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** The host callback supplies absolute bounds missing from Compose's relative post-scroll.
 * Accept one sample per position even when AndroidView also dispatches nested scroll.
 */
private class ViewportScroll(val motion: BrowserMotionController) : NestedScrollConnection {
    private var sample: ScrollDelta? = null
    private var lastY: Int? = null

    fun fromHost(delta: ScrollDelta) {
        if (lastY == delta.scrollY && delta.maxScrollY > 0) return
        lastY = delta.scrollY
        sample = delta
        onPostScroll(Offset(0f, -delta.consumedY), Offset.Zero, NestedScrollSource.UserInput)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        val delta = sample ?: return Offset.Zero
        sample = null
        if (consumed.y != 0f || delta.maxScrollY == 0) {
            motion.onScroll(delta.copy(consumedY = -consumed.y))
        }
        return Offset.Zero
    }
}

@Composable
private fun BrowserSession.BindSurface(host: WebViewHost): WebViewLease? {
    val mounted = remember(this, host) { mutableStateMapOf<String, WebViewLease>() }
    val projects = services.localProjects
    if (projects != null) {
        LaunchedEffect(this, projects) {
            projects.revokedProjectIds.collect { revoked ->
                if (revoked.isNotEmpty()) clearRevokedGrants(revoked)
            }
        }
    }
    // Keep document listeners alive with their pooled WebView. Replacing a listener on a
    // live document can crash Chromium when the old page posts its pagehide message.
    LaunchedEffect(this, host) {
        val mountedExternal = mutableMapOf<WebViewLease, String>()
        fun bindDocument(target: WebViewLease, document: LocalDocument, load: Boolean) {
            if (mountedExternal[target] == document.host) return
            val handle = checkNotNull(documents).attach(host, target, document)
            try {
                if (load) host.load(target, document.entryUrl)
                replaceExternalGrant(target, handle)
                mountedExternal[target] = document.host
            } catch (failure: Exception) {
                handle.close()
                throw failure
            }
        }
        snapshotFlow {
            val activeId = model.activeTabId
            Triple(activeId, retry, activeId?.let { documents?.tabs?.get(it) })
        }.collectLatest { (id, _, document) ->
            val existing = mounted[id]?.takeIf(host::isCurrent)
            lease = existing
            motion.resetScroll()
            val tab = model.tab ?: return@collectLatest
            if (id != tab.id) return@collectLatest
            if (existing != null) {
                if (document != null && tab.url == "about:blank") {
                    try { bindDocument(existing, document, load = true) } catch (e: Exception) { report(e) }
                }
                return@collectLatest
            }
            val owner = SurfaceOwner(profile, id, SurfaceRole.Tab)
            val target = try {
                acquireTabSurface(host, owner) ?: return@collectLatest
            } catch (e: Exception) {
                report(e)
                return@collectLatest
            }
            var retained = false
            var local: AutoCloseable? = null
            var attachedProjectId: String? = null
            suspend fun dispose() = withContext(NonCancellable) {
                mounted.remove(id, target)
                mountedExternal.remove(target)
                if (lease == target) lease = null
                releaseAllGrants(target)
                try { local?.close() } catch (_: Exception) {}
                local = null
                try { services.extensions?.detach(target) } catch (e: Exception) { report(e) }
                if (host.isCurrent(target)) host.release(target)
            }
            try {
                if (target.owner != owner || !host.isCurrent(target)) return@collectLatest
                var authorized = true
                var loadedExternal = false
                if (tab.isLocalProject) {
                    val project = model.localProjects.find {
                        tab.localOrigin == "https://" + it.virtualHost || tab.url.startsWith("https://" + it.virtualHost + "/")
                    } ?: error("文件已不可用，请重新打开")
                    attachedProjectId = project.id
                    val localService = services.localProjects ?: error("无法读取本地文件")
                    if (project.id in localService.revokedProjectIds.value) {
                        authorized = false
                        try { localService.attach(project.id, target).close() } catch (_: SecurityException) {}
                    } else {
                        try {
                            local = localService.attach(project.id, target)
                        } catch (_: SecurityException) {
                            authorized = false
                        }
                    }
                }
                try { services.extensions?.attach(target) } catch (e: Exception) { report(e) }
                if (!host.isCurrent(target) || id != model.activeTabId) return@collectLatest
                if (!tab.isLocalProject) {
                    val source = document ?: LocalDocument.expired(tab.url)
                    if (source != null) {
                        loadedExternal = tab.url == "about:blank" || source.matches(tab.url)
                        bindDocument(target, source, load = loadedExternal)
                    }
                }
                if (authorized && !loadedExternal) host.restoreTab(target)
                mounted[id] = target
                lease = target
                retained = true
                val revocationJob = if (attachedProjectId != null && services.localProjects != null) {
                    val pid = attachedProjectId
                    launch {
                        services.localProjects.revokedProjectIds.collect { revoked ->
                            if (pid in revoked && local != null) {
                                try { local?.close() } catch (_: Exception) {}
                                local = null
                                if (parentDismissed?.first == target) parentDismissed = null
                                try { services.localProjects.attach(pid, target).close() } catch (_: SecurityException) {}
                            }
                        }
                    }
                } else null
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        combine(host.leases, core.viewModel) { live, state ->
                            val tabGone = state.spaces.none { space -> space.tabs.any { it.id == id } }
                            target !in live || tabGone
                        }.first { it }
                    } finally {
                        revocationJob?.cancel()
                        dispose()
                    }
                    if (id == core.viewModel.value.activeTabId) retry++
                }
            } catch (e: Exception) {
                report(e)
            } finally {
                if (!retained) dispose()
            }
        }
    }

    // A tab switch can recompose before the snapshotFlow collector runs.
    val active = mounted[model.activeTabId]?.takeIf(host::isCurrent)
    val extensions = services.extensions
    if (active != null && extensions != null) {
        LaunchedEffect(host, active, extensions) {
            host.leases.collect { live ->
                // A popup can take and release the last slot within a single StateFlow emission.
                if (live.size < WebViewHost.MAX_SLOTS && active in live && host.isCurrent(active) &&
                    active.owner.id == core.viewModel.value.activeTabId &&
                    live.none { it.owner.role == SurfaceRole.ExtensionBackground } &&
                    core.viewModel.value.extensions.any { it.enabled && it.hasBackground }
                ) {
                    try { extensions.attach(active) } catch (e: Exception) { report(e) }
                }
            }
        }
    }
    return active
}

@Composable
internal fun BrowserSession.Pages(
    stage: Stage,
    layout: ChromeLayout,
    swipeSequence: List<String>,
    center: String?,
    inspecting: Boolean,
) {
    val host = services.webViewHost
    val target = if (host != null) BindSurface(host) else null
    val scroll = remember(target) { ViewportScroll(motion) }
    val density = LocalDensity.current
    val start = with(density) { maxOf(layout.webStartInsetPx, stage.safeLeftInsetPx).toDp() }
    val wideSplit by animateFloatAsState(
        targetValue = if (stage.wide && inspecting) 0.42f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "Inspector width",
    )
    val narrowSplit by animateFloatAsState(
        targetValue = if (!stage.wide && inspecting) 0.5f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "Inspector height",
    )
    val end = with(density) { (stage.safeRightInsetPx - wideSplit * stage.width).coerceAtLeast(0f).toDp() }
    LaunchedEffect(host, target, inspecting, stage.wide) {
        if (target != null && host is AndroidWebViewHost) host.requestViewportLayout(target)
    }

    val settled = motion.isMotionSettled
    val topClearanceDp = layout.settledTopClearanceDp
    val bottomClearanceDp = if (!stage.wide && inspecting) 8 else layout.settledBottomClearanceDp
    LaunchedEffect(target, settled, topClearanceDp, bottomClearanceDp) {
        if (settled && target != null && host != null) {
            host.updateViewportClearance(target, topClearanceDp, bottomClearanceDp)
        }
    }

    val allTabsById = remember(model.space) { model.space?.tabs.orEmpty().associateBy { it.id } }
    val centerIndex = swipeSequence.indexOf(center ?: model.activeTabId).coerceAtLeast(0)
    var retryVisible by remember(model.activeTabId, retry, target) { mutableStateOf(false) }
    LaunchedEffect(model.activeTabId, retry, target) {
        if (host != null && target == null) {
            delay(800)
            retryVisible = true
        }
    }
    val tabProgress = motion.tabProgress()
    val gapPx = stage.tabs.gap
    val activeSeqIdx = swipeSequence.indexOf(model.activeTabId)

    Box(
        modifier = Modifier
            .fillMaxWidth(1f - wideSplit.coerceIn(0f, 0.42f))
            .fillMaxHeight(1f - narrowSplit.coerceIn(0f, 0.5f))
            .padding(start = start, end = end)
            .clipToBounds()
            .graphicsLayer {
                val back = if (!focused && panel == null && floatingMenu == null && (!motion.lifted || motion.drawerProgress == 0f)) {
                    motion.backProgress
                } else 0f
                translationX = size.width * 0.08f * back
                scaleX = 1f - 0.04f * back
                scaleY = scaleX
            },
    ) {
        val liveRelativeIndex = if (activeSeqIdx >= 0) activeSeqIdx - centerIndex else 0
        val liveModifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                translationX = (liveRelativeIndex - tabProgress) * (size.width + gapPx)
            }
        val activeTabNode = model.tab
        val isBlankNewTab = activeTabNode != null &&
            activeTabNode.url == "about:blank" &&
            !activeTabNode.isLoading &&
            !activeTabNode.isLocalProject &&
            documents?.tabs?.containsKey(activeTabNode.id) != true
        if (target != null && host != null) {
            Box(liveModifier.nestedScroll(scroll)) {
                host.Viewport(target, Modifier.fillMaxSize()) { delta ->
                    if (target == current()) scroll.fromHost(delta)
                }
                if (isBlankNewTab) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center,
                    ) {
                        NewTabCanvasPlaceholder(onSearchClick = ::edit)
                    }
                }
            }
        } else {
            Box(liveModifier.background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                if (model.tab == null || model.tab?.url == "about:blank") {
                    NewTabCanvasPlaceholder(onSearchClick = ::edit)
                } else if (host == null) {
                    Text("WebView unavailable")
                } else if (retryVisible) {
                    FilledTonalButton({ retry++ }) { Text("重新加载页面") }
                }
            }
        }

        // Adjacent tab snapshots & trailing swipe-past-last-tab New Tab preview card (Doc 07 §2.3)
        for (i in -1..1) {
            if (i != 0 && abs(tabProgress) < 0.001f) continue
            val slotId = swipeSequence.getOrNull(centerIndex + i) ?: continue
            if (slotId == model.activeTabId && (target != null || retryVisible || host == null)) continue
            key(slotId) {
                if (slotId == NEW_TAB_SENTINEL_ID) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationX = (i - tabProgress) * (size.width + gapPx)
                            }
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                        contentAlignment = Alignment.Center,
                    ) {
                        NewTabCanvasPlaceholder(onSearchClick = null)
                    }
                } else {
                    val tab = allTabsById[slotId] ?: continue
                    val bitmap = host?.preview(SurfaceOwner(profile, tab.id, SurfaceRole.Tab))?.asImageBitmap()
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationX = (i - tabProgress) * (size.width + gapPx)
                            }
                            .background(MaterialTheme.colorScheme.surface),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap,
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                alignment = Alignment.TopStart,
                                contentScale = ContentScale.Crop,
                            )
                        } else if (tab.url == "about:blank") {
                            NewTabCanvasPlaceholder(onSearchClick = null)
                        } else {
                            Text(
                                text = tab.displayTitle(formatDisplayAddress(tab.url, localLabel(tab))),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // Keep the status bar legible over the edge-to-edge page.
        if (stage.lifted && stage.top > 0f) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(with(density) { (stage.top + 18f * stage.density).toDp() })
                    .background(
                        Brush.verticalGradient(
                            0f to MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                            0.62f to MaterialTheme.colorScheme.surface.copy(alpha = 0.42f),
                            1f to Color.Transparent,
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun NewTabCanvasPlaceholder(onSearchClick: (() -> Unit)?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = WedgedIcons.Add,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(30.dp),
                )
            }
        }
        Text(
            text = "新标签页",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (onSearchClick != null) {
            FilledTonalButton(onClick = onSearchClick) {
                Icon(WedgedIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("输入网址或搜索")
            }
        }
    }
}

internal fun BrowserMotionController.tabProgress(): Float {
    val position = progress
    return if (activeFlight?.track == MotionTrack.Tabs) position else 0f
}
