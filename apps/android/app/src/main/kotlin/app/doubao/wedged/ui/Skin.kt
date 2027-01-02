package app.doubao.wedged.ui

import android.content.Context
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val joint: Int = 4, val small: Int = 14, val row: Int = 22,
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
    val expressiveMotion: Boolean = true, val titleWeight: Int = 650,
    val addressWeight: Int = 500, val elevation: Int = 8, val dialogBlur: Int = 22,
    val floatingAlpha: Float = .82f, val panelAlpha: Float = .89f,
    val specularAlpha: Float = .24f, val pressScale: Float = .96f,
) {
    init {
        require(version == 1 && name.isNotBlank() && name.length <= 64)
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) && ".." !in id && !id.endsWith('.'))
        require((light == null) == (dark == null))
        require(
            titleWeight in 400..800 && addressWeight in 400..700 &&
                elevation in 0..16 && dialogBlur in 0..64 &&
                floatingAlpha in .5f..1f && panelAlpha in .5f..1f &&
                specularAlpha in 0f..0.8f && pressScale in .9f..1f,
        )
    }
}

internal val defaultSkin = Skin(1, DEFAULT_SKIN, DEFAULT_SKIN)
private val builtinSkins = listOf(defaultSkin, Skin(
    1, "hyper_style", "hyper_style",
    light = Palette("#1260EF", "#FFFFFF", "#DDEAFF", "#0844B5", "#EEF2F8", "#FFFFFF",
        "#F6F9FF", "#E1E7F2", "#141824", "#555E72"),
    dark = Palette("#8AB7FF", "#002E73", "#193868", "#B2CEFF", "#0C0E14", "#181B24",
        "#222734", "#2E3546", "#F3F5FC", "#AEB6C8"),
    corners = Corners(8, 14, 20, 28, 16),
    components = Components(button = Tone.Primary, choice = Tone.Primary, field = Tone.Highest),
    expressiveMotion = false, titleWeight = 700, addressWeight = 600, elevation = 6,
    dialogBlur = 34, floatingAlpha = .74f, panelAlpha = .83f, specularAlpha = .40f, pressScale = .98f,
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

/**
 * Expands the 5-step M3 Surface Container tonal ladder with distinct chroma and lightness separation
 * (matching prototype `.and .pn` 8% -> `.and .g` 16% -> `.and .col` 18% -> `.and .act` 26% progression)
 * so dynamic-color profiles never collapse `Tone.Base` and `Tone.Card` into a single flat gray.
 */
internal fun enhanceExpressiveTonalLadder(base: ColorScheme, dark: Boolean): ColorScheme {
    val seed = base.primary
    return if (!dark) {
        val brightCard = lerp(Color.White, seed, 0.018f)
        val panelBase = lerp(lerp(Color(0xFFF3F4F9), base.surfaceContainerLow, 0.72f), seed, 0.068f)
        val raisedCapsule = lerp(lerp(Color(0xFFECEEF6), base.surfaceContainerHigh, 0.70f), seed, 0.135f)
        val highestRail = lerp(lerp(Color(0xFFE4E7F2), base.surfaceContainerHighest, 0.68f), seed, 0.195f)
        val richSecondaryContainer = lerp(base.secondaryContainer, seed, 0.14f)
        base.copy(
            background = lerp(Color(0xFFF9FAFD), seed, 0.028f),
            surface = lerp(Color(0xFFF8F9FC), seed, 0.032f),
            surfaceContainerLowest = Color.White,
            surfaceContainerLow = panelBase,
            surfaceContainer = brightCard,
            surfaceContainerHigh = raisedCapsule,
            surfaceContainerHighest = highestRail,
            secondaryContainer = richSecondaryContainer,
            outlineVariant = lerp(highestRail, base.outline, 0.28f),
        )
    } else {
        val deepBase = lerp(lerp(Color(0xFF101218), base.surfaceContainerLow, 0.55f), seed, 0.052f)
        val distinctCard = lerp(lerp(Color(0xFF1B1F29), base.surfaceContainerHigh, 0.65f), seed, 0.085f)
        val raisedCapsule = lerp(lerp(Color(0xFF232836), base.surfaceContainerHighest, 0.72f), seed, 0.145f)
        val highestRail = lerp(lerp(Color(0xFF2C3244), base.surfaceContainerHighest, 0.85f), seed, 0.21f)
        val richSecondaryContainer = lerp(base.secondaryContainer, seed, 0.16f)
        base.copy(
            background = lerp(Color(0xFF0B0D12), seed, 0.03f),
            surface = lerp(Color(0xFF0E1016), seed, 0.035f),
            surfaceContainerLowest = lerp(Color(0xFF090B0F), seed, 0.02f),
            surfaceContainerLow = deepBase,
            surfaceContainer = distinctCard,
            surfaceContainerHigh = raisedCapsule,
            surfaceContainerHighest = highestRail,
            secondaryContainer = richSecondaryContainer,
            outlineVariant = lerp(highestRail, base.outline, 0.30f),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BrowserTheme(profile: Skin, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colors = remember(profile, dark, context) {
        val palette = if (dark) profile.dark else profile.light
        if (palette != null) {
            palette.applyTo(if (dark) darkColorScheme() else lightColorScheme())
        } else {
            val dynamic = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            enhanceExpressiveTonalLadder(dynamic, dark)
        }
    }
    val motion = remember(profile) {
        if (profile.expressiveMotion) MotionScheme.expressive() else MotionScheme.standard()
    }
    val shapes = remember(profile) {
        with(profile.corners) {
            Shapes(
                extraSmall = RoundedCornerShape(joint.dp),
                small = RoundedCornerShape(small.dp),
                medium = RoundedCornerShape((panel - 8).coerceAtLeast(small).dp),
                large = RoundedCornerShape(row.dp),
                extraLarge = RoundedCornerShape(panel.dp),
            )
        }
    }
    val typography = remember(profile) {
        val weight = FontWeight(profile.titleWeight)
        val emphWeight = FontWeight((profile.titleWeight + 100).coerceAtMost(800))
        val base = Typography()
        base.copy(
            titleLarge = base.titleLarge.copy(fontWeight = weight),
            titleMedium = base.titleMedium.copy(fontWeight = weight),
            labelLarge = base.labelLarge.copy(fontWeight = weight),
            titleLargeEmphasized = base.titleLargeEmphasized.copy(fontWeight = emphWeight),
            titleMediumEmphasized = base.titleMediumEmphasized.copy(fontWeight = emphWeight),
            titleSmallEmphasized = base.titleSmallEmphasized.copy(fontWeight = emphWeight),
            bodyLargeEmphasized = base.bodyLargeEmphasized.copy(fontWeight = FontWeight.SemiBold),
            bodyMediumEmphasized = base.bodyMediumEmphasized.copy(fontWeight = FontWeight.SemiBold),
            labelLargeEmphasized = base.labelLargeEmphasized.copy(fontWeight = emphWeight),
        )
    }
    CompositionLocalProvider(LocalSkin provides profile) {
        MaterialExpressiveTheme(
            colorScheme = colors,
            motionScheme = motion,
            shapes = shapes,
            typography = typography,
            content = content,
        )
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

@Composable
internal fun DialogBlur() {
    rememberDialogWindowBlur()
}

/**
 * Animates connected list / card group corners with fast spatial springs:
 * - Outer boundaries take [outerRadius]
 * - Adjacent inner seams take `skin.corners.joint`
 * - Selected items morph to full pill [selectedRadius]
 * - Pressed items morph to squircle `skin.corners.pressed`
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun rememberConnectedShape(
    topOuter: Boolean,
    bottomOuter: Boolean,
    selected: Boolean = false,
    pressed: Boolean = false,
    outerRadius: Dp = skin.corners.row.dp,
    selectedRadius: Dp = 26.dp,
): RoundedCornerShape {
    val corners = skin.corners
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Dp>()
    val targetTop = when {
        pressed -> corners.pressed.dp
        selected -> selectedRadius
        topOuter -> outerRadius
        else -> corners.joint.dp
    }
    val targetBottom = when {
        pressed -> corners.pressed.dp
        selected -> selectedRadius
        bottomOuter -> outerRadius
        else -> corners.joint.dp
    }
    val top by animateDpAsState(targetTop, spec, label = "connectedTopCorner")
    val bottom by animateDpAsState(targetBottom, spec, label = "connectedBottomCorner")
    return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun rememberPressScale(pressed: Boolean): Float {
    val spec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val scale by animateFloatAsState(if (pressed) skin.pressScale else 1f, spec, label = "pressScale")
    return scale
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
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
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = color,
            contentColor = contentColorFor(color),
        ),
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SkinIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(
            shape = CircleShape,
            pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
        ),
        content = content,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SkinTonalIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shapes = IconButtonDefaults.shapes(
            shape = CircleShape,
            pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
        ),
        content = content,
    )
}
