package app.doubao.wedged.ui

import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import kotlinx.coroutines.delay

/**
 * Clips the capsule at its animated visual bounds inside a stable measurement box so 120 Hz
 * pull-up and anchor springs run purely in the RenderNode layer phase without remeasuring layout.
 */
private data class CenteredRoundedShape(
    val widthPx: Float,
    val heightPx: Float,
    val cornerPx: Float,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val w = widthPx.coerceIn(1f, size.width.coerceAtLeast(1f))
        val h = heightPx.coerceIn(1f, size.height.coerceAtLeast(1f))
        val left = (size.width - w) / 2f
        val top = (size.height - h) / 2f
        val radius = cornerPx.coerceIn(0f, minOf(w, h) / 2f)
        return Outline.Rounded(RoundRect(left, top, left + w, top + h, CornerRadius(radius, radius)))
    }
}

@Composable
internal fun BrowserSession.AddressBar(stage: Stage, center: String?, backdrop: GraphicsLayer) {
    val scheme = MaterialTheme.motionScheme
    val spatial = scheme.defaultSpatialSpec<Float>()
    val anchor by motion.anchor.collectAsState()
    val destination = stage.anchor(anchor)
    val x by animateFloatAsState(destination.x, spatial)
    val y by animateFloatAsState(destination.y, spatial)
    val width by animateFloatAsState(destination.width, spatial)
    val height by animateFloatAsState(destination.height, spatial)
    val editing by animateFloatAsState(if (focused) 1f else 0f, scheme.fastEffectsSpec())
    val side by animateFloatAsState(if (stage.wide) 1f else -1f, spatial)
    val density = LocalDensity.current
    val suggestionWidth by animateDpAsState(
        targetValue = with(density) { destination.width.toDp() },
        animationSpec = scheme.defaultSpatialSpec(),
    )
    val ime = WindowInsets.ime
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val space = motion.center?.takeIf { it.first == MotionTrack.Spaces && !stage.wide }?.let { selection ->
        model.spaces.find { it.id == selection.second }
    } ?: model.space
    val tabs = remember(space) { space?.tabs.orEmpty() }
    val index = tabs.indexOfFirst { it.id == center }
    val narrow = !stage.wide
    val compact = stage.wide && collapsed && !focused
    val row by remember { derivedStateOf { motion.drawerProgress > .95f } }
    val blur = remember(density) {
        val radius = 18f * density.density
        RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP).asComposeRenderEffect()
    }
    fun pull() = if (narrow && !focused) {
        motion.drawerProgress * (if (panel == null) 1f - motion.backProgress else 1f)
    } else 0f
    fun barWidth() = width + (stage.width - 32 * stage.density - width) * pull()
    fun barHeight() = height - 6 * stage.density * pull()
    fun barY(): Float {
        val lift = if (narrow) (ime.getBottom(density) - stage.bottom).coerceAtLeast(0f) else 0f
        return y - lift * editing - pull() * stage.pullDistance
    }
    fun scale() = if (narrow) 1f - motion.shrink * .2f * (1f - editing) * (1f - pull()) else 1f
    fun barX(i: Int): Float {
        val shift = if (motion.flight.value?.track == MotionTrack.Spaces && narrow) {
            -motion.progress * stage.spaces.stride
        } else 0f
        return x + stage.tabs.offset(i, motion.tabProgress()) + shift
    }

    var suggestions by remember { mutableStateOf(emptyList<OmniBarSuggestion>()) }
    var resultFor by remember { mutableStateOf("") }
    fun dismissEditor() {
        focused = false
        manager.clearFocus()
        keyboard?.hide()
    }
    LaunchedEffect(focused) {
        if (focused) {
            focus.requestFocus()
            keyboard?.show()
        } else {
            manager.clearFocus()
            keyboard?.hide()
        }
    }
    LaunchedEffect(focused, query.text, lease) {
        if (!focused) return@LaunchedEffect
        val input = query.text
        delay(65)
        try {
            val ranked = core.queryOmniBar(input, 8)
            if (focused && query.text == input) {
                suggestions = ranked
                resultFor = input
            }
        } catch (e: Exception) { report(e) }
    }
    fun go() {
        val input = query.text
        val target = current()
        if (input.isBlank()) {
            dismissEditor()
            return
        }
        perform {
            val options = if (resultFor == input) suggestions else core.queryOmniBar(input, 1)
            if (focused && query.text == input && target == current()) {
                options.firstOrNull()?.let {
                    manager.clearFocus()
                    keyboard?.hide()
                    submit(it)
                }
            }
        }
    }

    if (focused) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = .22f * editing * (1f - motion.backProgress) }
            .background(MaterialTheme.colorScheme.scrim).clickable { dismissEditor() })
    }

    if (suggestions.isNotEmpty() && (focused || editing > .01f)) {
        Surface(Modifier.requiredWidth(suggestionWidth).graphicsLayer {
            translationX = x - size.width / 2
            translationY = barY() - size.height / 2 + side * (size.height / 2 + height / 2 + 8.dp.toPx())
            alpha = (editing * kotlin.math.abs(side) * (1f - motion.backProgress)).coerceIn(0f, 1f)
            scaleY = .8f + .2f * alpha
            scaleX = .95f + .05f * alpha
            transformOrigin = TransformOrigin(.5f, if (side > 0f) 0f else 1f)
        }, shape = RoundedCornerShape(24.dp), tonalElevation = 6.dp) {
            LazyColumn(Modifier.heightIn(max = 280.dp)) {
                items(suggestions, key = { it.id }) { item ->
                    Column(Modifier.fillMaxWidth().clickable(enabled = focused && resultFor == query.text) {
                        manager.clearFocus()
                        keyboard?.hide()
                        submit(item)
                    }.padding(horizontal = 20.dp, vertical = 10.dp)) {
                        Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }

    // Discrete stable envelope per anchor: zero per-frame layout remeasurement during pull/spring.
    val boxWidthPx = if (narrow && !focused) {
        maxOf(destination.width, stage.width - 32f * stage.density)
    } else {
        destination.width
    }
    val boxHeightPx = destination.height
    val boxWidthDp = with(density) { boxWidthPx.toDp() }
    val boxHeightDp = with(density) { boxHeightPx.toDp() }

    for (i in -1..1) {
        val tab = if (row && i == 0) space?.hero(center) else tabs.getOrNull(index + i)
        if (i != 0 && (!narrow || tab == null || index < 0)) continue
        key(i) {
            DisposableEffect(zones) { onDispose { zones.pills[i + 1] = null } }
            Box(Modifier.requiredSize(boxWidthDp, boxHeightDp).graphicsLayer {
                val currentPull = pull()
                val targetW = barWidth()
                val targetH = barHeight()
                val factor = scale()
                val stretchX = (targetW / size.width.coerceAtLeast(1f)).coerceAtLeast(1f)
                val stretchY = (targetH / size.height.coerceAtLeast(1f)).coerceAtLeast(1f)
                translationX = barX(i) - size.width / 2f
                translationY = barY() - size.height / 2f
                scaleX = factor * stretchX
                scaleY = factor * stretchY
                val corner = (targetH / 2f - 12.dp.toPx() * currentPull).coerceAtLeast(0f)
                shape = CenteredRoundedShape(targetW, targetH, corner)
                clip = true
                shadowElevation = (8f - 6f * currentPull).dp.toPx()
                zones.pills[i + 1] = Pill(barX(i), barY(), targetW * factor, targetH * factor)
            }) {
                if (narrow) {
                    // Replay only the recorded web stage through a hardware blur. Text, controls
                    // and the live viewport itself stay sharp.
                    Box(Modifier.matchParentSize().graphicsLayer { renderEffect = blur }.drawBehind {
                        translate(size.width / 2 - barX(i), size.height / 2 - barY()) { drawLayer(backdrop) }
                    })
                }
                Box(Modifier.matchParentSize().background(
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (narrow) .83f else 1f)))
                if (i == 0) {
                    // The editor never changes identity, even while its resting label is visible.
                    BasicTextField(query, { query = it },
                        Modifier.align(Alignment.Center).fillMaxWidth()
                            .padding(start = 16.dp, end = if (focused && query.text.isNotEmpty()) 48.dp else 16.dp)
                            .graphicsLayer { alpha = editing }.focusRequester(focus),
                        enabled = focused, singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { go() }))
                    if (focused && query.text.isNotEmpty()) {
                        IconButton(
                            onClick = { query = TextFieldValue() },
                            modifier = Modifier.align(Alignment.CenterEnd).graphicsLayer {
                                alpha = editing
                                translationX = -((boxWidthPx - barWidth().coerceAtMost(boxWidthPx)) / 2f).coerceAtLeast(0f)
                            },
                        ) { Text("×") }
                    }
                }
                if (!focused || editing < .99f) {
                    Row(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - editing }
                        .clickable(enabled = !focused) {
                            if (row) motion.settleDrawer(open = false) else edit()
                        }, verticalAlignment = Alignment.CenterVertically) {
                        if (compact) {
                            Text("⌕", Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        } else {
                            TextButton({ panel = Panel.Shield }, Modifier.width(52.dp).graphicsLayer {
                                translationX = ((boxWidthPx - barWidth().coerceAtMost(boxWidthPx)) / 2f).coerceAtLeast(0f)
                            }, contentPadding = PaddingValues(0.dp)) { Text("◇ " + (tab?.blockedCount ?: 0)) }
                            Text(if (row) tab?.title.orEmpty().ifBlank { tab?.url.orEmpty() }
                                else tab?.url?.removePrefix("https://")?.takeUnless { it == "about:blank" } ?: "Search",
                                Modifier.weight(1f).padding(horizontal = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium)
                            Row(
                                Modifier.graphicsLayer {
                                    translationX = -((boxWidthPx - barWidth().coerceAtMost(boxWidthPx)) / 2f).coerceAtLeast(0f)
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (narrow) {
                                    Row(Modifier.graphicsLayer { alpha = 1f - motion.shrink * (1f - pull()) }) {
                                        IconButton({ motion.settleDrawer(open = !row) }) { Text(tabs.size.toString()) }
                                        IconButton({ open() }) { Text("+", style = MaterialTheme.typography.titleLarge) }
                                    }
                                }
                                IconButton({ panel = Panel.Menu }) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
                            }
                        }
                    }
                }
            }
        }
    }
}
