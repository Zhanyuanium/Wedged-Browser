package app.doubao.wedged

import android.app.Application
import android.content.res.Configuration
import android.os.SystemClock
import android.util.Log
import app.doubao.wedged.core.PlatformServices
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease
import app.doubao.wedged.downloads.AndroidDownloadService
import app.doubao.wedged.extensions.AndroidExtensionHost
import app.doubao.wedged.ffi.EngineCoreService
import app.doubao.wedged.ffi.RustWedgedEngineClient
import app.doubao.wedged.ffi.SiteIcons
import app.doubao.wedged.localfiles.AndroidLocalDocuments
import app.doubao.wedged.localfiles.SafLocalProjectService
import app.doubao.wedged.pwa.AndroidPwaService
import app.doubao.wedged.ui.SKIN_KEY
import app.doubao.wedged.ui.Skins
import app.doubao.wedged.webview.AndroidWebViewHost
import java.util.Locale
import kotlinx.coroutines.*

internal const val PROFILE = "Wedged"

class WedgedApplication : Application() {
    internal val skins by lazy { Skins(this) }
    internal lateinit var siteIcons: SiteIcons
        private set
    internal val documents by lazy { AndroidLocalDocuments(this) }
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // A launcher task and a shortcut can race on cold start. Share one open and one pool.
    private val graph = process.async(start = CoroutineStart.LAZY) {
        val core = withContext(Dispatchers.IO) {
            EngineCoreService.open(RustWedgedEngineClient, filesDir.resolve("wedged.sqlite").absolutePath)
        }
        try {
            core.setLocale(Locale.getDefault().toLanguageTag())
            withContext(Dispatchers.IO) { skins.load() }
            core.getSettings().find { it.key == SKIN_KEY }?.let { skins.select(it.stringValue) }
            Log.i("Wedged", "Opened Rust core ${core.coreVersion()}")
            val host = AndroidWebViewHost.getInstance(this@WedgedApplication) { profile ->
                require(profile == PROFILE)
                core
            }
            siteIcons = core.iconStore(cacheDir.resolve("favicons/$PROFILE").absolutePath)
            val pwa = AndroidPwaService(this@WedgedApplication, core, PROFILE)
            host.icons = siteIcons
            host.pwa = pwa
            val downloads = AndroidDownloadService(this@WedgedApplication)
            host.downloadService = downloads
            PlatformServices(
                core = core,
                webViewHost = host,
                extensions = AndroidExtensionHost(this@WedgedApplication, core, host, PROFILE),
                localProjects = SafLocalProjectService(this@WedgedApplication, core, host, PROFILE),
                pwa = pwa,
                downloads = downloads,
            )
        } catch (failure: Throwable) {
            core.close()
            throw failure
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (graph.isActive || graph.isCompleted && !graph.isCancelled) process.launch {
            val tag = Locale.getDefault().toLanguageTag()
            if (tag != lastLocale) {
                graph.await().core.setLocale(tag)
                lastLocale = tag
            }
        }
    }

    private var lastLocale = Locale.getDefault().toLanguageTag()

    internal suspend fun services() = graph.await()

    internal fun checkpoint() {
        if (!graph.isCompleted || graph.isCancelled) return
        val deadline = SystemClock.uptimeMillis() + WebViewHost.BACKGROUND_BUDGET_MS
        process.launch { graph.await().webViewHost?.checkpoint(deadline) }
    }

    internal fun releaseLease(lease: WebViewLease) {
        if (!graph.isCompleted || graph.isCancelled) return
        process.launch {
            runCatching { graph.await().webViewHost?.release(lease) }
                .onFailure { Log.w("Wedged", "Failed to release lease (${it.javaClass.simpleName})") }
        }
    }

    internal fun launchProcessCleanup(block: suspend () -> Unit) {
        process.launch {
            runCatching { block() }
                .onFailure { Log.w("Wedged", "Process cleanup failed (${it.javaClass.simpleName})") }
        }
    }
}
