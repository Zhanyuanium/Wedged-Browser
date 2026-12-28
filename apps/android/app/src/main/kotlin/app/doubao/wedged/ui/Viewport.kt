package app.doubao.wedged.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import app.doubao.wedged.core.*
import app.doubao.wedged.motion.BrowserMotionController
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
private fun BrowserSession.BindSurface(host: WebViewHost) {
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
        val mounted = mutableMapOf<String, WebViewLease>()
        val mountedExternal = mutableMapOf<WebViewLease, Uri>()
        snapshotFlow {
            val activeId = model.activeTabId
            Triple(activeId, retry, activeId?.let(externalHtmlTabs::get))
        }.collectLatest { (id, _, rawExternalUri) ->
            lease = null
            motion.resetScroll()
            val tab = model.tab ?: return@collectLatest
            if (id != tab.id) return@collectLatest
            val pendingExternalUri = if (
                rawExternalUri != null &&
                tab.url != "about:blank" &&
                !tab.url.contains(".local.androidplatform.net/")
            ) {
                externalHtmlTabs.remove(id)
                null
            } else {
                rawExternalUri
            }
            mounted[id]?.takeIf(host::isCurrent)?.let { existing ->
                if (pendingExternalUri != null && mountedExternal[existing] != pendingExternalUri) {
                    val localService = services.localProjects
                    if (localService == null) {
                        report(IllegalStateException("Local projects unavailable"))
                        return@collectLatest
                    }
                    try {
                        val extGrant = localService.openExternalHtml(pendingExternalUri, existing)
                        if (!host.isCurrent(existing) || id != model.activeTabId) {
                            runCatching { extGrant.close() }
                            return@collectLatest
                        }
                        replaceExternalGrant(existing, extGrant)
                        mountedExternal[existing] = pendingExternalUri
                    } catch (e: Exception) {
                        report(e)
                    }
                }
                lease = existing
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
                runCatching { local?.close() }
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
                    } ?: error("Authorize this project folder again")
                    attachedProjectId = project.id
                    val localService = services.localProjects ?: error("Local projects unavailable")
                    if (project.id in localService.revokedProjectIds.value) {
                        authorized = false
                        try { localService.attach(project.id, target).close() } catch (_: SecurityException) {}
                    } else {
                        try {
                            local = localService.attach(project.id, target)
                        } catch (_: SecurityException) {
                            authorized = false // Keep the lease for SAF reauthorization.
                        }
                    }
                }
                try { services.extensions?.attach(target) } catch (e: Exception) { report(e) }
                if (!host.isCurrent(target) || id != model.activeTabId) return@collectLatest
                if (pendingExternalUri != null && !tab.isLocalProject) {
                    val localService = services.localProjects ?: error("Local projects unavailable")
                    val extGrant = localService.openExternalHtml(pendingExternalUri, target)
                    if (!host.isCurrent(target) || id != model.activeTabId) {
                        runCatching { extGrant.close() }
                        return@collectLatest
                    }
                    replaceExternalGrant(target, extGrant)
                    mountedExternal[target] = pendingExternalUri
                    loadedExternal = true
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
                                runCatching { local?.close() }
                                local = null
                                if (parentDismissed?.first == target) parentDismissed = null
                                try { services.localProjects.attach(pid, target).close() } catch (_: SecurityException) {}
                            }
                        }
                    }
                } else null
                // This job belongs to the window and survives active-tab selection changes.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        combine(host.leases, core.viewModel) { live, state ->
                            val tabGone = state.spaces.none { space -> space.tabs.any { it.id == id } }
                            if (tabGone) externalHtmlTabs.remove(id)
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
}

@Composable
internal fun BrowserSession.Pages(stage: Stage, center: String?, backdrop: GraphicsLayer, inspecting: Boolean) {
    val host = services.webViewHost
    if (host != null) BindSurface(host)
    val target = current()
    val scroll = remember(target) { ViewportScroll(motion) }
    val start = with(LocalDensity.current) { stage.sidebar.toDp() }
    val tabs = remember(model.space) { model.space?.tabs.orEmpty() }
    val index = tabs.indexOfFirst { it.id == center }
    var retryVisible by remember(model.activeTabId, retry, target) { mutableStateOf(false) }
    LaunchedEffect(model.activeTabId, retry, target) {
        if (host != null && target == null) {
            delay(800)
            retryVisible = true
        }
    }
    val track = stage.tabs
    Box(Modifier.fillMaxWidth(if (inspecting) .58f else 1f).fillMaxHeight()
        .padding(start = start).clipToBounds().drawWithContent {
        backdrop.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop)
    }.graphicsLayer {
        val back = if (!focused && panel == null && motion.drawerProgress == 0f) motion.backProgress else 0f
        translationX = size.width * .1f * back
        scaleX = 1f - .05f * back
        scaleY = scaleX
    }) {
        val liveIndex = tabs.indexOfFirst { it.id == model.activeTabId } - index
        val liveModifier = Modifier.fillMaxSize().graphicsLayer {
            translationX = track.offset(liveIndex, motion.tabProgress())
        }
        if (target != null && host != null) {
            Box(liveModifier.nestedScroll(scroll)) {
                host.Viewport(target, Modifier.fillMaxSize()) { delta ->
                    if (target == current()) scroll.fromHost(delta)
                }
            }
        } else {
            Box(liveModifier, contentAlignment = Alignment.Center) {
                if (model.tab == null) {
                    FilledTonalButton({ edit() }) { Text("Search or enter address") }
                } else if (host == null) Text("WebView unavailable")
                else if (retryVisible) TextButton({ retry++ }) { Text("Retry page") }
            }
        }
        for (i in -1..1) {
            val tab = tabs.getOrNull(index + i) ?: continue
            if (tab.id == model.activeTabId && (target != null || retryVisible || host == null)) continue
            key(tab.id) {
                val bitmap = host?.preview(SurfaceOwner(profile, tab.id, SurfaceRole.Tab))?.asImageBitmap()
                Box(Modifier.fillMaxSize().graphicsLayer {
                    translationX = track.offset(i, motion.tabProgress())
                }.background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                    if (bitmap != null) Image(bitmap, null, Modifier.fillMaxSize(),
                        alignment = Alignment.TopStart, contentScale = ContentScale.Crop)
                    else if (host != null) Text(tab.title.ifBlank { tab.url })
                    else Text("WebView unavailable")
                }
            }
        }
    }
}

internal fun BrowserMotionController.tabProgress(): Float {
    val position = progress
    return if (flight.value?.track == MotionTrack.Tabs) position else 0f
}
