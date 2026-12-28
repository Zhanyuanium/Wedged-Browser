package app.doubao.wedged

import android.app.Application
import android.os.SystemClock
import android.util.Log
import app.doubao.wedged.core.PlatformServices
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.extensions.AndroidExtensionHost
import app.doubao.wedged.ffi.EngineCoreService
import app.doubao.wedged.ffi.RustWedgedEngineClient
import app.doubao.wedged.localfiles.SafLocalProjectService
import app.doubao.wedged.pwa.AndroidPwaService
import app.doubao.wedged.webview.AndroidWebViewHost
import kotlinx.coroutines.*

internal const val PROFILE = "Wedged"

class WedgedApplication : Application() {
    private val process = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // A launcher task and a shortcut can race on cold start. Share one open and one pool.
    private val graph = process.async(start = CoroutineStart.LAZY) {
        val core = withContext(Dispatchers.IO) {
            EngineCoreService.open(RustWedgedEngineClient, filesDir.resolve("wedged.sqlite").absolutePath)
        }
        try {
            Log.i("Wedged", "Opened Rust core ${core.coreVersion()}")
            val host = AndroidWebViewHost.getInstance(this@WedgedApplication) { profile ->
                require(profile == PROFILE)
                core
            }
            PlatformServices(
                core = core,
                webViewHost = host,
                extensions = AndroidExtensionHost(this@WedgedApplication, core, host, PROFILE),
                localProjects = SafLocalProjectService(this@WedgedApplication, core, host, PROFILE),
                pwa = AndroidPwaService(this@WedgedApplication, core, PROFILE),
            )
        } catch (failure: Throwable) {
            core.close()
            throw failure
        }
    }

    internal suspend fun services() = graph.await()

    internal fun checkpoint() {
        if (!graph.isCompleted || graph.isCancelled) return
        val deadline = SystemClock.uptimeMillis() + WebViewHost.BACKGROUND_BUDGET_MS
        process.launch { graph.await().webViewHost?.checkpoint(deadline) }
    }
}
