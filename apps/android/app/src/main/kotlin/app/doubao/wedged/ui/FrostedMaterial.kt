package app.doubao.wedged.ui

import android.animation.ValueAnimator
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider

private const val NOISE_TILE_PX = 64

private val sharedMicroNoiseBrush: ShaderBrush by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    val bitmap = ImageBitmap(NOISE_TILE_PX, NOISE_TILE_PX, ImageBitmapConfig.Argb8888)
    val canvas = Canvas(bitmap)
    val paint = Paint()
    // Deterministic interleaved gradient noise (Jimenez 2014) avoids clumping and tiles seamlessly.
    for (y in 0 until NOISE_TILE_PX) {
        for (x in 0 until NOISE_TILE_PX) {
            val magic = 0.06711056f * x + 0.00583715f * y
            val frac = (52.9829189f * (magic - kotlin.math.floor(magic)))
            val n = frac - kotlin.math.floor(frac)
            val lum = if (n >= 0.5f) 1f else 0f
            val strength = kotlin.math.abs(n - 0.5f) * 2f
            paint.color = Color(lum, lum, lum, strength)
            canvas.drawRect(x.toFloat(), y.toFloat(), x + 1f, y + 1f, paint)
        }
    }
    ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
}

/**
 * Zero-flicker 5-layer optical frosted tonal material for floating chrome over live hardware-accelerated WebViews.
 *
 * NEVER records or replays the live WebView into an offscreen GraphicsLayer (preventing Chromium
 * `ParentCompositorDrawConstraints` tile thrashing on `bing.com` / `github.com`), and uses
 * [Modifier.dropShadow] rather than `Surface(shadowElevation)` so shadows are strictly clipped outside
 * the translucent body instead of darkening its interior.
 */
internal fun Modifier.frostedSurface(
    shape: Shape,
    baseColor: Color,
    translucentAlpha: Float,
    elevation: Dp = 0.dp,
    visibilityAlpha: Float = 1f,
    specularAlpha: Float? = null,
    focusAccentColor: Color = Color.Unspecified,
    focusAccentWeight: Float = 0f,
): Modifier = composed {
    val currentSkin = skin
    val dark = isSystemInDarkTheme()
    val scheme = MaterialTheme.colorScheme
    val animationsEnabled = remember { ValueAnimator.areAnimatorsEnabled() }
    // Graceful fallback to solid tonal surface when animations/transparency are disabled or alpha == 1f.
    val effectiveAlpha = if (!animationsEnabled) 1f else translucentAlpha.coerceIn(0.5f, 1f)
    val translucency = ((1f - effectiveAlpha) / 0.35f).coerceIn(0f, 1f)
    val spec = (specularAlpha ?: currentSkin.specularAlpha).coerceIn(0f, 0.8f)

    val shadowTint = remember(scheme.scrim, scheme.primary, dark) {
        lerp(scheme.scrim, scheme.primary, if (dark) 0.08f else 0.16f)
    }
    val elevVis = visibilityAlpha.coerceIn(0f, 1f)
    // Avoid attaching outer dropShadow while an enclosing graphicsLayer modulates alpha (< 0.95f),
    // which otherwise causes HWUI's rectangular alpha layer bounds to clip rounded shadow corners.
    val shadowFactor = ((elevVis - 0.85f) / 0.15f).coerceIn(0f, 1f)
    val hasShadow = elevation > 0.25.dp && shadowFactor > 0.02f

    val shadowModifier = if (hasShadow) {
        Modifier
            .dropShadow(shape) {
                radius = (elevation * 2.15f).toPx()
                offset = Offset(0f, (elevation * 0.44f).toPx())
                color = shadowTint
                alpha = (if (dark) 0.44f else 0.15f) * shadowFactor
            }
            .dropShadow(shape) {
                radius = (elevation * 0.72f).toPx()
                offset = Offset(0f, 1.dp.toPx())
                color = shadowTint
                alpha = (if (dark) 0.22f else 0.07f) * shadowFactor
            }
    } else {
        Modifier
    }

    this
        .then(shadowModifier)
        .clip(shape)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val topAlpha = (effectiveAlpha + 0.03f * translucency).coerceIn(0.5f, 1f)
            val bottomAlpha = (effectiveAlpha - 0.03f * translucency).coerceIn(0.5f, 1f)
            val topColor = lerp(
                baseColor,
                if (dark) Color.White else Color.White,
                (if (dark) 0.055f else 0.22f) * (0.35f + 0.65f * translucency),
            ).copy(alpha = topAlpha)
            val bottomColor = lerp(
                baseColor,
                scheme.primary,
                (if (dark) 0.075f else 0.045f) * (0.4f + 0.6f * translucency),
            ).copy(alpha = bottomAlpha)
            val baseBrush = Brush.verticalGradient(listOf(topColor, bottomColor))

            val veilTopAlpha = (spec * (if (dark) 0.30f else 0.82f) * translucency).coerceIn(0f, 0.34f)
            val veilBrush = if (veilTopAlpha > 0.004f && size.height > 1f) {
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = veilTopAlpha),
                    0.50f to Color.White.copy(alpha = veilTopAlpha * 0.18f),
                    1f to Color.Transparent,
                )
            } else null

            val grainAlpha = if (translucency > 0.02f) {
                (if (dark) 0.032f else 0.022f) * translucency
            } else 0f

            val focusW = focusAccentWeight.coerceIn(0f, 1f)
            val baseRimTop = if (dark) {
                Color.White.copy(alpha = (spec * 0.95f).coerceIn(0.08f, 0.36f))
            } else {
                Color.White.copy(alpha = (spec * 2.5f).coerceIn(0.18f, 0.82f))
            }
            val baseRimMid = scheme.outlineVariant.copy(alpha = if (dark) 0.14f else 0.26f)
            val baseRimBottom = if (dark) {
                Color.Black.copy(alpha = 0.34f)
            } else {
                scheme.outline.copy(alpha = 0.16f)
            }
            val accentTarget = if (focusAccentColor != Color.Unspecified) focusAccentColor else scheme.primary
            val rimBrush = Brush.verticalGradient(
                0f to lerp(baseRimTop, accentTarget.copy(alpha = 0.68f), focusW),
                0.5f to lerp(baseRimMid, accentTarget.copy(alpha = 0.45f), focusW),
                1f to lerp(baseRimBottom, accentTarget.copy(alpha = 0.55f), focusW),
            )
            // Clipped by `.clip(shape)`: half of 1.7dp stroke lies strictly inside as a crisp 0.85dp inner rim.
            val rimStroke = Stroke(width = 1.7.dp.toPx())

            onDrawBehind {
                drawRect(brush = baseBrush)
                if (veilBrush != null) {
                    drawRect(brush = veilBrush)
                }
                if (grainAlpha > 0.001f) {
                    drawRect(brush = sharedMicroNoiseBrush, alpha = grainAlpha)
                }
                if (spec > 0.01f || focusW > 0.01f) {
                    drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
                }
            }
        }
}

/**
 * Applies SurfaceFlinger cross-window hardware backdrop blur (`FLAG_BLUR_BEHIND`) on separate
 * Android dialog windows without touching the underlying WebView's render pipeline, and gracefully
 * falls back when cross-window blur is disabled by battery saver or skin settings (`dialogBlur == 0`).
 *
 * Returns `true` while live cross-window hardware blur is active.
 */
@Composable
internal fun rememberDialogWindowBlur(
    clearDefaultDim: Boolean = false,
    disableWindowAnimations: Boolean = false,
): Boolean {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val radius = with(LocalDensity.current) { skin.dialogBlur.dp.roundToPx() }
    if (window == null) return false

    var blurActive by remember(window, radius) {
        mutableStateOf(radius > 0 && window.windowManager.isCrossWindowBlurEnabled)
    }

    SideEffect {
        if (clearDefaultDim) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        if (disableWindowAnimations) {
            window.setWindowAnimations(0)
        }
        if (radius > 0 && window.windowManager.isCrossWindowBlurEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = radius }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
    }

    DisposableEffect(window, radius) {
        if (radius <= 0) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            blurActive = false
            onDispose { }
        } else {
            val manager = window.windowManager
            val applyBlur = { enabled: Boolean ->
                blurActive = enabled
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    window.attributes = window.attributes.apply { blurBehindRadius = radius }
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                }
            }
            applyBlur(manager.isCrossWindowBlurEnabled)
            val listener = java.util.function.Consumer<Boolean>(applyBlur)
            manager.addCrossWindowBlurEnabledListener(listener)
            onDispose {
                manager.removeCrossWindowBlurEnabledListener(listener)
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                blurActive = false
            }
        }
    }
    return blurActive
}
