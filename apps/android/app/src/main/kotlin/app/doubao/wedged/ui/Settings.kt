package app.doubao.wedged.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.doubao.wedged.core.*
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    for ((section, items) in settings.groupBy { it.section }) {
        Text(section, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items.forEachIndexed { i, item ->
                key(item.key) {
                    val joint = skin.corners.joint.dp
                    val outer = (skin.corners.panel - 8).dp
                    val top = if (i == 0) outer else joint
                    val bottom = if (i == items.lastIndex) outer else joint
                    Surface(
                        shape = RoundedCornerShape(top, top, bottom, bottom),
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

@Composable
private fun SettingContent(item: SettingDescriptor, store: Skins, save: (String) -> Unit, importSkin: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (item.isMemoryDelay) {
            MemoryDelay(item, save)
            return@Column
        }
        if (item.kind == SettingItemKind.Toggle) {
            Toggle(item.title, item.boolValue) { save(it.toString()) }
        } else {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
        }
        if (item.description.isNotBlank()) {
            Text(item.description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        when (item.kind) {
            SettingItemKind.Choice -> {
                val isSkin = item.key == SKIN_KEY
                val options = item.choices.mapIndexed { index, id ->
                    id to item.choiceLabel(index)
                } + if (isSkin) store.installed.map { it.key to it.value.name } else emptyList()
                val value = if (isSkin) store.selectedId else item.stringValue
                Choices(options, value, save)
                if (isSkin) TextButton(onClick = importSkin) { Text(Ui["common.import"]) }
            }
            SettingItemKind.Text -> {
                var draft by remember(item.stringValue) { mutableStateOf(item.stringValue) }
                TextField(
                    draft, { draft = it }, Modifier.fillMaxWidth(), singleLine = true,
                    shape = MaterialTheme.shapes.small,
                    colors = TextFieldDefaults.colors(unfocusedContainerColor = skin.components.field.color()),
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
        Surface(shape = MaterialTheme.shapes.small, color = accent, contentColor = onAccent) {
            Text(label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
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

@Composable
private fun Choices(options: List<Pair<String, String>>, value: String, save: (String) -> Unit) {
    val selectedColor = skin.components.choice.color()
    FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((id, name) in options) {
            ToggleButton(
                checked = id == value,
                onCheckedChange = { if (it) save(id) },
                colors = ToggleButtonDefaults.colors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    checkedContainerColor = selectedColor,
                    checkedContentColor = contentColorFor(selectedColor),
                ),
                shapes = ToggleButtonShapes(
                    shape = MaterialTheme.shapes.small,
                    pressedShape = RoundedCornerShape(skin.corners.pressed.dp),
                    checkedShape = RoundedCornerShape(50),
                ),
            ) { Text(name) }
        }
    }
}
