package app.doubao.wedged.webview

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Message
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.Navigation
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.WebViewLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class SavedPage(val history: NavigationHistorySnapshot, val native: Bundle?)

/** Per-acquisition callbacks. No callback follows a view into its next generation. */
internal class BrowserSurface(
    val lease: WebViewLease,
    val view: NestedScrollWebView,
    val core: CoreService,
    parent: CoroutineScope,
    private val missing: Set<String>,
    private val valid: () -> Boolean,
    private val gone: () -> Unit,
    private val save: () -> Unit,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val worlds = WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD !in missing
    val bindings = DocumentBindings(view, worlds, valid)
    val requests = Requests(lease, core, scope, valid)
    val owner = lease.owner
    private val tab get() = if (owner.role == SurfaceRole.Tab) core.viewModel.value.tab(owner.id) else null
    private var suspended = false
    private var audible = false
    private var loading = false
    private var restore: Job? = null
    private var checkpoint: SavedPage? = null
    private var scroll: NavigationHistorySnapshot? = null
    private var cosmetic: AutoCloseable? = null
    private var prepare: Job? = null
    private var pending: (() -> Unit)? = null
    private var enabled = false
    private var muted = false
    private var navigation: Job? = null
    private var document = 0L

    fun protected(): Boolean {
        val model = core.viewModel.value
        return (view.isShown && view.windowVisibility == View.VISIBLE) || audible ||
            (owner.role == SurfaceRole.Tab && (model.activeTabId == owner.id || tab?.isAudible == true))
    }

    fun bind(previous: BrowserSurface?, saved: SavedPage?) {
        checkpoint = saved
        audible = previous?.audible ?: (tab?.isAudible == true)
        suspended = previous?.suspended ?: false
        muted = previous?.muted ?: false
        loading = previous?.loading ?: false
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (valid()) publish()
            }
        }
        view.onSettled = { if (valid()) save() }
        view.beforeDetach = { if (valid()) save() }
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
        } else if (owner.role == SurfaceRole.Tab) {
            // Give the caller a chance to attach scoped handlers and scripts first.
            restore = scope.launch(Dispatchers.Main) {
                val state = saved?.history ?: runCatching {
                    withContext(Dispatchers.IO) { core.getTabHistorySnapshot(owner.id) }
                }.getOrNull()
                if (!isActive || !valid()) return@launch
                val url = state?.currentUrl ?: pageUrl(tab?.url) ?: return@launch
                open(url, state)
            }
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
        scope.cancel()
        view.onSettled = null
        view.beforeDetach = null
        bindings.revoke(dead)
    }

    fun load(url: String) {
        val target = pageUrl(url) ?: return
        restore?.cancel()
        open(target, checkpoint?.history)
    }

    private fun open(target: String, history: NavigationHistorySnapshot?) {
        val state = history?.takeIf { it.currentUrl == target && pageUrl(view.url) == null }
        prepareDocument(target) {
            val bundle = checkpoint?.native?.takeIf { state != null }
            checkpoint = null
            val restored = bundle?.let {
                runCatching { view.restoreState(Bundle(it))?.currentItem?.url }.getOrNull()
            }
            if (pageUrl(restored) != target) {
                scroll = state
                view.loadUrl(target)
            }
        }
    }

    fun navigate(action: Navigation) {
        restore?.cancel()
        scroll = null
        if (action == Navigation.Stop) {
            pending = null
            prepare?.cancel()
            view.stopLoading()
            loading = false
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

    private fun prepareDocument(url: String, action: (() -> Unit)?) {
        prepare?.cancel()
        cosmetic?.close()
        cosmetic = null
        requests.source = url
        pending = action
        enabled = core.viewModel.value.blockingEnabled(url)
        val address = url.toHttpUrlOrNull() ?: return
        if (!worlds || !enabled || address.host.isVirtual() ||
            (owner.role != SurfaceRole.Tab && owner.role != SurfaceRole.Pwa)
        ) {
            pending = null
            action?.invoke()
            return
        }
        val origin = address.newBuilder().username("").password("").encodedPath("/")
            .query(null).fragment(null).build().toString().removeSuffix("/")
        prepare = scope.launch {
            val source = runCatching {
                withContext(Dispatchers.IO) { core.getCosmeticFilters(url).source() }
            }.getOrNull()
            if (!isActive || !valid() || requests.source != url) return@launch
            if (!source.isNullOrBlank() && core.viewModel.value.blockingEnabled(url)) {
                cosmetic = bindings.script(DocumentScript(setOf(origin), source, "wedged.cosmetic", true), internal = true)
            }
            pending = null
            action?.invoke()
        }
    }

    private fun publish() {
        val node = tab ?: return
        val url = pageUrl(view.url) ?: return
        if (url != requests.source) return
        val title = view.title?.takeIf { it.isNotBlank() } ?: if (node.url == url) node.title else url
        val back = view.canGoBack()
        val forward = view.canGoForward()
        val sound = audible
        val busy = loading
        navigation?.cancel()
        navigation = scope.launch(Dispatchers.IO) {
            if (valid() && requests.source == url) {
                core.updateTabNavigation(owner.id, url, title, node.faviconUrl.takeIf { node.url == url },
                    busy, back, forward, sound)
            }
        }
    }

    private inner class Client : GetOnlyClient(requests::get) {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.method != "GET") return false
            if (valid() && request.isForMainFrame) {
                pageUrl(request.url.toString())?.let { prepareDocument(it, null) }
            }
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!valid()) return
            val target = pageUrl(url) ?: return
            document++
            loading = true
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

        override fun onPageFinished(view: WebView, url: String?) {
            if (!valid() || pageUrl(url) == null || url != requests.source || url != view.url) return
            loading = false
            publish()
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
