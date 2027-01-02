package app.doubao.wedged.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BrowserSession.SettingsList() {
    val context = LocalContext.current
    val store = requireNotNull(skins)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform {
            val key = withContext(Dispatchers.IO) {
                try {
                    val source = requireNotNull(context.contentResolver.openInputStream(uri)).buffered().use {
                        val bytes = it.readNBytes(65537)
                        require(bytes.size <= 65536)
                        bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
                    }
                    store.install(source)
                } catch (_: Exception) {
                    DEFAULT_SKIN
                }
            }
            if (key == DEFAULT_SKIN) infoBanner = Ui["file.failed"]
            updateCoreSetting(SKIN_KEY, key)
        }
    }
    var firstSection = true
    for ((section, items) in settings.groupBy { it.section }) {
        Text(
            text = section,
            style = MaterialTheme.typography.titleSmallEmphasized,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 6.dp, top = if (firstSection) 2.dp else 10.dp, bottom = 2.dp),
        )
        firstSection = false
        val outer = (skin.corners.panel - 8).coerceAtLeast(skin.corners.small).dp
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items.forEachIndexed { i, item ->
                key(item.key) {
                    val isToggle = item.kind == SettingItemKind.Toggle && !item.isMemoryDelay
                    val interaction = remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val cardShape = rememberConnectedShape(
                        topOuter = i == 0,
                        bottomOuter = i == items.lastIndex,
                        pressed = pressed && isToggle,
                        outerRadius = outer,
                    )
                    val scale = rememberPressScale(pressed && isToggle)

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer { scaleX = scale; scaleY = scale }
                            .clip(cardShape)
                            .then(
                                if (isToggle) {
                                    Modifier.toggleable(
                                        value = item.boolValue,
                                        interactionSource = interaction,
                                        indication = LocalIndication.current,
                                        role = Role.Switch,
                                        onValueChange = { updateCoreSetting(item.key, it.toString()) },
                                    )
                                } else Modifier,
                            ),
                        shape = cardShape,
                        color = skin.components.card.color(),
                    ) {
                        SettingContent(item, store, save = { updateCoreSetting(item.key, it) }) {
                            picker.launch(arrayOf("application/json", "text/plain"))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingContent(item: SettingDescriptor, store: Skins, save: (String) -> Unit, importSkin: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (item.isMemoryDelay) {
            MemoryDelay(item, save)
            return@Column
        }
        if (item.kind == SettingItemKind.Toggle) {
            Toggle(item.title, item.boolValue, onChange = null)
        } else {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
        }
        if (item.description.isNotBlank()) {
            Text(
                item.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        when (item.kind) {
            SettingItemKind.Choice -> {
                val isSkin = item.key == SKIN_KEY
                val options = item.choices.mapIndexed { index, id ->
                    id to item.choiceLabel(index)
                } + if (isSkin) store.installed.map { it.key to it.value.name } else emptyList()
                val value = if (isSkin) store.selectedId else item.stringValue
                Choices(options, value, save)
                if (isSkin) {
                    FilledTonalButton(
                        onClick = importSkin,
                        shapes = ButtonDefaults.shapes(
                            shape = RoundedCornerShape(50),
                            pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
                        ),
                    ) {
                        Icon(WedgedIcons.Folder, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(Ui["common.import"])
                    }
                }
            }
            SettingItemKind.Text -> {
                var draft by remember(item.stringValue) { mutableStateOf(item.stringValue) }
                TextField(
                    draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = skin.components.field.color(),
                        unfocusedContainerColor = skin.components.field.color(),
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                )
                if (draft != item.stringValue) SkinButton({ save(draft) }) { Text(Ui["common.save"]) }
            }
            SettingItemKind.Action -> SkinButton({ save(item.stringValue) }) { Text(item.title) }
            else -> Unit
        }
    }
}

internal val SettingDescriptor.isMemoryDelay: Boolean
    get() = kind == SettingItemKind.Choice && choices.size >= 2 &&
        (key == "memory.suspendAfterSeconds" || key == "memory.disposeAfterSeconds")

internal fun SettingDescriptor.choiceLabel(index: Int) = choiceLabels.getOrNull(index) ?: choices[index]

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MemoryDelay(item: SettingDescriptor, save: (String) -> Unit) {
    // Rust durations are non-linear. Slider positions are indices, including both endpoints.
    val options = item.choices
    val state = remember(options, item.stringValue) {
        val initial = options.indexOf(item.stringValue).coerceAtLeast(0)
        SliderState(initial.toFloat(), options.size - 2, 0f..options.lastIndex.toFloat())
    }
    val index = state.value.roundToInt()
    val label = item.choiceLabel(index)
    val accent = skin.components.slider.color()
    val onAccent = contentColorFor(accent)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Surface(shape = RoundedCornerShape(50), color = accent, contentColor = onAccent) {
            Text(
                label,
                Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelLargeEmphasized,
            )
        }
    }
    Text(item.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Slider(
        state = state,
        onValueChange = { state.value = it },
        onValueChangeFinished = {
            val selected = options[state.value.roundToInt()]
            if (selected != item.stringValue) save(selected)
        },
        colors = SliderDefaults.colors(
            thumbColor = accent, activeTrackColor = accent, activeTickColor = onAccent,
            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            inactiveTickColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = item.title
            stateDescription = label
        },
    )
    Row(Modifier.fillMaxWidth()) {
        options.indices.forEach { tick ->
            Text(
                item.choiceLabel(tick), Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (tick == index) FontWeight.Bold else FontWeight.Normal,
                color = if (tick == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = when (tick) {
                    0 -> TextAlign.Start
                    options.lastIndex -> TextAlign.End
                    else -> TextAlign.Center
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Choices(options: List<Pair<String, String>>, value: String, save: (String) -> Unit) {
    val selectedColor = skin.components.choice.color()
    val outer = skin.corners.row.dp
    val joint = skin.corners.joint.dp
    val pressedShape = RoundedCornerShape(skin.corners.pressed.dp)
    val checkedShape = RoundedCornerShape(50)

    val useVerticalStack = options.any { it.second.length > 10 }
    if (useVerticalStack) {
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            options.forEachIndexed { idx, (id, name) ->
                val isFirst = idx == 0
                val isLast = idx == options.lastIndex
                val checked = id == value
                val restShape = when {
                    isFirst && isLast -> RoundedCornerShape(outer)
                    isFirst -> RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = joint, bottomEnd = joint)
                    isLast -> RoundedCornerShape(topStart = joint, topEnd = joint, bottomStart = outer, bottomEnd = outer)
                    else -> RoundedCornerShape(joint)
                }
                ToggleButton(
                    checked = checked,
                    onCheckedChange = { if (it) save(id) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ToggleButtonDefaults.colors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        checkedContainerColor = selectedColor,
                        checkedContentColor = contentColorFor(selectedColor),
                    ),
                    shapes = ToggleButtonShapes(
                        shape = restShape,
                        pressedShape = pressedShape,
                        checkedShape = checkedShape,
                    ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (checked) {
                            Icon(WedgedIcons.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        return
    }

    // Connected horizontal M3 Expressive button group for concise labels (2.dp inner seams -> 50% capsule when selected).
    val perRow = if (options.size <= 3) options.size.coerceAtLeast(1) else 2
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.chunked(perRow).forEach { rowOptions ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                rowOptions.forEachIndexed { idx, (id, name) ->
                    val isFirst = idx == 0
                    val isLast = idx == rowOptions.lastIndex
                    val restShape = when {
                        isFirst && isLast -> RoundedCornerShape(outer)
                        isFirst -> RoundedCornerShape(topStart = outer, bottomStart = outer, topEnd = joint, bottomEnd = joint)
                        isLast -> RoundedCornerShape(topStart = joint, bottomStart = joint, topEnd = outer, bottomEnd = outer)
                        else -> RoundedCornerShape(joint)
                    }
                    ToggleButton(
                        checked = id == value,
                        onCheckedChange = { if (it) save(id) },
                        modifier = Modifier.weight(1f),
                        colors = ToggleButtonDefaults.colors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            checkedContainerColor = selectedColor,
                            checkedContentColor = contentColorFor(selectedColor),
                        ),
                        shapes = ToggleButtonShapes(
                            shape = restShape,
                            pressedShape = pressedShape,
                            checkedShape = checkedShape,
                        ),
                    ) {
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
