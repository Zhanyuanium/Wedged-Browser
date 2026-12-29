package app.doubao.wedged.extensions

import app.doubao.wedged.core.BrowserViewModel
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.TabNode
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun BrowserViewModel.extensionTabs() = spaces.flatMap { it.pinnedTabs + it.treeTabs }.distinctBy { it.id }

internal fun tabMatches(tab: JsonObject, query: JsonObject): Boolean {
    for (key in listOf("active", "pinned", "discarded", "status", "windowId", "index", "audible")) {
        if (key in query && query[key] != tab[key]) return false
    }
    if (query["windowType"]?.jsonPrimitive?.content?.let { it != "normal" } == true) return false
    // The host exposes exactly one current, focused window.
    if (query["currentWindow"] == JsonPrimitive(false) || query["lastFocusedWindow"] == JsonPrimitive(false)) {
        return false
    }
    val filter = query["url"] ?: return true
    val url = tab.optionalStringField("url")?.toHttpUrlOrNull() ?: return false
    return (filter as? JsonArray ?: listOf(filter)).any {
        val pattern = it.jsonPrimitive.content
        if (!hostAllowed(pattern, url)) return@any false
        if (pattern == "<all_urls>") return@any true
        val path = "/" + pattern.substringAfter("://").substringAfter('/', "*")
        val candidate = url.encodedPath + (url.encodedQuery?.let { query -> "?$query" } ?: "")
        Regex(path.split('*').joinToString(".*") { part -> Regex.escape(part) }).matches(candidate)
    }
}

internal fun extensionNavigationUrl(pkg: ExtensionPackage, value: String): String {
    val url = requireNotNull(pkg.origin.toHttpUrlOrNull()?.resolve(value))
    require(url.username.isEmpty() && url.password.isEmpty())
    if (virtualHost(url.host)) {
        require(url.isHttps && url.host == pkg.domain && url.port == 443)
        require(url.encodedPath.endsWith(".html") || url.encodedPath.endsWith(".htm"))
        pkg.assetFile(url.pathSegments.joinToString("/"))
    }
    return url.toString()
}

/** Written on the UI thread, also read by shouldInterceptRequest on Chromium's IO thread. */
internal class ExtensionPageOwners {
    private val owners = ConcurrentHashMap<String, String>()

    fun authorize(tabId: String, extensionId: String?) {
        if (extensionId == null) owners.remove(tabId) else owners[tabId] = extensionId
    }

    fun owns(tabId: String, pkg: ExtensionPackage) = owners[tabId] == pkg.id

    suspend fun update(
        core: CoreService,
        page: TabNode,
        url: String,
        owner: ExtensionPackage?,
        loadIfAttached: () -> Boolean,
    ) {
        val previous = owners[page.id]
        authorize(page.id, owner?.id)
        try {
            if (!loadIfAttached()) {
                // No renderer exists yet. Restore the new destination when this tab next attaches.
                core.updateTabNavigation(page.id, url, url, null, false, false, false, false)
            }
        } catch (failure: Exception) {
            authorize(page.id, previous)
            throw failure
        }
    }

    fun onMainFrame(tabId: String, origin: String) {
        val id = owners[tabId] ?: return
        if (origin.trimEnd('/') != "https://$id.ext.wedged.local") owners.remove(tabId, id)
    }

    fun revoke(extensionId: String) {
        owners.entries.removeIf { it.value == extensionId }
    }
}

internal class ExtensionTabs(
    private val core: CoreService,
    private val open: suspend (String, Boolean, Boolean) -> TabNode,
    private val navigate: suspend (TabNode, String) -> Unit,
) {
    private val ids = mutableMapOf<String, Int>()
    fun number(id: String) = ids.getOrPut(id) { ids.size + 1 }

    fun describe(
        pkg: ExtensionPackage,
        page: TabNode,
        activeId: String? = core.viewModel.value.activeTabId,
        currentUrl: String = page.url,
    ): JsonObject = buildJsonObject {
        put("id", number(page.id))
        put("active", page.id == activeId)
        put("windowId", 1)
        put("incognito", false)
        put("pinned", page.isPinned)
        put("audible", page.isAudible)
        put("status", if (page.isLoading) "loading" else "complete")
        put("discarded", page.memoryTier == TabMemoryTier.Disposed)
        put("index", core.viewModel.value.extensionTabs().indexOfFirst { it.id == page.id })
        if ("tabs" in pkg.permissions || currentUrl.toHttpUrlOrNull()?.let { url ->
                pkg.hosts.any { hostAllowed(it, url) }
            } == true
        ) {
            put("url", currentUrl)
            put("title", if (currentUrl == page.url) page.title else "")
        }
    }

    suspend fun run(endpoint: ExtensionRouter.Endpoint, op: String, data: JsonObject): JsonElement {
        require(endpoint.plan == null)
        val model = core.viewModel.value
        val pages = model.extensionTabs()
        val active = endpoint.tab?.owner?.id ?: model.activeTabId
        val pkg = endpoint.pkg
        if (op == "query") {
            return JsonArray(pages.map { describe(pkg, it, active) }.filter { tabMatches(it, data) })
        }
        if (op == "createTab") {
            val url = extensionNavigationUrl(pkg, data.requiredStringField("url"))
            val page = open(
                url,
                data["active"]?.jsonPrimitive?.booleanOrNull != false,
                data["pinned"]?.jsonPrimitive?.booleanOrNull == true,
            )
            return describe(pkg, page)
        }
        val id = data["tabId"]?.jsonPrimitive?.intOrNull
        val page = pages.single { if (id != null) number(it.id) == id else it.id == active }
        if (op == "getTab") return describe(pkg, page, active)
        require(op == "updateTab")
        val url = data.optionalStringField("url")?.let { extensionNavigationUrl(pkg, it) }
        if (data["active"]?.jsonPrimitive?.booleanOrNull == true) core.activateTab(page.id)
        check(endpoint.valid())
        val current = core.viewModel.value.extensionTabs().firstOrNull { it.id == page.id }
            ?: error("Tab closed during update")
        if (url != null) navigate(current, url)
        return describe(pkg, current, currentUrl = url ?: current.url)
    }
}
