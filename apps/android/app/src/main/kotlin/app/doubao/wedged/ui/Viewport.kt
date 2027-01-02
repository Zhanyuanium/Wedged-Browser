package app.doubao.wedged.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import app.doubao.wedged.core.Ui
import app.doubao.wedged.localfiles.LocalDocument
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.motion.NEW_TAB_SENTINEL_ID
import kotlin.math.abs
import kotlin.math.roundToInt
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
                    } ?: error(Ui["file.failed"])
                    attachedProjectId = project.id
                    val localService = services.localProjects ?: error(Ui["file.failed"])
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
    swipeSequence: List<String>,
    center: String?,
    inspecting: Boolean,
) {
    val host = services.webViewHost
    val target = if (host != null) BindSurface(host) else null
    val scroll = remember(target) { ViewportScroll(motion) }
    val wideSplit by animateFloatAsState(
        targetValue = if (stage.wide && inspecting) 0.42f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "Inspector width",
    )

    val allTabsById = remember(model.space) { model.space?.tabs.orEmpty().associateBy { it.id } }
    val centerIndex = swipeSequence.indexOf(center ?: model.activeTabId).coerceAtLeast(0)
    var retryVisible by remember(model.activeTabId, retry, target) { mutableStateOf(false) }
    LaunchedEffect(model.activeTabId, retry, target) {
        if (host != null && target == null) {
            delay(800)
            retryVisible = true
        }
    }
    val swiping by remember(motion) { derivedStateOf { abs(motion.tabProgress()) >= 0.001f } }
    // A rail drag can cross its collapse threshold repeatedly. Only settled
    // bounds change CSS. Width still follows every measurement.
    val currentStage by rememberUpdatedState(stage)
    LaunchedEffect(host, target, inspecting, motion) {
        if (host == null || target == null) return@LaunchedEffect
        snapshotFlow {
            if (!motion.isMotionSettled) return@snapshotFlow null
            currentStage.documentInsets(motion.shrink, inspecting) to currentStage.documentSides(inspecting)
        }.collect { value ->
            val (vertical, sides) = value ?: return@collect
            host.updateViewportClearance(target, vertical.first, vertical.second, sides.first, sides.second)
        }
    }
    val start by remember(stage, motion) {
        derivedStateOf {
            stage.pageStart(motion.drawerProgress, motion.poseProgress, motion.initialized)
        }
    }
    val gapPx = stage.tabs.gap
    val activeSeqIdx = swipeSequence.indexOf(model.activeTabId)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .layout { measurable, constraints ->
                // Read horizontal motion during measure. Chromium sees the actual
                // width on this traversal, even while the rail is moving.
                val end = stage.width * wideSplit.coerceIn(0f, 0.42f)
                val pageWidth = (constraints.maxWidth - start - end.roundToInt()).coerceAtLeast(1)
                val pageHeight = if (inspecting && !stage.wide) constraints.maxHeight / 2 else constraints.maxHeight
                val page = measurable.measure(Constraints.fixed(pageWidth, pageHeight))
                layout(constraints.maxWidth, constraints.maxHeight) { page.place(start, 0) }
            }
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
                // Cache the live display list while the moving sheet covers a static page.
                compositingStrategy = if (motion.lifted && motion.drawerProgress > 0f) {
                    CompositingStrategy.Offscreen
                } else CompositingStrategy.Auto
                translationX = (liveRelativeIndex - motion.tabProgress()) * (size.width + gapPx)
            }
        val activeTabNode = model.tab
        val isBlankNewTab = activeTabNode != null &&
            activeTabNode.url == "about:blank" &&
            !activeTabNode.isLoading &&
            !activeTabNode.isLocalProject &&
            documents?.tabs?.containsKey(activeTabNode.id) != true
        Box(liveModifier.nestedScroll(scroll)) {
            host?.Viewport(target, Modifier.fillMaxSize()) { delta ->
                if (target != null && target == current()) scroll.fromHost(delta)
            }
            if (target == null || isBlankNewTab) {
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    if (model.tab == null || model.tab?.url == "about:blank") {
                        NewTabCanvasPlaceholder(onSearchClick = ::edit)
                    } else if (host == null) {
                        Text(Ui["error.webView"])
                    } else if (retryVisible) {
                        SkinButton({ retry++ }) { Text(Ui["error.reload"]) }
                    }
                }
            }
        }

        // Adjacent tab snapshots & trailing swipe-past-last-tab New Tab preview card (Doc 07 §2.3)
        for (i in -1..1) {
            if (i != 0 && !swiping) continue
            val slotId = swipeSequence.getOrNull(centerIndex + i) ?: continue
            if (slotId == model.activeTabId && (target != null || retryVisible || host == null)) continue
            key(slotId) {
                if (slotId == NEW_TAB_SENTINEL_ID) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                translationX = (i - motion.tabProgress()) * (size.width + gapPx)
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
                                translationX = (i - motion.tabProgress()) * (size.width + gapPx)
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
    }
}

@Composable
private fun NewTabCanvasPlaceholder(onSearchClick: (() -> Unit)?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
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
            text = Ui["tab.new"],
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (onSearchClick != null) {
            SkinButton(onClick = onSearchClick) {
                Icon(WedgedIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(Ui["address.placeholder"])
            }
        }
    }
}

internal fun BrowserMotionController.tabProgress(): Float {
    val position = progress
    return if (activeFlight?.track == MotionTrack.Tabs) position else 0f
}

@Composable
internal fun PageError(messageKey: String, reload: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(Ui["error.title"], style = MaterialTheme.typography.titleLarge)
            if (messageKey != "error.title") Text(Ui[messageKey])
            SkinButton(reload) { Text(Ui["error.reload"]) }
        }
    }
}
