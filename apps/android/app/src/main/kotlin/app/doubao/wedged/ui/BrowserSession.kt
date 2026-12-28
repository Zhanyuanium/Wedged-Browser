package app.doubao.wedged.ui

import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.doubao.wedged.core.*
import app.doubao.wedged.motion.BrowserMotionController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal val Space.tabs get() = pinnedTabs + treeTabs
internal fun Space.hero(selected: String?): TabNode? = tabs.let { all ->
    all.firstOrNull { it.id == selected || it.isActive } ?: all.maxByOrNull { it.lastActiveUnixMs }
}
internal val BrowserViewModel.space get() = spaces.find { it.id == activeSpaceId }
internal val BrowserViewModel.tab get() = space?.tabs?.find { it.id == activeTabId }

internal enum class Panel(val label: String) {
    Menu("Wedged"), Settings("Settings"), Extensions("Extensions"), Projects("Local projects"),
    Apps("Web apps"), Shield("Privacy & shield"), Inspector("DevTools"), Popup("Extension"),
}

internal class BrowserSession(
    val services: PlatformServices,
    val profile: String,
    val motion: BrowserMotionController,
    val scope: CoroutineScope,
    modelState: State<BrowserViewModel>,
) {
    val model by modelState
    val core = services.core
    var lease by mutableStateOf<WebViewLease?>(null)
    var panel by mutableStateOf<Panel?>(null)
    var error by mutableStateOf<String?>(null)
    var collapsed by mutableStateOf(false)
    var focused by mutableStateOf(false)
    var query by mutableStateOf(TextFieldValue())
    var retry by mutableIntStateOf(0)
    var parentDismissed by mutableStateOf<Pair<WebViewLease, String>?>(null)
    var parentGrant: Pair<WebViewLease, AutoCloseable>? = null
    var popupTarget by mutableStateOf<WebViewLease?>(null)
    val zones = HitZones()

    fun report(e: Exception) {
        if (e is CancellationException) throw e
        error = e.message ?: e.javaClass.simpleName
    }

    fun perform(block: suspend () -> Unit) = scope.launch {
        try { block() } catch (e: Exception) { report(e) }
    }

    fun edit() {
        val url = if (focused) query.text else model.tab?.url.orEmpty().takeUnless { it == "about:blank" }.orEmpty()
        query = TextFieldValue(url, TextRange(0, url.length))
        focused = true
    }

    fun closePanel() {
        when (panel) {
            Panel.Inspector -> services.devTools?.close()
            Panel.Popup -> {
                popupTarget = null
                perform { services.extensions?.closePopup() }
            }
            else -> Unit
        }
        panel = null
    }

    fun current(): WebViewLease? = lease?.takeIf {
        it.owner.profile == profile && it.owner.id == model.activeTabId && services.webViewHost?.isCurrent(it) == true
    }

    fun back() {
        when {
            focused -> focused = false
            panel != null -> closePanel()
            motion.drawerProgress > 0f -> {
                motion.pull(motion.drawerProgress * (1f - motion.backProgress))
                motion.settleDrawer(open = false)
            }
            model.tab?.canGoBack == true -> navigate(Navigation.Back)
        }
    }

    fun navigate(action: Navigation) {
        val target = current() ?: return
        services.webViewHost?.navigate(target, action)
    }

    fun choose(id: String) {
        motion.settleDrawer(open = false)
        if (id != model.activeTabId) perform { core.activateTab(id) }
    }

    fun open(url: String = "about:blank") {
        val space = model.activeSpaceId
        perform {
            core.openTab(url, space, null, true, false)
            motion.settleDrawer(open = false)
            if (url == "about:blank") {
                query = TextFieldValue()
                focused = true
            }
        }
    }

    fun submit(item: OmniBarSuggestion) {
        focused = false
        when {
            item.tabId != null -> choose(item.tabId)
            item.kind == OmniBarSuggestionKind.Command -> error = "Unavailable command"
            item.kind == OmniBarSuggestionKind.LocalProject || model.tab?.isLocalProject == true ->
                open(item.urlOrAction)
            else -> {
                val target = current()
                if (target == null) open(item.urlOrAction)
                else services.webViewHost?.load(target, item.urlOrAction)
            }
        }
    }
}
