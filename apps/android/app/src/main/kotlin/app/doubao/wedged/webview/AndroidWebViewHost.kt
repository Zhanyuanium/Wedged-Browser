package app.doubao.wedged.webview

import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.doubao.wedged.R
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.DocumentScript
import app.doubao.wedged.core.DownloadService
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.core.HistoryItem
import app.doubao.wedged.core.Navigation
import app.doubao.wedged.core.ScriptMessage
import app.doubao.wedged.core.ScrollDelta
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease
import app.doubao.wedged.devtools.AndroidDevToolsService
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlinx.coroutines.withContext

/** A tab uses its profile's extension background even when the tab is already mounted. */
internal fun touchLeaseWithExtensions(pool: SurfacePool<*>, lease: WebViewLease) {
    if (!pool.isCurrent(lease)) return
    if (lease.owner.role == SurfaceRole.Tab) {
        for (slot in 0 until WebViewHost.MAX_SLOTS) {
            val other = pool.current(slot) ?: continue
            if (other.owner.role == SurfaceRole.ExtensionBackground && other.owner.profile == lease.owner.profile) {
                pool.touch(other)
                break
            }
        }
    }
    pool.touch(lease)
}

/** Install once in the application graph. Resolve each profile to its own long-lived CoreService. */
class AndroidWebViewHost private constructor(
    private val context: Context,
    private val coreForProfile: (String) -> CoreService,
) : WebViewHost {
    companion object {
        private var instance: AndroidWebViewHost? = null

        @Synchronized
        fun getInstance(context: Context, coreForProfile: (String) -> CoreService): AndroidWebViewHost =
            instance ?: AndroidWebViewHost(context.applicationContext, coreForProfile).also { instance = it }
    }

    var downloadService: DownloadService? = null
    private val pool = SurfacePool<BrowserSurface>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, error ->
            // Never include request data, URLs or credentials in diagnostics.
            Log.e("Wedged", "WebView operation failed (${error.javaClass.simpleName})")
        })
    private val missing = MutableStateFlow<Set<String>>(emptySet())
    override val missingFeatures = missing.asStateFlow()
    private val current = MutableStateFlow<List<WebViewLease>>(emptyList())
    /** Observe invalidation (including renderer loss) and acquire a new lease on demand. */
    override val leases = current.asStateFlow()

    private val checkpoints by lazy {
        WebView.setWebContentsDebuggingEnabled(false)
        missing.value = setOf(
            WebViewFeature.MULTI_PROFILE, WebViewFeature.SAVE_STATE, WebViewFeature.MUTE_AUDIO,
            WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD, WebViewFeature.COOKIE_INTERCEPT,
        ).filterNot(WebViewFeature::isFeatureSupported).toSet()
        scope.launch {
            while (isActive) {
                delay(15_000)
                runCatching { evaluateMemoryPolicy() }.onFailure {
                    Log.w("Wedged", "Memory policy unavailable (${it.javaClass.simpleName})")
                }
            }
        }
        Checkpoints(scope, Previews(context, scope), missing.value)
    }

    override fun currentLease(slot: Int) = pool.current(slot)

    override fun touch(lease: WebViewLease) {
        check(Looper.getMainLooper().isCurrentThread)
        touchLeaseWithExtensions(pool, lease)
    }

    override suspend fun acquire(owner: SurfaceOwner): WebViewLease? = withContext(Dispatchers.Main.immediate) {
        require(owner.profile.isNotBlank() && owner.id.isNotBlank())
        val storage = checkpoints
        check(WebViewFeature.MULTI_PROFILE !in missing.value) { "Update Android System WebView for profiles" }
        val core = coreForProfile(owner.profile)
        var previous: BrowserSurface? = null
        try {
            val lease = pool.acquire(owner, BrowserSurface::protected, ::destroy) { token, old ->
                previous = old
                old?.unbind()
                val view = old?.view ?: createView(owner)
                BrowserSurface(
                    token, view, core, scope, missing.value,
                    downloadService = downloadService,
                    valid = { pool.isCurrent(token) },
                    gone = { renderProcessGone(token) },
                    refreshPreview = { pool.get(token)?.let { storage.capturePreview(it) } },
                )
            } ?: return@withContext null
            try {
                checkNotNull(pool.get(lease)).bind(previous, storage.acquired(owner))
            } catch (failure: Throwable) {
                pool.remove(lease, ::destroy)
                throw failure
            }
            lease
        } finally {
            current.value = pool.live().map { it.lease }
        }
    }

    private fun createView(owner: SurfaceOwner): NestedScrollWebView {
        ProfileStore.getInstance().getOrCreateProfile(owner.profile)
        // WebView reads isLightTheme even before its first attachment to the activity.
        val base = if (owner.role == SurfaceRole.Tab) ContextThemeWrapper(context, R.style.BrowserTheme) else context
        val view = NestedScrollWebView(MutableContextWrapper(base))
        try {
            WebViewCompat.setProfile(view, owner.profile)
            if (owner.role == SurfaceRole.Tab && WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD !in missing.value) {
                view.pageBackground.install(view)
            }
            val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val background = if (nightMode == Configuration.UI_MODE_NIGHT_YES) 0xFF141318 else 0xFFFCF8FD
            view.setBackgroundColor(background.toInt())
            view.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                javaScriptEnabled = true
                domStorageEnabled = true
                if (WebViewFeature.COOKIE_INTERCEPT !in missing.value) {
                    WebSettingsCompat.setCookiesIncludedInShouldInterceptRequest(this, true)
                }
            }
            // Chromium startup can re-enable debugging in debuggable builds after the initial opt-out.
            if (!AndroidDevToolsService.isDebuggingActive) {
                WebView.setWebContentsDebuggingEnabled(false)
            }
            return view
        } catch (failure: Throwable) {
            view.destroy()
            throw failure
        }
    }

    override suspend fun release(lease: WebViewLease) {
        val budget = CleanupBudget(Long.MAX_VALUE, SystemClock::uptimeMillis)
        withContext(Dispatchers.Main.immediate) {
            pool.remove(lease) { destroy(it, budget) }
            current.value = pool.live().map { it.lease }
        }
    }

    private fun destroy(surface: BrowserSurface, budget: CleanupBudget? = null, dead: Boolean = false) {
        val jobs = if (dead) emptyList() else checkpoints.capture(surface, budget)
        surface.unbind(dead)
        val view = surface.view
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        checkpoints.disposed(surface, jobs)
    }

    private fun renderProcessGone(lease: WebViewLease) {
        // Chromium reports every affected WebView separately, even for a shared renderer.
        pool.remove(lease) { destroy(it, dead = true) }
        current.value = pool.live().map { it.lease }
    }

    private suspend fun evaluateMemoryPolicy() {
        val tabs = pool.live().filter { it.owner.role == SurfaceRole.Tab }
        for ((core, group) in tabs.groupBy { it.core }) {
            val changes = withContext(Dispatchers.IO) { core.evaluateMemoryPolicyTick(System.currentTimeMillis()) }
            for (change in changes) {
                val surface = group.find { it.owner.id == change.tabId } ?: continue
                if (!isCurrent(surface.lease) || surface.protected()) continue
                when (change.tier) {
                    TabMemoryTier.Active -> surface.resume()
                    TabMemoryTier.Suspended -> surface.suspendPage()
                    TabMemoryTier.Disposed -> release(surface.lease)
                }
            }
        }
    }

    override suspend fun checkpoint(deadlineUptimeMs: Long) = cleanup(deadlineUptimeMs, destroyAll = false)

    /** Final application teardown only. Activity recreation must retain the process pool. */
    suspend fun shutdown(deadlineUptimeMs: Long) = cleanup(deadlineUptimeMs, destroyAll = true)

    private suspend fun cleanup(deadlineUptimeMs: Long, destroyAll: Boolean) {
        val budget = CleanupBudget(deadlineUptimeMs, SystemClock::uptimeMillis)
        if (!destroyAll && budget.remaining() == 0L) return
        // Independent workers may finish later. Never join blocking IO or wait per slot.
        val work = scope.launch(Dispatchers.Main) {
            for (page in pool.live()) {
                if (destroyAll) pool.remove(page.lease) { destroy(it, budget) }
                else if (budget.remaining() > 0L) checkpoints.capture(page, budget)
            }
            if (destroyAll) current.value = pool.live().map { it.lease }
            budget.await(checkpoints.pending())
        }
        budget.await(listOf(work))
    }

    private fun surface(lease: WebViewLease): BrowserSurface? {
        check(Looper.getMainLooper().isCurrentThread)
        return pool.get(lease)
    }

    override fun load(lease: WebViewLease, url: String) {
        surface(lease)?.load(url)
    }

    override fun restoreTab(lease: WebViewLease) {
        surface(lease)?.restoreTab()
    }

    override suspend fun manifestLink(lease: WebViewLease, pageUrl: String): String? =
        withContext(Dispatchers.Main.immediate) {
            val view = surface(lease)?.view ?: return@withContext null
            if (view.url != pageUrl) return@withContext null
            withTimeoutOrNull(1500) {
                suspendCancellableCoroutine<String?> { result ->
                    view.evaluateJavascript("document.querySelector('link[rel~=manifest i]')?.href") { raw ->
                        val link = if (isCurrent(lease) && view.url == pageUrl && raw != null) {
                            runCatching { Json.decodeFromString<String?>(raw) }.getOrNull()
                        } else null
                        result.resume(link)
                    }
                }
            }
        }

    override fun navigate(lease: WebViewLease, action: Navigation) {
        surface(lease)?.navigate(action)
    }

    override fun backForwardHistory(lease: WebViewLease): List<HistoryItem> =
        surface(lease)?.backForwardHistory().orEmpty()

    override fun goBackOrForward(lease: WebViewLease, steps: Int) {
        surface(lease)?.goBackOrForward(steps)
    }

    override fun findInPage(
        lease: WebViewLease,
        query: String,
        onResult: (activeMatchOrdinal: Int, numberOfMatches: Int) -> Unit,
    ) {
        surface(lease)?.findInPage(query, onResult)
    }

    override fun findNextInPage(lease: WebViewLease, forward: Boolean) {
        surface(lease)?.findNextInPage(forward)
    }

    override fun clearFindInPage(lease: WebViewLease) {
        surface(lease)?.clearFindInPage()
    }

    override fun updateBottomClearance(lease: WebViewLease, clearanceCssPx: Int) {
        surface(lease)?.updateBottomClearance(clearanceCssPx)
    }

    override fun updateViewportClearance(
        lease: WebViewLease, topCssPx: Int, bottomCssPx: Int, leftCssPx: Int, rightCssPx: Int,
    ) {
        surface(lease)?.updateViewportClearance(topCssPx, bottomCssPx, leftCssPx, rightCssPx)
    }

    override fun preview(owner: SurfaceOwner): Bitmap? {
        check(Looper.getMainLooper().isCurrentThread)
        return checkpoints.previews.get(owner)
    }

    override fun observePageBackground(lease: WebViewLease, onChange: (Int?) -> Unit): AutoCloseable? =
        surface(lease)?.view?.pageBackground?.observe(onChange)

    override fun registerGet(lease: WebViewLease, origin: Uri, handler: GetHandler): AutoCloseable {
        val page = checkNotNull(surface(lease))
        return page.bindings.track(page.requests.register(origin, handler))
    }

    override fun registerNavigation(lease: WebViewLease, override: (String) -> Boolean): AutoCloseable {
        val page = checkNotNull(surface(lease))
        page.overrideNavigation = override
        return page.bindings.track { if (page.overrideNavigation === override) page.overrideNavigation = null }
    }

    override fun registerScript(lease: WebViewLease, script: DocumentScript): AutoCloseable =
        checkNotNull(surface(lease)).bindings.script(script)

    override fun registerBridge(
        lease: WebViewLease,
        world: String,
        name: String,
        originRules: Set<String>,
        receive: (ScriptMessage, reply: (String) -> Unit) -> Unit,
    ): AutoCloseable = checkNotNull(surface(lease)).bindings.bridge(world, name, originRules, receive = receive)

    @Composable
    override fun Viewport(lease: WebViewLease?, modifier: Modifier, onScroll: (ScrollDelta) -> Unit) {
        val listener by rememberUpdatedState(onScroll)
        val connection = remember(lease) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    val view = lease?.let(::surface)?.view ?: return Offset.Zero
                    // Compose represents upward content travel as a negative Y offset.
                    if (consumed.y != 0f) {
                        val max = view.maxY
                        listener(ScrollDelta(-consumed.y, view.scrollY.coerceIn(0, max), max))
                    }
                    return Offset.Zero
                }
            }
        }
        val page = lease?.let(::surface)
        var attaching by remember(lease) { mutableStateOf(false) }
        val surfaceColorArgb = MaterialTheme.colorScheme.surface.toArgb()
        Box(modifier.nestedScroll(connection)) {
            MountedView(lease, surfaceColorArgb) { attaching = true }
            if (page != null && (attaching || page.showingPreviewMask)) {
                val bitmap = preview(lease.owner)
                if (bitmap != null) {
                    WebViewPreview(bitmap, Modifier.matchParentSize())
                } else if (page.showingPreviewMask) {
                    Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surface))
                }
            }
            if (page != null && attaching) {
                LaunchedEffect(page) {
                    if (isCurrent(lease)) {
                        withTimeoutOrNull(120) { page.view.awaitVisualState(lease.generation) }
                    }
                    attaching = false
                }
            }
        }
    }

    @Composable
    private fun MountedView(lease: WebViewLease?, surfaceColorArgb: Int, onAttach: () -> Unit) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { FrameLayout(it).apply {
                setBackgroundColor(surfaceColorArgb)
                isNestedScrollingEnabled = true
                isSaveFromParentEnabled = false
            } },
            onRelease = { unmount(it) },
            update = { frame ->
                // An empty space has no surface. Hide the host without tearing down
                // Chromium's renderer. The hidden child is still eligible for eviction.
                if (lease == null) {
                    frame.clearFocus()
                    frame.visibility = View.INVISIBLE
                    return@AndroidView
                }
                frame.visibility = View.VISIBLE
                val page = surface(lease)
                frame.setBackgroundColor(surfaceColorArgb)
                page?.view?.setBackgroundColor(surfaceColorArgb)
                if (frame.getChildAt(0) !== page?.view) {
                    unmount(frame)
                    if (page != null) {
                        val view = page.view
                        (view.parent as? FrameLayout)?.let(::unmount)
                        (view.context as MutableContextWrapper).baseContext = frame.context
                        frame.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        onAttach()
                        page.resume()
                        touch(lease)
                    }
                }
            },
        )
    }

    private fun unmount(frame: FrameLayout) {
        val view = frame.getChildAt(0) as? NestedScrollWebView ?: return
        // Removing a focused child makes Android search the whole window for focus.
        // Keep that search out of Compose while AndroidView is applying a tab swap.
        if (view.hasFocus()) {
            frame.isFocusableInTouchMode = true
            frame.requestFocus()
            frame.post {
                frame.isFocusableInTouchMode = false
                frame.isFocusable = false
            }
        }
        frame.removeView(view)
        (view.context as MutableContextWrapper).baseContext = context
    }
}
