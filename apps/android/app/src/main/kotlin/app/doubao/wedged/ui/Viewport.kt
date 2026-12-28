package app.doubao.wedged.ui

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

/** The host callback supplies absolute bounds missing from Compose's relative post-scroll.
 * Accept one sample per position even when AndroidView also dispatches nested scroll.
 */
private class ViewportScroll(val motion: BrowserMotionController) : NestedScrollConnection {
    private var sample: ScrollDelta? = null
    private var lastY: Int? = null
    var revision by mutableIntStateOf(0)
        private set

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
            revision++
        }
        return Offset.Zero
    }
}

@Composable
private fun BrowserSession.BindSurface(host: WebViewHost) {
    // collectLatest waits for previous cleanup. Changes in size, scroll, IME and
    // chrome have no bearing on the ownership or lifetime of the surface.
    LaunchedEffect(this, host) {
        snapshotFlow { model.activeTabId to retry }.collectLatest { (id, _) ->
            if (id == null) return@collectLatest
            val tab = model.tab ?: return@collectLatest
            val owner = SurfaceOwner(profile, id, SurfaceRole.Tab)
            var acquired: WebViewLease? = null
            var local: AutoCloseable? = null
            try {
                val target = host.acquire(owner) ?: error("All browser surfaces are in use")
                acquired = target
                if (target.owner != owner || !host.isCurrent(target) || id != model.activeTabId) return@collectLatest
                if (tab.isLocalProject) {
                    val project = model.localProjects.find {
                        tab.localOrigin == "https://" + it.virtualHost || tab.url.startsWith("https://" + it.virtualHost + "/")
                    } ?: error("Authorize this project folder again")
                    local = services.localProjects?.attach(project.id, target) ?: error("Local projects unavailable")
                }
                services.extensions?.attach(target)
                if (!host.isCurrent(target) || id != model.activeTabId) return@collectLatest
                motion.resetScroll()
                lease = target
                awaitCancellation()
            } catch (e: Exception) {
                report(e)
            } finally {
                val target = acquired
                if (target != null) withContext(NonCancellable) {
                    if (lease == target) lease = null
                    val grant = parentGrant
                    if (grant?.first == target) {
                        parentGrant = null
                        try { grant.second.close() } catch (e: Exception) { report(e) }
                    }
                    try { local?.close() } catch (e: Exception) { report(e) }
                    if (host.isCurrent(target)) try {
                        services.extensions?.detach(target)
                    } catch (e: Exception) { report(e) }
                    // Viewport detachment captures a fresh preview. Leave live tabs in
                    // the host's bounded MRU pool. Explicit release destroys the view.
                    val closed = model.spaces.none { space -> space.tabs.any { it.id == id } }
                    if (closed && host.isCurrent(target)) try {
                        host.release(target)
                    } catch (e: Exception) { report(e) }
                }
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
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(scroll, stage.width, stage.height) {
        snapshotFlow { scroll.revision }.collectLatest {
            delay(140)
            revision++
        }
    }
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
                val bitmap = remember(host, tab.id, revision, target) {
                    host?.preview(SurfaceOwner(profile, tab.id, SurfaceRole.Tab))?.asImageBitmap()
                }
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
