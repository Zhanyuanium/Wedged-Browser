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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.HistoryItem
import app.doubao.wedged.core.Navigation
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.WebViewLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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
 * Tracks `restoring`, `loading`, `pending`, and document generation so cancellation, error pages,
 * intercepted navigations, or redirect / `replaceState` URL mismatches always reset state and
 * never leave a static preview covering a live WebView.
 */
internal class SurfaceLoadState(
    initialLoading: Boolean = false,
    private val onRestoringChanged: ((Boolean) -> Unit)? = null,
) {
    var restoring: Boolean = false
        private set(value) {
            if (field != value) {
                field = value
                onRestoringChanged?.invoke(value)
            }
        }
    var loading: Boolean = initialLoading
        private set
    var document: Long = 0L
        private set
    var pending: (() -> Unit)? = null
        private set

    fun syncInitialLoading(value: Boolean) {
        loading = value
    }

    fun beginRestore(targetUrl: String?, currentViewUrl: String?): Boolean {
        if (pageUrl(targetUrl) == null || pageUrl(currentViewUrl) != null) {
            restoring = false
            return false
        }
        restoring = true
        return true
    }

    fun onRestoreAborted() {
        restoring = false
    }

    fun onExplicitLoadOrNavigate() {
        restoring = false
    }

    fun onStop() {
        pending = null
        restoring = false
        loading = false
    }

    fun beginPrepare(url: String, action: (() -> Unit)?): HttpUrl? {
        pending = action
        val address = url.toHttpUrlOrNull()
        if (address == null) {
            pending = null
            restoring = false
            loading = false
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
        pending = null
        restoring = false
        loading = false
    }

    fun onMainFrameOverrideIntercepted() {
        pending = null
        restoring = false
        loading = false
    }

    fun onPageStarted(): Long {
        loading = true
        return ++document
    }

    fun onVisualCommitComplete(requestId: Long) {
        if (requestId == document) {
            restoring = false
        }
    }

    fun onReceivedError(isForMainFrame: Boolean): Boolean {
        if (!isForMainFrame) return false
        pending = null
        restoring = false
        loading = false
        return true
    }

    fun onReceivedHttpError(isForMainFrame: Boolean): Boolean {
        if (!isForMainFrame) return false
        restoring = false
        loading = false
        return true
    }

    fun onPageFinished(finishedUrl: String?, sourceUrl: String?, viewUrl: String?): Boolean {
        loading = false
        val matched = pageUrl(finishedUrl) != null && finishedUrl == sourceUrl && finishedUrl == viewUrl
        if (!matched) {
            restoring = false
        }
        return matched
    }

    fun onRestoreFallbackTimeout(version: Long) {
        if (version == document) {
            restoring = false
        }
    }

    fun onUnbind() {
        pending = null
        restoring = false
        loading = false
    }
}

/** Per-acquisition callbacks. No callback follows a view into its next generation. */
internal class BrowserSurface(
    val lease: WebViewLease,
    val view: NestedScrollWebView,
    val core: CoreService,
    parent: CoroutineScope,
    private val missing: Set<String>,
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
    var restoring by mutableStateOf(false)
        private set
    private val loadState = SurfaceLoadState { restoring = it }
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
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (valid()) publish()
            }
        }
        view.onSettled = { if (valid()) refreshPreview() }
        view.beforeDetach = { if (valid()) refreshPreview() }
        if (owner.role == SurfaceRole.Tab || owner.role == SurfaceRole.Pwa) {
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
            val previousPrepare = prepare
            prepare = null
            previousPrepare?.cancel()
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
            if (offset == 0) view.reload() else view.goBackOrForward(offset)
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

    private var appliedBottomClearancePx: Int = -1

    /**
     * Updates webpage bottom-control clearance ONCE per settled chrome state (Doc 07 §7 & Doc 03 §3.3).
     * Never mutates the native WebView View height and never runs per-frame.
     */
    fun updateBottomClearance(clearanceCssPx: Int) {
        val clamped = clearanceCssPx.coerceIn(0, 120)
        if (appliedBottomClearancePx == clamped && pageUrl(view.url) != null) return
        appliedBottomClearancePx = clamped
        if (pageUrl(view.url) == null) return
        applyBottomClearanceScript(clamped)
    }

    private fun applyBottomClearanceScript(px: Int) {
        val js = """
            (() => {
              const px = $px;
              const root = document.documentElement;
              if (!root) return;
              root.style.setProperty('--wedged-bottom-clearance', px + 'px');
              root.style.scrollPaddingBottom = px > 0 ? (px + 'px') : '';
              let st = document.getElementById('__wedged_clearance_style__');
              if (px <= 0) {
                if (st) st.remove();
                return;
              }
              if (!st) {
                st = document.createElement('style');
                st.id = '__wedged_clearance_style__';
                (document.head || root).appendChild(st);
              }
              st.textContent = 'html { --wedged-bottom-clearance: ' + px + 'px; scroll-padding-bottom: ' + px + 'px; } body { padding-bottom: max(env(safe-area-inset-bottom, 0px), ' + px + 'px) !important; }';
            })();
        """.trimIndent()
        try { view.evaluateJavascript(js, null) } catch (_: Throwable) {}
    }

    private fun prepareDocument(url: String, action: (() -> Unit)?): Boolean {
        val previousPrepare = prepare
        prepare = null
        previousPrepare?.cancel()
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
        val title = view.title?.takeIf { it.isNotBlank() && liveUrl != null }
            ?: if (node.url == url) node.title else url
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
                    val previousPrepare = prepare
                    prepare = null
                    previousPrepare?.cancel()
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
            loadState.onPageStarted()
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
            if (restoring && valid() && (view.url == url || pageUrl(view.url) != null)) {
                val expectedDocument = document
                view.postVisualStateCallback(expectedDocument, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (valid()) loadState.onVisualCommitComplete(requestId)
                    }
                })
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!valid()) return
            if (loadState.onReceivedError(request.isForMainFrame)) {
                val previousPrepare = prepare
                prepare = null
                previousPrepare?.cancel()
                publish()
            }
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
            if (!matched) {
                if (liveUrl != null && requests.source != liveUrl) {
                    prepareDocument(liveUrl, null)
                }
                publish()
                if (liveUrl != null) this@BrowserSurface.view.refreshAfterLayout()
                return
            }
            publish()
            if (appliedBottomClearancePx > 0) {
                applyBottomClearanceScript(appliedBottomClearancePx)
            }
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
            if (restoring) {
                scope.launch {
                    delay(500)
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
