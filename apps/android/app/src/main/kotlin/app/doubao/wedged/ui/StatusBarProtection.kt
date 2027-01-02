package app.doubao.wedged.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity

// enableEdgeToEdge owns icon contrast. Only draw a scrim, never record the live WebView.
internal fun protectionAlpha(depth: Float): Float {
    val t = depth.coerceIn(0f, 1f)
    return .78f * (1f - t * t * (3f - 2f * t))
}

@Composable
internal fun StatusBarProtection(stage: Stage) {
    val density = LocalDensity.current
    val height = WindowInsets.statusBars.getTop(density)
    if (height == 0) return
    val tone = MaterialTheme.colorScheme.surface
    val fade = remember(tone) {
        Brush.verticalGradient(*Array(17) { i ->
            val t = i / 16f
            t to tone.copy(alpha = protectionAlpha(t))
        })
    }
    Box(Modifier.fillMaxWidth()
        .absolutePadding(left = with(density) { stage.sidebar.toDp() })
        .height(with(density) { (height * 2.35f).toDp() })
        .background(fade))
}
