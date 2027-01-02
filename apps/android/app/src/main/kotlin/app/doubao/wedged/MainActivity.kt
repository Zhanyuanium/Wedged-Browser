package app.doubao.wedged

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.doubao.wedged.core.PlatformServices
import app.doubao.wedged.core.Ui
import app.doubao.wedged.devtools.AndroidDevToolsService
import app.doubao.wedged.localfiles.*
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.ui.BrowserScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel

internal fun isExternalHtmlViewIntent(
    action: String?, scheme: String?, mimeType: String?, name: String = "",
) = action == Intent.ACTION_VIEW && isLocalScheme(scheme) && documentMime(name, listOfNotNull(mimeType)) != null

internal fun incomingOpen(
    action: String?,
    mime: String? = null,
    data: String? = null,
    stream: String? = null,
    clip: String? = null,
    text: String? = null,
): OpenRequest? {
    if (data != null) {
        val uri = data.trim()
        val name = uri.substringBefore('#').substringBefore('?').substringAfterLast('/')
        if (isExternalHtmlViewIntent(action, uri.substringBefore(':', ""), mime, name)) {
            return DocumentSource.Location(uri, mime)
        }
    }
    if (action != Intent.ACTION_SEND) return null
    for (uri in listOfNotNull(stream, clip)) {
        if (isLocalInput(uri)) return DocumentSource.Location(uri.trim(), mime)
        val link = sharedText(uri)
        if (link is OpenRequest.Web) return link
    }
    return text?.let(::sharedText)
}

class MainActivity : ComponentActivity() {
    private val app get() = application as WedgedApplication
    private val pending = Channel<OpenRequest>(Channel.UNLIMITED)

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        // Android attaches the sender's temporary read grants to this activity, including onNewIntent.
        val request = when (incoming.action) {
            Intent.ACTION_VIEW -> incomingOpen(incoming.action, incoming.type, data = incoming.dataString)
            Intent.ACTION_SEND -> runCatching {
                val clip = incoming.clipData
                incomingOpen(
                    incoming.action, incoming.type,
                    stream = incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.toString(),
                    clip = clip?.let { data ->
                        (0 until data.itemCount).firstNotNullOfOrNull { data.getItemAt(it).uri?.toString() }
                    },
                    text = incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                )
            }.getOrNull()
            else -> null
        }
        if (request != null) pending.trySend(request)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIncomingIntent(intent)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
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
                    failure = Ui["error.webView"].ifEmpty { error.javaClass.simpleName }
                }
            }
            val ready = services
            if (ready != null) {
                BrowserScreen(
                    services = ready,
                    profile = PROFILE,
                    documents = app.documents,
                    pending = pending,
                )
            } else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                @OptIn(ExperimentalMaterial3ExpressiveApi::class)
                if (failure != null) Text(failure!!) else ContainedLoadingIndicator()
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
