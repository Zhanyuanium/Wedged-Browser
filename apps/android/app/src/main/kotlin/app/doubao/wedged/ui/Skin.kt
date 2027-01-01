package app.doubao.wedged.ui

import android.content.Context
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.RowScope
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val SKIN_KEY = "ux.androidSkin"
internal const val DEFAULT_SKIN = "m3_expressive"

@Serializable
internal data class Palette(
    val primary: String, val onPrimary: String, val accent: String, val onAccent: String,
    val surface: String, val card: String, val raised: String, val highest: String,
    val text: String, val muted: String,
) {
    init {
        require(listOf(primary, onPrimary, accent, onAccent, surface, card, raised, highest, text, muted)
            .all { it.matches(Regex("#[0-9a-fA-F]{6}")) })
    }

    private fun String.color() = Color(0xff000000L or drop(1).toLong(16))
    fun applyTo(base: ColorScheme) = base.copy(
        primary = primary.color(), onPrimary = onPrimary.color(),
        secondary = primary.color(), onSecondary = onPrimary.color(),
        primaryContainer = accent.color(), onPrimaryContainer = onAccent.color(),
        secondaryContainer = accent.color(), onSecondaryContainer = onAccent.color(),
        background = surface.color(), onBackground = text.color(),
        surface = surface.color(), onSurface = text.color(), onSurfaceVariant = muted.color(),
        surfaceContainerLowest = card.color(), surfaceContainerLow = surface.color(),
        surfaceContainer = card.color(), surfaceContainerHigh = raised.color(),
        surfaceContainerHighest = highest.color(), surfaceVariant = highest.color(),
        surfaceTint = primary.color(), outline = muted.color(), outlineVariant = highest.color(),
    )
}

@Serializable
internal data class Corners(
    val joint: Int = 4, val small: Int = 12, val row: Int = 22,
    val panel: Int = 30, val pressed: Int = 10,
) {
    init { require(panel >= 8 && joint in 0..small && small <= row && row <= panel && panel <= 48 && pressed in 0..32) }
}

@Serializable
internal enum class Tone { Primary, Accent, Base, Card, Raised, Highest }

@Serializable
internal data class Components(
    val button: Tone = Tone.Accent,
    val switch: Tone = Tone.Primary,
    val choice: Tone = Tone.Accent,
    val menu: Tone = Tone.Raised,
    val dialog: Tone = Tone.Base,
    val row: Tone = Tone.Card,
    val field: Tone = Tone.Highest,
    val slider: Tone = Tone.Primary,
    val progress: Tone = Tone.Primary,
    val card: Tone = Tone.Card,
)

@Serializable
internal data class Skin(
    val version: Int, val id: String, val name: String,
    val light: Palette? = null, val dark: Palette? = null,
    val corners: Corners = Corners(), val components: Components = Components(),
    val expressiveMotion: Boolean = true, val titleWeight: Int = 600,
    val addressWeight: Int = 500, val elevation: Int = 6, val dialogBlur: Int = 0, val pressScale: Float = .96f,
) {
    init {
        require(version == 1 && name.isNotBlank() && name.length <= 64)
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) && ".." !in id && !id.endsWith('.'))
        require((light == null) == (dark == null))
        require(titleWeight in 400..800 && addressWeight in 400..700 && elevation in 0..16 && dialogBlur in 0..64 && pressScale in .9f..1f)
    }
}

internal val defaultSkin = Skin(1, DEFAULT_SKIN, DEFAULT_SKIN)
private val builtinSkins = listOf(defaultSkin, Skin(
    1, "hyper_style", "hyper_style",
    light = Palette("#1260EF", "#FFFFFF", "#DEEBFF", "#0948BC", "#F2F4F8", "#FFFFFF",
        "#FFFFFF", "#E6EBF2", "#161923", "#575F71"),
    dark = Palette("#8CB8FF", "#002F74", "#183765", "#ACCBFF", "#0C0D11", "#1C1E24",
        "#242731", "#303540", "#F4F5FC", "#B1B8C8"),
    corners = Corners(8, 14, 20, 28, 16),
    components = Components(button = Tone.Primary, choice = Tone.Primary, field = Tone.Card),
    expressiveMotion = false, titleWeight = 700, addressWeight = 600, elevation = 2, dialogBlur = 28, pressScale = .98f,
)).associateBy { it.id }

internal fun decodeSkin(json: String): Skin? = try {
    Json.decodeFromString(Skin.serializer(), json)
} catch (_: IllegalArgumentException) { null }

internal class Skins(context: Context) {
    private val prefs = context.getSharedPreferences("skins", Context.MODE_PRIVATE)
    var installed by mutableStateOf(emptyMap<String, Skin>())
        private set
    var selectedId by mutableStateOf(DEFAULT_SKIN)
        private set
    val active get() = builtinSkins[selectedId] ?: installed[selectedId] ?: defaultSkin

    fun load() {
        installed = prefs.all.mapNotNull { (key, value) ->
            val skin = decodeSkin(value as? String ?: return@mapNotNull null) ?: return@mapNotNull null
            if (key == "custom:" + skin.id) key to skin else null
        }.toMap()
    }

    fun install(source: String): String {
        val skin = decodeSkin(source) ?: return DEFAULT_SKIN
        val key = "custom:" + skin.id
        prefs.edit().putString(key, source).apply()
        installed = installed + (key to skin)
        return key
    }

    fun select(key: String) {
        selectedId = key.takeIf { it in builtinSkins || it in installed } ?: DEFAULT_SKIN
    }
}

internal val LocalSkin = staticCompositionLocalOf { defaultSkin }
internal val skin @Composable get() = LocalSkin.current

@Composable
internal fun Tone.color(): Color = with(MaterialTheme.colorScheme) {
    when (this@color) {
        Tone.Primary -> primary
        Tone.Accent -> secondaryContainer
        Tone.Base -> surfaceContainerLow
        Tone.Card -> surfaceContainer
        Tone.Raised -> surfaceContainerHigh
        Tone.Highest -> surfaceContainerHighest
    }
}

@Composable
internal fun BrowserTheme(profile: Skin, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = remember(profile, dark, context) {
        val palette = if (dark) profile.dark else profile.light
        palette?.applyTo(if (dark) darkColorScheme() else lightColorScheme())
            ?: if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    val motion = remember(profile) {
        if (profile.expressiveMotion) MotionScheme.expressive() else MotionScheme.standard()
    }
    val shapes = remember(profile) {
        with(profile.corners) {
            Shapes(RoundedCornerShape(joint.dp), RoundedCornerShape(small.dp),
                RoundedCornerShape((panel - 8).dp), RoundedCornerShape(row.dp), RoundedCornerShape(panel.dp))
        }
    }
    val typography = remember(profile) {
        val weight = FontWeight(profile.titleWeight)
        val base = Typography()
        base.copy(titleLarge = base.titleLarge.copy(fontWeight = weight),
            titleMedium = base.titleMedium.copy(fontWeight = weight), labelLarge = base.labelLarge.copy(fontWeight = weight))
    }
    CompositionLocalProvider(LocalSkin provides profile) {
        MaterialTheme(colorScheme = colors, motionScheme = motion, shapes = shapes, typography = typography, content = content)
    }
}

private val spacePresets = listOf("💼" to "#2F8F5B", "🔬" to "#C2712E", "📖" to "#8A5CC7",
    "✨" to "#1F8A9E", "🌿" to "#C9487A")
internal fun spacePreset(count: Int) = spacePresets[count % spacePresets.size]

internal val addressLineHeight = 20.sp

@Composable
internal fun addressTextStyle(insecure: Boolean) = MaterialTheme.typography.bodyMedium.copy(
    lineHeight = addressLineHeight, fontSize = 14.5.sp,
    fontWeight = if (insecure) FontWeight.SemiBold else FontWeight(skin.addressWeight),
    textMotion = TextMotion.Animated,
)

// Only a separate Android dialog window can blur behind itself. The tonal surface stays opaque.
@Composable
internal fun DialogBlur() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val radius = with(LocalDensity.current) { skin.dialogBlur.dp.roundToPx() }
    if (radius == 0) return
    DisposableEffect(window, radius) {
        val manager = window.windowManager
        val listener = java.util.function.Consumer<Boolean> { enabled ->
            if (enabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = radius }
            } else window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
        manager.addCrossWindowBlurEnabledListener(listener)
        onDispose {
            manager.removeCrossWindowBlurEnabledListener(listener)
            window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        }
    }
}

@Composable
internal fun SkinButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val color = skin.components.button.color()
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shapes = ButtonDefaults.shapes(
            shape = RoundedCornerShape(50),
            pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
        ),
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = color, contentColor = contentColorFor(color)),
        content = content,
    )
}
