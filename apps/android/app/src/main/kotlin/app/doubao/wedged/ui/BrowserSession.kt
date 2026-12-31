package app.doubao.wedged.ui

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.*
import app.doubao.wedged.motion.BrowserMotionController
import app.doubao.wedged.motion.NEW_TAB_SENTINEL_ID
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val SURFACE_EXHAUSTED_MESSAGE =
    "All browser surfaces are occupied by active/audible tabs or standalone apps. Close a panel or tab and retry."

private val EXTENSION_ID_PATTERN = Regex("[a-p]{32}")

internal fun isValidExtensionPackageId(id: String): Boolean = EXTENSION_ID_PATTERN.matches(id)

internal fun isStandardHttpsWebUrl(url: String): Boolean {
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (!parsed.isHttps) return false
    val host = parsed.host.lowercase()
    return host != "wedged.local" &&
        !host.endsWith(".wedged.local") &&
        host != "androidplatform.net" &&
        !host.endsWith(".androidplatform.net") &&
        !host.endsWith(".invalid")
}

internal fun isEligibleForRuffle(
    tab: TabNode?,
    extensions: List<InstalledExtensionInfo>,
): Boolean = tab != null &&
    !tab.isLocalProject &&
    isStandardHttpsWebUrl(tab.url) &&
    extensions.any { it.enabled && it.name.contains("Ruffle", ignoreCase = true) }

internal fun LocalProjectInfo.entryRelativePathOrDefault(defaultEntry: String = "index.html"): String {
    val encodedPath = entryUrl.toHttpUrlOrNull()?.encodedPath?.removePrefix("/").orEmpty()
    if (encodedPath.isBlank()) return defaultEntry
    return runCatching {
        encodedPath.split('/')
            .joinToString("/") { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8) }
            .ifBlank { defaultEntry }
    }.getOrDefault(defaultEntry)
}

internal suspend fun acquireTabWithFallback(
    acquire: suspend () -> WebViewLease?,
    hasPopup: () -> Boolean,
    closePopup: suspend () -> Unit,
    hasDevTools: () -> Boolean,
    closeDevTools: suspend () -> Unit,
    onExhausted: (String) -> Unit,
): WebViewLease? {
    acquire()?.let { return it }
    if (hasPopup()) {
        closePopup()
        acquire()?.let { return it }
    }
    if (hasDevTools()) {
        closeDevTools()
        acquire()?.let { return it }
    }
    onExhausted(SURFACE_EXHAUSTED_MESSAGE)
    return null
}

/**
 * Doc 07 §2.3: An active pinned tab sits at the head of the swipe sequence; other pinned tabs
 * stay out of it. Swiping past the last tab reveals and creates a new tab ([NEW_TAB_SENTINEL_ID]).
 */
internal fun buildTabSwipeSequence(space: Space?, activeTabId: String?): List<String> {
    if (space == null) return emptyList()
    val activePinned = activeTabId?.let { id -> space.pinnedTabs.firstOrNull { it.id == id } }
    val realIds = buildList {
        if (activePinned != null) add(activePinned.id)
        space.treeTabs.forEach { add(it.id) }
    }
    return if (realIds.isEmpty()) emptyList() else realIds + NEW_TAB_SENTINEL_ID
}

internal fun buildSpaceSwipeSequence(spaces: List<Space>): List<String> =
    spaces.map { it.id }

/**
 * Ensures `address_bar.style` and `address_bar.position` appear in the Settings descriptor list
 * even when running against a pre-merge `libwedged_ffi.so` whose `getSettings()` only lists 6 keys,
 * without duplicating them once Rust core emits them directly.
 */
internal fun mergeAddressBarSettingDescriptors(
    fromCore: List<SettingDescriptor>,
    currentStyle: AddressBarStyle,
    currentPosition: AddressBarPosition,
): List<SettingDescriptor> {
    val hasStyle = fromCore.any { it.key == ADDRESS_BAR_STYLE_KEY }
    val hasPos = fromCore.any { it.key == ADDRESS_BAR_POSITION_KEY }
    if (hasStyle && hasPos) return fromCore
    val extras = buildList {
        if (!hasStyle) {
            add(
                SettingDescriptor(
                    key = ADDRESS_BAR_STYLE_KEY,
                    section = "Address Bar",
                    title = "Address bar style",
                    description = "Keep the address bar independent or integrate it into the active tab row.",
                    kind = SettingItemKind.Choice,
                    boolValue = false,
                    stringValue = currentStyle.wire,
                    choices = listOf(AddressBarStyle.Independent.wire, AddressBarStyle.Integrated.wire),
                ),
            )
        }
        if (!hasPos) {
            add(
                SettingDescriptor(
                    key = ADDRESS_BAR_POSITION_KEY,
                    section = "Address Bar",
                    title = "Address bar position",
                    description = "Dock the address bar at the bottom or top of the panel and viewport.",
                    kind = SettingItemKind.Choice,
                    boolValue = false,
                    stringValue = currentPosition.wire,
                    choices = listOf(AddressBarPosition.Bottom.wire, AddressBarPosition.Top.wire),
                ),
            )
        }
    }
    val insertAt = fromCore.indexOfLast { it.section == "Interface" }
        .let { if (it >= 0) it + 1 else fromCore.size }
    return fromCore.subList(0, insertAt) + extras + fromCore.subList(insertAt, fromCore.size)
}

internal data class ScopedGrant(
    val lease: WebViewLease,
    val registration: AutoCloseable,
    val projectId: String? = null,
)

internal val Space.tabs get() = pinnedTabs + treeTabs
internal fun Space.hero(selected: String?): TabNode? = tabs.let { all ->
    all.firstOrNull { it.id == selected || it.isActive } ?: all.maxByOrNull { it.lastActiveUnixMs }
}
internal val BrowserViewModel.space get() = spaces.find { it.id == activeSpaceId }
internal val BrowserViewModel.tab get() = space?.let { current ->
    current.pinnedTabs.find { it.id == activeTabId } ?: current.treeTabs.find { it.id == activeTabId }
}

internal sealed interface FloatingMenu {
    val anchor: BoxRect
    data class More(override val anchor: BoxRect) : FloatingMenu
    data class Page(override val anchor: BoxRect, val fromMore: Boolean = false) : FloatingMenu
    data class BackHistory(override val anchor: BoxRect) : FloatingMenu
    data class TabContext(val tabId: String, override val anchor: BoxRect) : FloatingMenu
}

internal enum class Panel(val label: String) {
    Settings("设置"),
    Extensions("扩展"),
    Downloads("下载内容"),
    Apps("Web 应用"),
    Shield("内容拦截"),
    History("历史记录"),
    Inspector("开发者工具"),
    Popup("扩展窗口"),
}

private val SPACE_PRESETS = listOf(
    Triple("工作", "💼", "#2F8F5B"),
    Triple("研究", "🔬", "#C2712E"),
    Triple("阅读", "📖", "#8A5CC7"),
    Triple("灵感", "✨", "#1F8A9E"),
    Triple("生活", "🌿", "#C9487A"),
)

internal class BrowserSession(
    val services: PlatformServices,
    val profile: String,
    val motion: BrowserMotionController,
    val scope: CoroutineScope,
    modelState: State<BrowserViewModel>,
    val documents: AndroidLocalDocuments? = null,
) {
    val model by modelState
    val core = services.core
    var lease by mutableStateOf<WebViewLease?>(null)
    var panel by mutableStateOf<Panel?>(null)
    var floatingMenu by mutableStateOf<FloatingMenu?>(null)
    var error by mutableStateOf<String?>(null)
    var infoBanner by mutableStateOf<String?>(null)
    var collapsed by mutableStateOf(false)
    var focused by mutableStateOf(false)
    var query by mutableStateOf(TextFieldValue())
    var retry by mutableIntStateOf(0)

    // Core-backed Doc 07 preferences
    var addressBarStyle by mutableStateOf(AddressBarStyle.Independent)
    var addressBarPosition by mutableStateOf(AddressBarPosition.Bottom)
    var sidebarCollapsible by mutableStateOf(true)
    private var prefsMirror: SharedPreferences? = null

    // Integrated-mode docked active row bounds in root coordinates
    var mergedRowBounds by mutableStateOf<(() -> BoxRect?)?>(null)

    // Find in Page bar state
    var findVisible by mutableStateOf(false)
    var findQuery by mutableStateOf("")
    var findActiveOrdinal by mutableIntStateOf(0)
    var findTotalCount by mutableIntStateOf(0)

    var parentDismissed by mutableStateOf<Pair<WebViewLease, String>?>(null)
    private val parentGrants = mutableMapOf<WebViewLease, ScopedGrant>()
    private val externalGrants = mutableMapOf<WebViewLease, AutoCloseable>()
    var popupTarget by mutableStateOf<WebViewLease?>(null)
    val zones = HitZones()

    fun attachPreferencesMirror(prefs: SharedPreferences) {
        if (prefsMirror === prefs) return
        prefsMirror = prefs
        prefs.getString(ADDRESS_BAR_STYLE_KEY, null)?.let {
            addressBarStyle = AddressBarStyle.fromWire(it)
        }
        prefs.getString(ADDRESS_BAR_POSITION_KEY, null)?.let {
            addressBarPosition = AddressBarPosition.fromWire(it)
        }
    }

    suspend fun refreshSettingsFromCore() {
        val list = core.getSettings()
        applySettingsSnapshot(list)
    }

    fun applySettingsSnapshot(list: List<SettingDescriptor>) {
        list.firstOrNull { it.key == ADDRESS_BAR_STYLE_KEY }?.let {
            val parsed = AddressBarStyle.fromWire(it.stringValue)
            addressBarStyle = parsed
            prefsMirror?.edit()?.putString(ADDRESS_BAR_STYLE_KEY, parsed.wire)?.apply()
        }
        list.firstOrNull { it.key == ADDRESS_BAR_POSITION_KEY }?.let {
            val parsed = AddressBarPosition.fromWire(it.stringValue)
            addressBarPosition = parsed
            prefsMirror?.edit()?.putString(ADDRESS_BAR_POSITION_KEY, parsed.wire)?.apply()
        }
        list.firstOrNull { it.key == "ux.sidebarCollapsible" }?.let {
            sidebarCollapsible = it.boolValue
            if (!sidebarCollapsible && collapsed) collapsed = false
        }
    }

    fun updateCoreSetting(key: String, value: String, onUpdated: ((List<SettingDescriptor>) -> Unit)? = null) {
        when (key) {
            ADDRESS_BAR_STYLE_KEY -> {
                val parsed = AddressBarStyle.fromWire(value)
                addressBarStyle = parsed
                prefsMirror?.edit()?.putString(ADDRESS_BAR_STYLE_KEY, parsed.wire)?.apply()
            }
            ADDRESS_BAR_POSITION_KEY -> {
                val parsed = AddressBarPosition.fromWire(value)
                addressBarPosition = parsed
                prefsMirror?.edit()?.putString(ADDRESS_BAR_POSITION_KEY, parsed.wire)?.apply()
            }
            "ux.sidebarCollapsible" -> {
                sidebarCollapsible = value == "true"
                if (!sidebarCollapsible && collapsed) collapsed = false
            }
        }
        perform {
            core.updateSetting(key, value)
            val refreshed = core.getSettings()
            applySettingsSnapshot(refreshed)
            onUpdated?.invoke(refreshed)
        }
    }

    fun createNextSpace() {
        val count = model.spaces.size
        val (baseName, glyph, hex) = SPACE_PRESETS[count % SPACE_PRESETS.size]
        val existingNames = model.spaces.mapTo(HashSet()) { it.name }
        val uniqueName = if (baseName !in existingNames) baseName else "$baseName ${count + 1}"
        perform {
            val updated = core.createSpace(uniqueName, glyph, hex)
            val newest = updated.spaces.lastOrNull()
            if (newest != null && updated.activeSpaceId != newest.id) {
                core.switchSpace(newest.id)
            }
        }
    }

    fun toggleTabPanel(wide: Boolean) {
        floatingMenu = null
        focused = false
        motion.restoreMinimized()
        if (wide) {
            if (!collapsed && !sidebarCollapsible) return
            collapsed = !collapsed
        } else {
            motion.settleDrawer(open = motion.drawerProgress < 0.5f)
        }
    }

    fun openFindInPage() {
        floatingMenu = null
        closePanel()
        focused = false
        findVisible = true
        findQuery = ""
        findActiveOrdinal = 0
        findTotalCount = 0
    }

    fun closeFindInPage() {
        if (!findVisible) return
        findVisible = false
        findQuery = ""
        findActiveOrdinal = 0
        findTotalCount = 0
        current()?.let { services.webViewHost?.clearFindInPage(it) }
    }

    fun updateFindQuery(next: String) {
        findQuery = next
        val target = current() ?: return
        services.webViewHost?.findInPage(target, next) { active, count ->
            findActiveOrdinal = active
            findTotalCount = count
        }
    }

    private fun AutoCloseable.closeQuietly() {
        try { close() } catch (_: Exception) {}
    }

    fun replaceParentGrant(target: WebViewLease, registration: AutoCloseable, projectId: String? = null) {
        releaseExternalGrant(target)
        parentGrants.put(target, ScopedGrant(target, registration, projectId))?.registration?.closeQuietly()
    }

    fun releaseParentGrant(target: WebViewLease) {
        parentGrants.remove(target)?.registration?.closeQuietly()
    }

    fun replaceExternalGrant(target: WebViewLease, registration: AutoCloseable) {
        externalGrants.put(target, registration)?.closeQuietly()
    }

    fun releaseExternalGrant(target: WebViewLease) {
        externalGrants.remove(target)?.closeQuietly()
    }

    fun clearRevokedGrants(revokedIds: Set<String>): Set<WebViewLease> {
        if (revokedIds.isEmpty()) return emptySet()
        val affected = mutableSetOf<WebViewLease>()
        val iterator = parentGrants.entries.iterator()
        while (iterator.hasNext()) {
            val (_, grant) = iterator.next()
            if (grant.projectId != null && grant.projectId in revokedIds) {
                iterator.remove()
                grant.registration.closeQuietly()
                if (parentDismissed?.first == grant.lease) parentDismissed = null
                affected += grant.lease
            }
        }
        return affected
    }

    fun releaseAllGrants(target: WebViewLease) {
        releaseExternalGrant(target)
        releaseParentGrant(target)
        if (parentDismissed?.first == target) parentDismissed = null
        services.localProjects?.folderPrompt?.value?.takeIf { it.lease == target }?.let {
            services.localProjects.dismissPrompt(it)
        }
    }

    suspend fun acquireTabSurface(host: WebViewHost, owner: SurfaceOwner): WebViewLease? =
        acquireTabWithFallback(
            acquire = { host.acquire(owner) },
            hasPopup = { panel == Panel.Popup || services.extensions?.popup?.value != null },
            closePopup = {
                if (panel == Panel.Popup) {
                    popupTarget = null
                    panel = null
                }
                services.extensions?.closePopup()
            },
            hasDevTools = { panel == Panel.Inspector || services.devTools?.frontend?.value != null },
            closeDevTools = {
                if (panel == Panel.Inspector) panel = null
                services.devTools?.close()
                yield()
            },
            onExhausted = { message -> report(IllegalStateException(message)) },
        )

    suspend fun openIncoming(request: OpenRequest) {
        focused = false
        floatingMenu = null
        if (panel != null) closePanel()
        motion.settleDrawer(open = false)
        val space = model.activeSpaceId
        when (request) {
            is OpenRequest.Web -> core.openTab(request.url, space, null, true, false)
            is DocumentSource -> {
                val store = checkNotNull(documents)
                val document = store.prepare(request)
                // Reserve a tab before publishing its route. No raw location or shared text enters the engine.
                val tab = core.openTab("about:blank", space, null, true, false)
                store.tabs[tab.id] = document
            }
        }
    }

    fun localDocument(tab: TabNode?): LocalDocument? {
        if (tab == null) return null
        val document = documents?.tabs?.get(tab.id)
        if (document != null && (tab.url == "about:blank" || document.matches(tab.url))) return document
        return LocalDocument.expired(tab.url)
    }

    fun localLabel(tab: TabNode?) = localDocument(tab)?.label

    fun localInput(input: String): Boolean =
        isLocalInput(input) || (input.isNotBlank() && input == localLabel(model.tab))

    fun submitLocal(input: String) {
        focused = false
        if (input == localLabel(model.tab)) {
            navigate(Navigation.Reload)
        } else {
            perform { openIncoming(DocumentSource.Location(input.trim())) }
        }
    }

    fun report(e: Exception) {
        if (e is CancellationException) throw e
        error = e.message ?: e.javaClass.simpleName
    }

    fun perform(block: suspend () -> Unit) = scope.launch {
        try { block() } catch (e: Exception) { report(e) }
    }

    fun edit() {
        floatingMenu = null
        motion.restoreMinimized()
        val url = if (focused) query.text else localLabel(model.tab)
            ?: model.tab?.url.orEmpty().takeUnless { it == "about:blank" }.orEmpty()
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
            floatingMenu != null -> {
                val page = floatingMenu as? FloatingMenu.Page
                floatingMenu = if (page?.fromMore == true) FloatingMenu.More(page.anchor) else null
            }
            focused -> focused = false
            findVisible -> closeFindInPage()
            panel != null -> closePanel()
            motion.lifted && motion.drawerProgress > 0f -> {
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
        floatingMenu = null
        motion.settleDrawer(open = false)
        if (id != model.activeTabId) perform { core.activateTab(id) }
    }

    fun open(url: String = "about:blank", focusEditorWhenBlank: Boolean = true) {
        floatingMenu = null
        val space = model.activeSpaceId
        perform {
            core.openTab(url, space, null, true, false)
            motion.settleDrawer(open = false)
            if (url == "about:blank" && focusEditorWhenBlank) {
                query = TextFieldValue()
                focused = true
            }
        }
    }

    fun submit(item: OmniBarSuggestion) {
        focused = false
        when {
            item.tabId != null -> choose(item.tabId)
            isLocalInput(item.urlOrAction) -> submitLocal(item.urlOrAction)
            item.kind == OmniBarSuggestionKind.Command -> error = "Unavailable command"
            item.kind == OmniBarSuggestionKind.LocalProject || model.tab?.isLocalProject == true ->
                open(item.urlOrAction)
            else -> {
                val target = current()
                if (target == null) open(item.urlOrAction)
                else {
                    services.localProjects?.folderPrompt?.value?.takeIf { it.lease == target }?.let {
                        services.localProjects.dismissPrompt(it)
                    }
                    services.webViewHost?.load(target, item.urlOrAction)
                }
            }
        }
    }
}
