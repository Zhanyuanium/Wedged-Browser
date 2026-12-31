package app.doubao.wedged.ui

import android.graphics.Bitmap
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease

// Reuse the software preview produced at scroll settle. Never record the live
// Chromium display list or read pixels back from a hardware thumbnail.
private fun Bitmap.statusBackground(): Color? {
    if (config == Bitmap.Config.HARDWARE) return null
    // A median rejects isolated glyphs without washing out saturated backgrounds.
    val samples = List(31) { i -> Color(getPixel((2 * i + 1) * width / 62, height / 50)) }
    return samples.sortedBy { it.luminance() }[samples.size / 2].takeIf { it.alpha == 1f }
}

@Composable
internal fun StatusBarProtection(host: WebViewHost?, lease: WebViewLease?, stage: Stage) {
    val density = LocalDensity.current
    val height = WindowInsets.statusBars.getTop(density)
    if (height == 0) return

    val preview = lease?.let { host?.preview(it.owner) }
    val surface = MaterialTheme.colorScheme.surface
    val color = remember(preview) { preview?.statusBackground() } ?: surface
    val window = LocalActivity.current?.window ?: return
    val darkIcons = color.luminance() > 0.18f
    val bars = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    DisposableEffect(bars) {
        val previous = bars.isAppearanceLightStatusBars
        onDispose { bars.isAppearanceLightStatusBars = previous }
    }
    // enableEdgeToEdge reapplies the system theme on configuration changes.
    SideEffect {
        if (bars.isAppearanceLightStatusBars != darkIcons) bars.isAppearanceLightStatusBars = darkIcons
    }

    val fade = remember(color) {
        Brush.verticalGradient(
            0f to color.copy(alpha = 0.97f),
            0.45f to color.copy(alpha = 0.93f),
            0.58f to color.copy(alpha = 0.84f),
            0.74f to color.copy(alpha = 0.48f),
            0.9f to color.copy(alpha = 0.10f),
            1f to color.copy(alpha = 0f),
        )
    }
    // The clock and indicators share one appearance. Extend protection over
    // the clock too when a docked rail and the document have opposite tones.
    val start = if (darkIcons == (surface.luminance() > 0.18f)) stage.sidebar else 0f
    val extent = if (stage.lifted && stage.position == AddressBarPosition.Bottom) 1.35f else 1.18f
    Box(
        Modifier.fillMaxWidth()
            .absolutePadding(left = with(density) { start.toDp() })
            .height(with(density) { (height * extent).toDp() })
            .background(fade),
    )
}
