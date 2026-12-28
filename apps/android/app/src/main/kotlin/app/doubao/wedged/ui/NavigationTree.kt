package app.doubao.wedged.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*

@Composable
internal fun BrowserSession.NavigationTree(stage: Stage, selected: String, drawerVisible: Boolean) {
    val wide = stage.wide
    if (wide && collapsed) {
        FilledTonalIconButton({ collapsed = false },
            Modifier.statusBarsPadding().padding(start = 76.dp, top = 8.dp)) { Text("☰") }
        return
    }
    if (!wide && !drawerVisible) return
    val top = with(LocalDensity.current) { stage.stripTop.toDp() }
    val bottom = with(LocalDensity.current) { stage.bottom.toDp() }
    val spaces = model.spaces
    val position = spaces.indexOfFirst { it.id == selected }
    if (!wide) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = .28f * motion.drawerProgress * (if (panel == null) 1f - motion.backProgress else 1f)
        }.background(MaterialTheme.colorScheme.scrim).clickable { motion.settleDrawer(open = false) })
    }
    val width = if (wide) Modifier.width(304.dp) else Modifier.fillMaxWidth()
    Surface(width.fillMaxHeight().padding(top = if (wide) 0.dp else top).graphicsLayer {
        if (!wide) {
            val fraction = motion.drawerProgress * (if (panel == null) 1f - motion.backProgress else 1f)
            translationY = (1f - fraction) * size.height
            alpha = fraction
        }
    }, shape = RoundedCornerShape(if (wide) 0.dp else 32.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(Modifier.fillMaxSize().padding(top = if (wide) top else 0.dp, bottom = bottom).clipToBounds()) {
            for (i in -1..1) {
                val space = spaces.getOrNull(position + i) ?: continue
                key(space.id) {
                    Column(Modifier.fillMaxSize().graphicsLayer {
                        val progress = motion.progress
                        translationX = stage.spaces.offset(i,
                            if (motion.flight.value?.track == MotionTrack.Spaces) progress else 0f)
                    }.padding(horizontal = 12.dp)) {
                        SpaceTree(space, i == 0, wide)
                    }
                }
            }
            if (spaces.isEmpty()) Text("No spaces", Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun BrowserSession.TreeTools(wide: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton({ open() }, Modifier.weight(1f)) { Text("+ New tab") }
        if (wide) IconButton({ collapsed = true }) { Text("☰") }
        else TextButton({ motion.settleDrawer(open = false) }) { Text("Done") }
        IconButton({ panel = Panel.Menu }) { Text("⋮") }
    }
}

@Composable
private fun BrowserSession.SpaceTree(space: Space, current: Boolean, wide: Boolean) {
    val region = remember { SpaceZones() }
    DisposableEffect(region) {
        zones.spaces.add(region)
        onDispose { zones.spaces.remove(region) }
    }
    fun Modifier.zone(set: (Rect) -> Unit) = onGloballyPositioned {
        set(it.boundsInRoot())
    }
    val hero = if (wide) null else space.hero(model.activeTabId)
    val tree = space.treeTabs.filter { it.id != hero?.id }
    val pins = space.pinnedTabs.filter { it.id != hero?.id }
    SideEffect {
        if (pins.isEmpty()) region.pins = Rect.Zero
        if (tree.isEmpty()) region.list = Rect.Zero
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.height(64.dp),
            verticalAlignment = Alignment.CenterVertically) {
            // The shared default is a Windows private-use glyph absent from Android fonts.
            val glyph = space.iconGlyph.takeUnless { it.isBlank() || it.any { ch -> ch in '\uE000'..'\uF8FF' } }
            IconButton({ panel = Panel.Menu }) { Text(glyph ?: "●") }
            Text(space.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val index = model.spaces.indexOfFirst { it.id == space.id }
            for (step in listOf(-1, 1)) {
                val next = model.spaces.getOrNull(index + step)
                IconButton({ next?.let { perform { core.switchSpace(it.id) } } }, enabled = next != null) {
                    Text(if (step < 0) "‹" else "›", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
        if (pins.isNotEmpty()) {
            LazyRow(Modifier.height(64.dp).zone { region.pins = it },
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(pins, key = { it.id }) { tab ->
                    FilledTonalButton({ choose(tab.id) }, Modifier.widthIn(max = 120.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text(tab.title.ifBlank { tab.url }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        } else if (!wide) Spacer(Modifier.height(64.dp))
        // Keep every tree at the same offset when its Space becomes current.
        // Only the center uses the editor itself for the selected row.
        if (!wide) {
            Box(Modifier.fillMaxWidth().height(68.dp), contentAlignment = Alignment.Center) {
                if (!current && hero != null) {
                    Surface(Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(13.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(hero.title.ifBlank { hero.url }, Modifier.padding(14.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxWidth().zone { region.list = it }) {
                items(tree, key = { it.id }) { tab ->
                    val active = tab.id == model.activeTabId
                    val surface = if (active) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surfaceContainer
                    Surface({ choose(tab.id) }, shape = RoundedCornerShape(16.dp), color = surface) {
                        Row(Modifier.fillMaxWidth().padding(start = (12 + 12 * tab.depth.coerceIn(0, 6)).dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(tab.title.ifBlank { tab.url }, Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            IconButton({ perform { core.togglePinTab(tab.id) } }) { Text("☆") }
                            IconButton({ perform { core.closeTab(tab.id) } }) { Text("×") }
                        }
                    }
                }
            }
        }
        TreeTools(wide)
    }
}
