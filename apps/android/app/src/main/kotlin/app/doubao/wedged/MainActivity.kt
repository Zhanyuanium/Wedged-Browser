package app.doubao.wedged

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.doubao.wedged.core.PlatformServices
import app.doubao.wedged.devtools.AndroidDevToolsService
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.ui.BrowserScreen
import kotlinx.coroutines.CancellationException

internal fun isExternalHtmlViewIntent(action: String?, scheme: String?, mimeType: String?): Boolean {
    if (action != Intent.ACTION_VIEW) return false
    if (!scheme.equals("content", ignoreCase = true)) return false
    val baseMime = mimeType?.substringBefore(';')?.trim()
    return baseMime == null || baseMime.equals("text/html", ignoreCase = true)
}

internal fun extractExternalHtmlUri(intent: Intent?, resolvedMimeType: String? = intent?.type): Uri? {
    val data = intent?.data ?: return null
    return data.takeIf { isExternalHtmlViewIntent(intent.action, data.scheme, resolvedMimeType) }
}

class MainActivity : ComponentActivity() {
    private val app get() = application as WedgedApplication
    private var pendingExternalHtml by mutableStateOf<Uri?>(null)

    private fun handleIncomingIntent(incoming: Intent?) {
        val mime = incoming?.type
            ?: incoming?.data?.let { runCatching { contentResolver.getType(it) }.getOrNull() }
        extractExternalHtmlUri(incoming, mime)?.let { pendingExternalHtml = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIncomingIntent(intent)
        enableEdgeToEdge()
        setContent {
            var services by remember { mutableStateOf<PlatformServices?>(null) }
            var failure by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                try {
                    val shared = app.services()
                    val host = checkNotNull(shared.webViewHost)
                    services = shared.copy(
                        motion = BrowserMotionController(),
                        devTools = AndroidDevToolsService(this@MainActivity, shared.core, host, this@MainActivity, PROFILE),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Log.e("Wedged", "Startup failed", error)
                    failure = "Could not open Wedged (${error.javaClass.simpleName})"
                }
            }
            val ready = services
            if (ready != null) {
                BrowserScreen(
                    services = ready,
                    profile = PROFILE,
                    externalHtml = pendingExternalHtml,
                    onExternalHtmlConsumed = { pendingExternalHtml = null },
                )
            } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                failure?.let { Text(it) } ?: CircularProgressIndicator()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStop() {
        app.checkpoint()
        super.onStop()
    }
}
