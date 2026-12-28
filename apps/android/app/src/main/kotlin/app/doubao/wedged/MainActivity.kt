package app.doubao.wedged

import android.os.Bundle
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.doubao.wedged.core.PlatformServices

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val services = (application as WedgedApplication).services
        setContent {
            WedgedShell(services)
            // Leave root-to-home prediction to Android when there is no internal destination.
            val motion = services.motion
            if (motion != null && motion.canHandleBack.collectAsState().value) {
                DisposableEffect(motion) {
                    val callback = object : OnBackAnimationCallback {
                        override fun onBackStarted(backEvent: BackEvent) = motion.onBackProgress(0f)
                        override fun onBackProgressed(backEvent: BackEvent) = motion.onBackProgress(backEvent.progress)
                        override fun onBackCancelled() = motion.onBackCancelled()
                        override fun onBackInvoked() = motion.onBackInvoked()
                    }
                    onBackInvokedDispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback,
                    )
                    onDispose { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
                }
            }
        }
    }
}

@Composable
private fun WedgedShell(services: PlatformServices) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, motionScheme = MotionScheme.expressive()) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
                val model by services.core.viewModel.collectAsState()
                Text(
                    text = model.spaces.firstOrNull { it.id == model.activeSpaceId }?.name
                        ?: stringResource(R.string.app_name),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
