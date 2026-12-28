package app.doubao.wedged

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

class MainActivity : ComponentActivity() {
    private val app get() = application as WedgedApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            if (ready != null) BrowserScreen(ready, PROFILE)
            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                failure?.let { Text(it) } ?: CircularProgressIndicator()
            }
        }
    }

    override fun onStop() {
        app.checkpoint()
        super.onStop()
    }
}
