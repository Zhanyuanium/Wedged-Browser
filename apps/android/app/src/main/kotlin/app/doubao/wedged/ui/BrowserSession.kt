package app.doubao.wedged.ui

import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.*
import app.doubao.wedged.motion.BrowserMotionController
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
    val documents: AndroidLocalDocuments? = null,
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
    private val parentGrants = mutableMapOf<WebViewLease, ScopedGrant>()
    private val externalGrants = mutableMapOf<WebViewLease, AutoCloseable>()
    var popupTarget by mutableStateOf<WebViewLease?>(null)
    val zones = HitZones()

    fun replaceParentGrant(target: WebViewLease, registration: AutoCloseable, projectId: String? = null) {
        releaseExternalGrant(target)
        parentGrants.put(target, ScopedGrant(target, registration, projectId))?.let {
            runCatching { it.registration.close() }
        }
    }

    fun releaseParentGrant(target: WebViewLease) {
        parentGrants.remove(target)?.let { runCatching { it.registration.close() } }
    }

    fun replaceExternalGrant(target: WebViewLease, registration: AutoCloseable) {
        externalGrants.put(target, registration)?.let { runCatching { it.close() } }
    }

    fun releaseExternalGrant(target: WebViewLease) {
        externalGrants.remove(target)?.let { runCatching { it.close() } }
    }

    fun clearRevokedGrants(revokedIds: Set<String>): Set<WebViewLease> {
        if (revokedIds.isEmpty()) return emptySet()
        val affected = mutableSetOf<WebViewLease>()
        val iterator = parentGrants.entries.iterator()
        while (iterator.hasNext()) {
            val (_, grant) = iterator.next()
            if (grant.projectId != null && grant.projectId in revokedIds) {
                iterator.remove()
                runCatching { grant.registration.close() }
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
            isLocalInput(item.urlOrAction) -> submitLocal(item.urlOrAction)
            item.kind == OmniBarSuggestionKind.Command -> error = "Unavailable command"
            item.kind == OmniBarSuggestionKind.LocalProject || model.tab?.isLocalProject == true ->
                open(item.urlOrAction)
            else -> {
                val target = current()
                if (target == null) open(item.urlOrAction)
                else {
                    // Keep the tab-scoped route available to Back until the lease is released.
                    services.localProjects?.folderPrompt?.value?.takeIf { it.lease == target }?.let {
                        services.localProjects.dismissPrompt(it)
                    }
                    services.webViewHost?.load(target, item.urlOrAction)
                }
            }
        }
    }
}
