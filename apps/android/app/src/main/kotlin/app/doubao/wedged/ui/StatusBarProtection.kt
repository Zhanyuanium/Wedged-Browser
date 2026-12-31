package app.doubao.wedged.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.core.view.WindowCompat
import app.doubao.wedged.core.WebViewHost
import app.doubao.wedged.core.WebViewLease

@Composable
internal fun StatusBarProtection(host: WebViewHost?, lease: WebViewLease?, stage: Stage) {
    val density = LocalDensity.current
    val height = WindowInsets.statusBars.getTop(density)
    if (height == 0) return

    val night = isSystemInDarkTheme()
    val orientation = LocalConfiguration.current.orientation
    // Keep an opaque document steady through relayout. A null background always
    // resolves against the current surface, even before WebView replies.
    val background = remember(host, lease) { mutableStateOf<Int?>(null) }
    DisposableEffect(background, night, orientation) {
        val observer = lease?.let { host?.observePageBackground(it) { argb -> background.value = argb } }
        onDispose { observer?.close() }
    }
    val surface = MaterialTheme.colorScheme.surface
    val color = background.value?.let { Color(it) } ?: surface
    val window = LocalActivity.current?.window ?: return
    val darkIcons = color.luminance() > 0.18f
    val bars = remember(window) { WindowCompat.getInsetsController(window, window.decorView) }
    DisposableEffect(bars, night) {
        onDispose { bars.isAppearanceLightStatusBars = !night }
    }
    // enableEdgeToEdge reapplies the system theme on configuration changes.
    SideEffect {
        if (bars.isAppearanceLightStatusBars != darkIcons) bars.isAppearanceLightStatusBars = darkIcons
    }

    val fade = remember(color) {
        Brush.verticalGradient(
            0f to color,
            0.5f to color,
            0.62f to color.copy(alpha = 0.9f),
            0.75f to color.copy(alpha = 0.50f),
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
