package app.doubao.wedged.webview

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Message
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.DownloadService
import app.doubao.wedged.core.HistoryItem
import app.doubao.wedged.core.Navigation
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.PwaManifestCandidate
import app.doubao.wedged.core.PwaService
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.Ui
import app.doubao.wedged.core.WebViewLease
import app.doubao.wedged.downloads.dispositionFileName
import app.doubao.wedged.ffi.SiteIcons
import app.doubao.wedged.ffi.siteOrigin
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal data class SavedPage(val history: NavigationHistorySnapshot, val native: Bundle?)

/**
 * Pure eviction-protection rule across the 3-slot pool.
 * Tab protection is driven solely by active tab ownership and audio state—never by stale
 * `view.isShown` before Compose unmounts a deselected tab.
 */
internal fun isSurfaceProtected(
    owner: SurfaceOwner,
    activeTabId: String?,
    visible: Boolean,
    audible: Boolean,
    tabAudible: Boolean = false,
): Boolean = when (owner.role) {
    SurfaceRole.Tab -> activeTabId == owner.id || audible || tabAudible
    SurfaceRole.Pwa -> visible || audible
    SurfaceRole.ExtensionPopup, SurfaceRole.DevTools -> visible
    SurfaceRole.ExtensionBackground -> false
}

/**
 * Tracks the preview mask, loading, pending navigation, and document generation so cancellation, error pages,
 * intercepted navigations, or redirect / `replaceState` URL mismatches always reset state and
 * never leave a static preview covering a live WebView.
 */
internal class SurfaceLoadState(
    initialLoading: Boolean = false,
    private val onPreviewMaskChanged: ((Boolean) -> Unit)? = null,
) {
    private enum class PreviewMask { Restore, Reload }

    private var mask: PreviewMask? = null
        set(value) {
            if (field != value) {
                field = value
                onPreviewMaskChanged?.invoke(value != null)
            }
        }
    val restoring get() = mask == PreviewMask.Restore
    val reloadingMask get() = mask == PreviewMask.Reload
    var loading: Boolean = initialLoading
        private set
    var document: Long = 0L
        private set
    var pending: (() -> Unit)? = null
        private set
    private var downloadUrl: String? = null
    private var interceptedAt = 0L

    fun syncInitialLoading(value: Boolean) {
        loading = value
    }

    fun beginRestore(targetUrl: String?, currentViewUrl: String?): Boolean {
        if (pageUrl(targetUrl) == null || pageUrl(currentViewUrl) != null) {
            onRestoreAborted()
            return false
        }
        mask = PreviewMask.Restore
        return true
    }

    fun beginReloadMask() {
        // Invalidate callbacks from the previous load even before onPageStarted arrives.
        document++
        mask = PreviewMask.Reload
    }

    fun onRestoreAborted() {
        if (restoring) mask = null
    }

    fun onExplicitLoadOrNavigate() {
        downloadUrl = null
        mask = null
    }

    fun onStop() {
        pending = null
        mask = null
        loading = false
    }

    fun beginPrepare(url: String, action: (() -> Unit)?): HttpUrl? {
        pending = action
        val address = url.toHttpUrlOrNull()
        if (address == null) {
            abortPrepare()
            return null
        }
        return address
    }

    fun completePrepare(): (() -> Unit)? {
        val callback = pending
        pending = null
        return callback
    }

    fun abortPrepare() {
        onStop()
    }

    fun onMainFrameOverrideIntercepted() {
        onStop()
    }

    fun onDownloadIntercepted(url: String, nowMillis: Long = System.nanoTime() / 1_000_000) {
        onStop()
        downloadUrl = url
        interceptedAt = nowMillis
    }

    fun consumeDownloadError(
        isForMainFrame: Boolean,
        url: String,
        code: Int,
        description: String,
        nowMillis: Long = System.nanoTime() / 1_000_000,
    ): Boolean {
        if (!isForMainFrame || downloadUrl != url || nowMillis - interceptedAt !in 0L..1000L) return false
        downloadUrl = null
        return code == WebViewClient.ERROR_UNKNOWN || description.contains("ERR_ABORTED", ignoreCase = true)
    }

    fun onPageStarted(): Long {
        downloadUrl = null
        loading = true
        return ++document
    }

    fun onVisualCommitComplete(requestId: Long) {
        if (requestId == document) {
            mask = null
        }
    }

    fun onReceivedError(isForMainFrame: Boolean): Boolean {
        if (!isForMainFrame) return false
        onStop()
        return true
    }

    fun onReceivedHttpError(isForMainFrame: Boolean): Boolean {
        if (!isForMainFrame) return false
        mask = null
        loading = false
        return true
    }

    fun onPageFinished(finishedUrl: String?, sourceUrl: String?, viewUrl: String?): Boolean {
        loading = false
        val matched = pageUrl(finishedUrl) != null && finishedUrl == sourceUrl && finishedUrl == viewUrl
        if (!matched) {
            mask = null
        }
        return matched
    }

    fun onRestoreFallbackTimeout(version: Long) {
        if (version == document) {
            mask = null
        }
    }

    fun onUnbind() {
        downloadUrl = null
        onStop()
    }
}

internal suspend fun WebView.awaitVisualState(version: Long) = suspendCancellableCoroutine<Unit> { result ->
    postVisualStateCallback(version, object : WebView.VisualStateCallback() {
        override fun onComplete(requestId: Long) {
            result.resume(Unit)
        }
    })
}

private const val ICON_LINKS = """
(() => {
  const links = Array.from(document.querySelectorAll('link[rel][href]'))
  const manifest = links.find(l => l.rel.toLowerCase().split(/\s+/).includes('manifest'))
  const icons = links.filter(l => /(^|\s)(icon|apple-touch-icon(-precomposed)?)(\s|$)/i.test(l.rel))
  const score = l => parseInt(l.sizes.value) || (/apple/i.test(l.rel) ? 180 : 16)
  const candidates = icons.sort((a,b) => score(b)-score(a)).map(l => l.href)
    .filter(href => href.length <= 65536).slice(0,12)
  return [manifest?.href?.length <= 8192 ? manifest.href : '', ...candidates]
})()
"""

/** Per-acquisition callbacks. No callback follows a view into its next generation. */
internal class BrowserSurface(
    val lease: WebViewLease,
    val view: NestedScrollWebView,
    val core: CoreService,
    parent: CoroutineScope,
    private val missing: Set<String>,
    private val icons: SiteIcons,
    private val pwa: PwaService,
    private val downloadService: DownloadService?,
    private val valid: () -> Boolean,
    private val gone: () -> Unit,
    private val refreshPreview: () -> Unit,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val worlds = WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD !in missing
    val bindings = DocumentBindings(view, worlds, valid)
    val requests = Requests(lease, core, scope, valid)
    val owner = lease.owner
    var overrideNavigation: ((String) -> Boolean)? = null
    private val tab get() = if (owner.role == SurfaceRole.Tab) core.viewModel.value.tab(owner.id) else null
    private var suspended = false
    private var audible = false
    private var restore: Job? = null
    private var checkpoint: SavedPage? = null
    private var scroll: NavigationHistorySnapshot? = null
    private var cosmetic: AutoCloseable? = null
    private var prepare: Job? = null
    private var enabled = false
    private var muted = false
    private var navigation: Job? = null
    var errorKey by mutableStateOf<String?>(null)
        private set
    var showingPreviewMask by mutableStateOf(false)
        private set
    private val loadState = SurfaceLoadState { showingPreviewMask = it }
    private val loading get() = loadState.loading
    private val document get() = loadState.document
    private val pending get() = loadState.pending

    fun protected(): Boolean {
        val model = core.viewModel.value
        val visible = view.isShown && view.windowVisibility == View.VISIBLE
        return isSurfaceProtected(
            owner = owner,
            activeTabId = model.activeTabId,
            visible = visible,
            audible = audible,
            tabAudible = tab?.isAudible == true,
        )
    }

    fun bind(previous: BrowserSurface?, saved: SavedPage?) {
        checkpoint = saved
        audible = previous?.audible ?: (tab?.isAudible == true)
        suspended = previous?.suspended ?: false
        muted = previous?.muted ?: false
        loadState.syncInitialLoading((previous?.loading == true) && pageUrl(view.url) != null && view.progress < 100)
        val zoomable = owner.role == SurfaceRole.Tab || owner.role == SurfaceRole.Pwa
        view.settings.apply {
            setSupportZoom(zoomable)
            builtInZoomControls = zoomable
            displayZoomControls = false
        }
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                if (valid()) discoverIcons(icon)
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (valid()) publish()
            }
        }
        view.onSettled = { if (valid() && !showingPreviewMask) refreshPreview() }
        view.beforeDetach = view.onSettled
        if (owner.role == SurfaceRole.Tab || owner.role == SurfaceRole.Pwa) {
            downloadService?.let(::bindDownloads)
            bindings.observeMedia {
                if (it != audible) {
                    audible = it
                    publish()
                }
            }
        }
        resume()
        scope.launch {
            core.viewModel.collect { model ->
                if (!valid()) return@collect
                val url = requests.source
                if (url != null && model.blockingEnabled(url) != enabled) prepareDocument(url, pending)
                if (owner.role == SurfaceRole.Tab) {
                    if (model.activeTabId == owner.id && suspended) resume()
                    mute(suspended || tab?.isMuted == true)
                }
            }
        }
        val live = pageUrl(view.url)
        if (live != null) {
            prepareDocument(live, null)
        }
    }

    val manifest = MutableStateFlow<PwaManifestCandidate?>(null)
    private var discovery: Job? = null

    private fun discoverIcons(bitmap: Bitmap?) {
        if (owner.role != SurfaceRole.Tab || errorKey != null) return
        val url = view.url ?: return
        if (siteOrigin(url) == null) return
        val version = document
        fun current() = valid() && document == version && view.url == url
        discovery?.cancel()
        discovery = scope.launch {
            delay(120)
            if (!current()) return@launch
            val links = suspendCancellableCoroutine<List<String>> { continuation ->
                view.evaluateJavascript(ICON_LINKS) { raw ->
                    continuation.resume(runCatching {
                        kotlinx.serialization.json.Json.decodeFromString<List<String>>(raw)
                    }.getOrDefault(emptyList()))
                }
            }
            if (!current()) return@launch
            val urls = links.drop(1)
            val link = links.firstOrNull().orEmpty()
            val candidate = if (link.isEmpty()) null else runCatching { pwa.discover(url, link) }.getOrNull()
            if (!current()) return@launch
            manifest.value = candidate?.copy(iconUrls = urls)
            val ranked = candidate?.icons.orEmpty().map { it.src } + urls
            try {
                icons.resolve(url, ranked.distinct(), bitmap)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // An unavailable icon must never fail navigation.
            }
        }
    }

    private val pendingBlobs = mutableMapOf<String, String>()

    private fun bindDownloads(service: DownloadService) {
        if (worlds) {
            bindings.bridge("wedged.download", "WedgedBlobDownload", setOf("*"), internal = true) { msg, _ ->
                if (!msg.mainFrame || pendingBlobs.isEmpty()) return@bridge
                scope.launch {
                    val data = withContext(Dispatchers.Default) {
                        runCatching { JSONObject(msg.body) }.getOrNull()
                    } ?: return@launch
                    val id = data.optString("id")
                    val source = data.optString("source")
                    if (!valid() || pendingBlobs[id] != source) return@launch
                    pendingBlobs.remove(id)
                    val payload = data.optString("dataUrl")
                    if (!payload.startsWith("data:")) {
                        Toast.makeText(view.context, Ui["downloads.failed"], Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    service.saveInlineDownload(data.optString("name"), data.optString("mime"), payload, source)
                }
            }
            // evaluateJavascript runs in the page world. Only the isolated listener has the bridge.
            bindings.script(DocumentScript(setOf("*"), """
                document.addEventListener('wedged-blob-result', event => {
                  if (typeof event.detail === 'string') WedgedBlobDownload.postMessage(event.detail);
                });
            """.trimIndent(), "wedged.download", true), internal = true)
        }
        view.setDownloadListener { url, agent, disposition, mime, _ ->
            if (!valid() || url.isNullOrBlank()) return@setDownloadListener
            cancelPrepare()
            loadState.onDownloadIntercepted(url)
            val referer = pageUrl(view.url)
            requests.source = referer
            publish()
            applyViewportClearance()
            when (url.substringBefore(':').lowercase()) {
                "http", "https" -> service.enqueueHttpDownload(url, agent, disposition, mime, referer)
                "data" -> scope.launch {
                    service.saveInlineDownload(dispositionFileName(disposition), mime, url, referer.orEmpty())
                }
                "blob" -> if (worlds) {
                    readBlob(url, dispositionFileName(disposition), mime)
                } else {
                    Toast.makeText(view.context, Ui["error.webView"], Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun readBlob(url: String, suggestedName: String?, mimeType: String?) {
        val id = UUID.randomUUID().toString()
        pendingBlobs[id] = url
        val js = """
            (() => {
              const source = ${JSONObject.quote(url)};
              const link = Array.from(document.links).find(a => a.href === source && a.download);
              const name = ${JSONObject.quote(suggestedName.orEmpty())} || link?.download || '';
              const send = (dataUrl, mime) => {
                const detail = JSON.stringify({id: '$id', name, mime, dataUrl, source});
                document.dispatchEvent(new CustomEvent('wedged-blob-result', {detail}));
              };
              fetch(source).then(r => r.blob()).then(blob => {
                const reader = new FileReader();
                reader.onloadend = () => send(reader.result, blob.type || ${JSONObject.quote(mimeType.orEmpty())});
                reader.readAsDataURL(blob);
              }).catch(() => send('', ''));
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    fun restoreTab() {
        val url = pageUrl(tab?.url)
        if (!loadState.beginRestore(url, view.url)) return
        val targetUrl = checkNotNull(url)
        val previousRestore = restore
        restore = null
        previousRestore?.cancel()
        val version = nativeVersion()
        var currentJob: Job? = null
        val job = scope.launch {
            var launched = false
            try {
                val history = checkpoint?.history ?: runCatching { core.getTabHistorySnapshot(owner.id) }.getOrNull()
                if (history?.currentUrl == targetUrl && checkpoint == null) {
                    val bundle = runCatching {
                        val bytes = core.getTabNativeState(owner.id, NATIVE_KIND) ?: return@runCatching null
                        val decoded = withContext(Dispatchers.IO) { bytes.decodeState(version, targetUrl) }
                        if (decoded == null) core.deleteTabNativeState(owner.id, NATIVE_KIND)
                        decoded
                    }.getOrNull()
                    checkpoint = SavedPage(history, bundle)
                }
                if (isActive && valid() && targetUrl == pageUrl(tab?.url) && pageUrl(view.url) == null) {
                    launched = open(targetUrl, history)
                }
            } finally {
                if (!launched && (currentJob == null || restore === currentJob)) {
                    restore = null
                    loadState.onRestoreAborted()
                }
            }
        }
        if (job.isActive) {
            currentJob = job
            restore = job
        }
    }

    private fun mute(value: Boolean) {
        if (muted != value && WebViewFeature.MUTE_AUDIO !in missing) {
            WebViewCompat.setAudioMuted(view, value)
            muted = value
        }
    }

    fun resume() {
        val resumed = suspended
        if (resumed) view.onResume()
        suspended = false
        mute(tab?.isMuted == true)
        if (resumed || tab?.memoryTier?.let { it != TabMemoryTier.Active } == true) {
            acknowledge(TabMemoryTier.Active)
        }
    }

    fun suspendPage() {
        if (protected() || suspended || WebViewFeature.MUTE_AUDIO in missing) return
        mute(true)
        view.onPause()
        suspended = true
        acknowledge(TabMemoryTier.Suspended)
    }

    private fun acknowledge(tier: TabMemoryTier) {
        scope.launch {
            if (valid() && suspended == (tier == TabMemoryTier.Suspended)) core.setTabMemoryTier(owner.id, tier)
        }
    }

    fun unbind(dead: Boolean = false) {
        if (!dead) view.setDownloadListener(null)
        pendingBlobs.clear()
        prepare = null
        restore = null
        loadState.onUnbind()
        scope.cancel()
        view.onSettled = null
        view.beforeDetach = null
        bindings.revoke(dead)
    }

    fun load(url: String) {
        loadState.onExplicitLoadOrNavigate()
        val previousRestore = restore
        restore = null
        previousRestore?.cancel()
        val target = pageUrl(url) ?: return
        open(target, checkpoint?.history)
    }

    private fun open(target: String, history: NavigationHistorySnapshot?): Boolean {
        val state = history?.takeIf { it.currentUrl == target && pageUrl(view.url) == null }
        return prepareDocument(target) {
            val bundle = checkpoint?.native?.takeIf { state != null }
            checkpoint = null
            val restored = bundle?.let {
                runCatching { view.restoreState(Bundle(it))?.currentItem?.url }.getOrNull()
            }
            // Chromium's native history can round scroll offsets on restore. Reapply
            // the exact device-pixel checkpoint after layout even when history loaded.
            scroll = state
            if (pageUrl(restored) != target) view.loadUrl(target)
        }
    }

    fun navigate(action: Navigation) {
        loadState.onExplicitLoadOrNavigate()
        val previousRestore = restore
        restore = null
        previousRestore?.cancel()
        scroll = null
        if (action == Navigation.Stop) {
            cancelPrepare()
            loadState.onStop()
            view.stopLoading()
            publish()
            return
        }
        val offset = when (action) {
            Navigation.Back -> -1
            Navigation.Forward -> 1
            else -> 0
        }
        val list = view.copyBackForwardList()
        val index = list.currentIndex + offset
        if (index !in 0 until list.size) return
        val url = pageUrl(list.getItemAtIndex(index)?.url) ?: return
        prepareDocument(url) {
            if (action == Navigation.Reload) {
                if (pageUrl(view.url) != null) {
                    refreshPreview()
                    loadState.beginReloadMask()
                }
                view.reload()
            } else {
                view.goBackOrForward(offset)
            }
        }
    }

    fun backForwardHistory(): List<HistoryItem> {
        val list = view.copyBackForwardList()
        val current = list.currentIndex
        if (list.size <= 0) return emptyList()
        return (0 until list.size).mapNotNull { i ->
            val item = list.getItemAtIndex(i) ?: return@mapNotNull null
            val url = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            HistoryItem(
                offset = i - current,
                title = item.title?.takeIf { it.isNotBlank() } ?: url,
                url = url,
                isCurrent = i == current,
            )
        }.asReversed()
    }

    fun goBackOrForward(steps: Int) {
        if (steps == 0) return
        loadState.onExplicitLoadOrNavigate()
        val previousRestore = restore
        restore = null
        previousRestore?.cancel()
        scroll = null
        val list = view.copyBackForwardList()
        val index = list.currentIndex + steps
        if (index !in 0 until list.size) return
        val url = pageUrl(list.getItemAtIndex(index)?.url) ?: return
        prepareDocument(url) {
            view.goBackOrForward(steps)
        }
    }

    fun findInPage(query: String, onResult: (Int, Int) -> Unit) {
        view.setFindListener { activeOrdinal, count, _ ->
            if (valid()) onResult(activeOrdinal, count)
        }
        if (query.isBlank()) {
            view.clearMatches()
            onResult(0, 0)
        } else {
            view.findAllAsync(query)
        }
    }

    fun findNextInPage(forward: Boolean) {
        view.findNext(forward)
    }

    fun clearFindInPage() {
        view.setFindListener(null)
        view.clearMatches()
    }

    private var clearance: ViewportClearance? = null
    private var appliedClearance: ViewportClearance? = null
    private var committed = false
    fun updateBottomClearance(bottom: Int) {
        val current = clearance ?: ViewportClearance.clamped(0, 0)
        updateViewportClearance(current.top, bottom, current.left, current.right)
    }

    fun updateViewportClearance(topCssPx: Int, bottomCssPx: Int, leftCssPx: Int, rightCssPx: Int) {
        clearance = ViewportClearance.clamped(topCssPx, bottomCssPx, leftCssPx, rightCssPx)
        applyViewportClearance()
    }

    // Reapply the settled values once per new document.
    private fun applyViewportClearance() {
        val target = clearance ?: return
        if ((loading && !committed) || appliedClearance == target || pageUrl(view.url) == null) return
        view.evaluateJavascript(target.script(), null)
        appliedClearance = target
    }

    private fun cancelPrepare() {
        val previousPrepare = prepare
        prepare = null
        previousPrepare?.cancel()
    }

    private fun prepareDocument(url: String, action: (() -> Unit)?): Boolean {
        cancelPrepare()
        cosmetic?.close()
        cosmetic = null
        val address = loadState.beginPrepare(url, action)
        if (address == null) {
            requests.source = null
            if (valid()) publish()
            return false
        }
        requests.source = url
        enabled = core.viewModel.value.blockingEnabled(url)
        if (!worlds || !enabled || address.host.isVirtual() ||
            (owner.role != SurfaceRole.Tab && owner.role != SurfaceRole.Pwa)
        ) {
            val callback = loadState.completePrepare()
            try {
                callback?.invoke()
            } catch (failure: Throwable) {
                loadState.abortPrepare()
                if (valid()) publish()
                throw failure
            }
            return true
        }
        val origin = address.newBuilder().username("").password("").encodedPath("/")
            .query(null).fragment(null).build().toString().removeSuffix("/")
        var currentJob: Job? = null
        val job = scope.launch {
            var completed = false
            try {
                val source = runCatching {
                    withContext(Dispatchers.IO) { core.getCosmeticFilters(url).source() }
                }.getOrNull()
                if (!isActive || !valid() || requests.source != url) return@launch
                if (!source.isNullOrBlank() && core.viewModel.value.blockingEnabled(url)) {
                    cosmetic = bindings.script(
                        DocumentScript(setOf(origin), source, "wedged.cosmetic", true),
                        internal = true,
                    )
                }
                val callback = loadState.completePrepare()
                completed = true
                callback?.invoke()
            } catch (failure: Throwable) {
                completed = false
                throw failure
            } finally {
                if (!completed && (currentJob == null || prepare === currentJob)) {
                    prepare = null
                    loadState.abortPrepare()
                    if (valid()) publish()
                }
            }
        }
        if (job.isActive) {
            currentJob = job
            prepare = job
        }
        return true
    }

    private fun publish() {
        val node = tab ?: return
        val liveUrl = pageUrl(view.url)
        val url = when {
            liveUrl != null && liveUrl == requests.source -> liveUrl
            !loading -> liveUrl ?: pageUrl(requests.source) ?: pageUrl(node.url)
            else -> null
        } ?: return
        val title = view.title?.takeIf { liveUrl == url && it.isNotBlank() && it != url }
            ?: node.title.takeIf { node.url == url && it.isNotBlank() && it != url }
            ?: url.toHttpUrlOrNull()?.host.orEmpty()
        val back = view.canGoBack()
        val forward = view.canGoForward()
        val sound = audible
        val busy = loading
        val expectedSource = requests.source
        navigation?.cancel()
        navigation = scope.launch(Dispatchers.IO) {
            if (valid() && requests.source == expectedSource) {
                core.updateTabNavigation(
                    owner.id, url, title, node.faviconUrl.takeIf { node.url == url },
                    busy, back, forward, sound,
                )
            }
        }
    }

    private inner class Client : GetOnlyClient(requests::get) {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.method != "GET") return false
            if (valid() && request.isForMainFrame) {
                if (overrideNavigation?.invoke(request.url.toString()) == true) {
                    cancelPrepare()
                    loadState.onMainFrameOverrideIntercepted()
                    pageUrl(view.url)?.let { requests.source = it }
                    publish()
                    return true
                }
                pageUrl(request.url.toString())?.let { prepareDocument(it, null) }
            }
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!valid()) return
            val target = pageUrl(url) ?: return
            discovery?.cancel()
            manifest.value = null
            errorKey = null
            loadState.onPageStarted()
            committed = false
            appliedClearance = null
            pendingBlobs.clear()
            bindings.resetMedia()
            audible = false
            if (requests.source != target) prepareDocument(target, null)
            publish()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (!valid()) return
            val target = pageUrl(url) ?: return
            if (target != pageUrl(view.url)) return
            if (requests.source != target) prepareDocument(target, null)
            publish()
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (!valid() || pageUrl(view.url) == null) return
            // Don't wait for images or third-party resources before clearing the chrome.
            committed = true
            applyViewportClearance()
            if (!showingPreviewMask) {
                this@BrowserSurface.view.refreshAfterLayout()
                return
            }
            val version = document
            fun stillMasked() = valid() && document == version && showingPreviewMask
            scope.launch {
                view.awaitVisualState(version)
                if (stillMasked()) {
                    loadState.onVisualCommitComplete(version)
                    this@BrowserSurface.view.refreshAfterLayout()
                }
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!valid() || !request.isForMainFrame) return
            if (loadState.consumeDownloadError(true, request.url.toString(), error.errorCode, error.description.toString())) {
                requests.source = pageUrl(view.url)
            } else {
                if (owner.role == SurfaceRole.Tab && request.url.host?.isVirtual() == false) {
                    errorKey = when (error.errorCode) {
                        ERROR_TIMEOUT -> "error.timeout"
                        ERROR_FAILED_SSL_HANDSHAKE -> "error.certificate"
                        ERROR_CONNECT, ERROR_HOST_LOOKUP -> "error.offline"
                        else -> "error.title"
                    }
                }
                loadState.onReceivedError(true)
                cancelPrepare()
            }
            publish()
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (!valid()) return
            if (loadState.onReceivedHttpError(request.isForMainFrame)) {
                publish()
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!valid()) {
                loadState.onUnbind()
                return
            }
            val liveUrl = pageUrl(view.url)
            val matched = loadState.onPageFinished(url, requests.source, view.url)
            applyViewportClearance()
            if (!matched) {
                if (liveUrl != null && requests.source != liveUrl) {
                    prepareDocument(liveUrl, null)
                }
                publish()
                if (liveUrl != null) this@BrowserSurface.view.refreshAfterLayout()
                return
            }
            publish()
            discoverIcons(view.favicon)
            val target = scroll
            scroll = null
            val version = document
            if (target != null && target.currentUrl == url) {
                view.post {
                    if (valid() && version == document && view.url == url) {
                        view.scrollTo(target.scrollX.toInt(), target.scrollY.toInt())
                    }
                }
            }
            this@BrowserSurface.view.refreshAfterLayout()
            if (showingPreviewMask) {
                scope.launch {
                    delay(500L)
                    if (valid()) loadState.onRestoreFallbackTimeout(version)
                }
            }
        }

        override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
            dontResend.sendToTarget()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (valid()) gone()
            return true
        }
    }
}
