package app.doubao.wedged.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.serialization.Serializable

@Serializable
data class UiStrings(val locale: String, val strings: Map<String, String>)

// One Rust profile is shared by the browser, standalone activities and background services.
internal object Ui {
    var catalog by mutableStateOf(UiStrings("", emptyMap()))
    val locale get() = catalog.locale
    operator fun get(key: String) = catalog.strings[key].orEmpty()
    private val placeholder = Regex("[{]([a-zA-Z]+)[}]")
    fun format(key: String, vararg values: Pair<String, Any>): String =
        placeholder.replace(get(key)) { match ->
            values.firstOrNull { it.first == match.groupValues[1] }?.second?.toString() ?: match.value
        }
}

@Serializable
data class ChromeContext(
    val platform: String = "android",
    val wide: Boolean,
    val sidebarOpen: Boolean,
    val liftedOpen: Boolean,
    val sidebarCollapsible: Boolean,
    val hasTab: Boolean,
    val isPinned: Boolean,
    val hasUrl: Boolean,
    val canShare: Boolean,
    val canInstallPwa: Boolean,
    val canDevtools: Boolean,
    val directDist: Boolean,
    val hasExtensions: Boolean,
    val hasPwaApps: Boolean,
)

@Serializable
data class ChromeMenus(val pageMenu: List<MenuEntry>, val moreMenu: List<MenuEntry>)

@Serializable
data class MenuEntry(
    val id: String,
    val label: String,
    val enabled: Boolean,
    val visible: Boolean,
    val isSeparator: Boolean,
    val children: List<MenuEntry>,
)

@Serializable
data class SiteIcon(val ok: Boolean, val path: String?, val sourceUrl: String? = null, val width: Int, val height: Int)

@Serializable
data class ManifestIcon(val src: String, val sizes: String?, val type: String?, val purpose: String?)
