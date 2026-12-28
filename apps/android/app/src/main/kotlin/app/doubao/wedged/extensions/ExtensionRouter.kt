package app.doubao.wedged.extensions

import android.content.SharedPreferences
import app.doubao.wedged.core.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

internal fun ScriptPlan.granted(key: String) = grants.any {
    it.removePrefix("GM_").removePrefix("GM.").equals(key, true)
}

internal fun ScriptPlan.canConnect(host: String, source: String): Boolean =
    connections.any { rule ->
        when (rule) {
            "*" -> true
            "self" -> host == source
            else -> host == rule || host.endsWith(".$rule")
        }
    } || connections.isEmpty() && host == source

/** Each endpoint belongs to one scoped listener and document. Never trust an extension-supplied sender. */
internal class ExtensionRouter(
    private val core: CoreService,
    private val client: OkHttpClient,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
) {
    class Endpoint(
        val pkg: ExtensionPackage, val lease: WebViewLease, val plan: ScriptPlan?,
        val tab: WebViewLease?, val valid: () -> Boolean,
    ) {
        val role get() = lease.owner.role
    }

    private class Port(val endpoint: Endpoint, val token: String, val reply: (String) -> Unit)
    private val ports = mutableSetOf<Port>()
    private val pending = mutableMapOf<String, Pair<Port, Port>>()
    private val tabIds = mutableMapOf<String, Int>()

    fun remove(endpoint: Endpoint) {
        ports.removeAll { it.endpoint == endpoint }
        pending.entries.removeAll { it.value.first.endpoint == endpoint || it.value.second.endpoint == endpoint }
    }

    private fun JSONObject.values() = keys().asSequence().toList()
    fun snapshot(id: String) = prefs.getString("gm.$id", "{}") ?: "{}"

    fun clearStorage(id: String) {
        prefs.edit().remove(id).remove("gm.$id").apply()
    }

    private fun publishValues(port: Port, remote: Boolean) {
        val plan = port.endpoint.plan ?: return
        if (plan.granted("getValue") || plan.granted("listValues") || plan.granted("addValueChangeListener")) {
            val values = JSONObject(snapshot(port.endpoint.pkg.id))
            port.reply(JSONObject().put("event", "values").put("value", values)
                .put("remote", remote).toString())
        }
    }

    private fun tab(endpoint: Endpoint): JSONObject {
        val model = core.viewModel.value
        val id = endpoint.tab?.owner?.id ?: model.activeTabId ?: error("No active tab")
        val page = model.spaces.flatMap { it.treeTabs + it.pinnedTabs }.single { it.id == id }
        return JSONObject().put("id", tabIds.getOrPut(id) { tabIds.size + 1 })
            .put("active", true).put("windowId", 1).apply {
                if ("tabs" in endpoint.pkg.permissions || page.url.toHttpUrlOrNull()?.let { url ->
                    endpoint.pkg.hosts.any { hostAllowed(it, url) }
                } == true) put("url", page.url).put("title", page.title)
            }
    }

    fun receive(endpoint: Endpoint, msg: ScriptMessage, reply: (String) -> Unit) {
        if (!endpoint.valid() || msg.body.length > 1024 * 1024) return
        val plan = endpoint.plan
        val pkg = endpoint.pkg
        val source = msg.origin.toString().toHttpUrlOrNull() ?: return
        if (plan != null) {
            if ((!msg.mainFrame && !plan.frames) || plan.matches.none { hostAllowed(it, source) } ||
                (plan.userMatches.isNotEmpty() && plan.userMatches.none { hostAllowed(it, source) })) return
        } else if (msg.origin.toString() != pkg.origin || msg.mainFrame != (endpoint.role == SurfaceRole.ExtensionPopup)) return
        val m = runCatching { JSONObject(msg.body) }.getOrNull() ?: return
        val token = m.optString("token")
        val id = m.optString("id")
        val op = m.optString("op")
        val data = m.optJSONObject("data") ?: return
        if (token.length !in 1..64 || id.length !in 1..64) return
        if (op == "ready") {
            if (msg.mainFrame || plan == null) remove(endpoint)
            ports += Port(endpoint, token, reply)
        }
        val port = ports.firstOrNull { it.endpoint == endpoint && it.token == token } ?: return
        scope.launch {
            val response = JSONObject().put("id", id)
            try {
                val value: Any? = when (op) {
                    "ready" -> {
                        publishValues(port, false)
                        true
                    }
                    "query" -> {
                        require(plan == null)
                        JSONArray().put(tab(endpoint))
                    }
                    "send" -> {
                        val toTab = data.has("tabId")
                        require(!toTab || plan == null)
                        val peers = ports.filter { peer ->
                            val e = peer.endpoint
                            e.valid() && e.pkg.id == pkg.id && peer !== port &&
                                if (toTab) e.role == SurfaceRole.Tab && tab(e).getInt("id") == data.getInt("tabId")
                                else e.role == SurfaceRole.ExtensionBackground ||
                                    (endpoint.role == SurfaceRole.ExtensionBackground && e.role == SurfaceRole.ExtensionPopup)
                        }
                        val sender = JSONObject().put("id", pkg.id)
                        if (plan != null) sender.put("tab", tab(endpoint))
                        val message = JSONObject().put("event", "message").put("id", id)
                            .put("value", data.opt("value")).put("sender", sender).toString()
                        if (peers.isNotEmpty()) {
                            require(id !in pending)
                            pending[id] = port to peers.first()
                            peers.forEach { it.reply(message) }
                            delay(30_000)
                            if (pending.remove(id) == null) return@launch
                        }
                        null
                    }
                    "reply" -> {
                        val key = data.getString("id")
                        val pair = pending[key]
                        if (pair?.second === port && pending.remove(key) != null && pair.first.endpoint.valid()) {
                            pair.first.reply(JSONObject().put("id", key).put("value", data.opt("value")).toString())
                        }
                        true
                    }
                    "get", "set", "remove", "clear" -> {
                        require("storage" in pkg.permissions)
                        storage(pkg.id, op, data)
                    }
                    "gmSet", "gmDelete" -> {
                        require(plan?.granted(if (op == "gmSet") "setValue" else "deleteValue") == true)
                        val values = JSONObject(snapshot(pkg.id))
                        val key = data.getString("key")
                        if (op == "gmSet") values.put(key, data.get("v")) else values.remove(key)
                        prefs.edit().putString("gm.${pkg.id}", values.toString()).apply()
                        ports.filter { it.endpoint.pkg.id == pkg.id && it.endpoint.valid() }
                            .forEach { publishValues(it, it !== port) }
                        true
                    }
                    "tab" -> {
                        require(plan?.granted("openInTab") == true)
                        val url = requireNotNull(data.getString("url").toHttpUrlOrNull())
                        core.openTab(url.toString(), null, null, true, false)
                        true
                    }
                    "xhr", "css" -> {
                        val url = requireNotNull(data.getString("url").toHttpUrlOrNull())
                        if (op == "xhr") require(plan != null && plan.granted("xmlhttpRequest") &&
                            plan.canConnect(url.host, source.host))
                        withContext(Dispatchers.IO) {
                            check(endpoint.valid())
                            fetch(client, data, pkg.hosts, op == "css")
                        }
                    }
                    else -> error("Unsupported operation")
                }
                response.put("value", value ?: JSONObject.NULL)
            } catch (_: Exception) {
                response.put("error", "Denied or unavailable")
            }
            if (endpoint.valid() && port in ports) reply(response.toString())
        }
    }

    private fun storage(id: String, op: String, data: JSONObject): JSONObject {
        val values = JSONObject(prefs.getString(id, "{}")!!)
        val keys = when (val arg = data.opt("keys")) {
            is String -> listOf(arg)
            is JSONArray -> arg.strings()
            is JSONObject -> arg.values()
            else -> values.values()
        }
        if (op == "get") {
            val result = data.optJSONObject("keys") ?: JSONObject()
            keys.forEach { if (values.has(it)) result.put(it, values.get(it)) }
            return result
        }
        val changes = JSONObject()
        val items = data.optJSONObject("items")
        for (key in if (op == "set") requireNotNull(items).values() else keys) {
            val change = JSONObject().put("oldValue", values.opt(key))
            if (op == "set") {
                values.put(key, items!!.get(key))
                change.put("newValue", items.get(key))
            } else values.remove(key)
            changes.put(key, change)
        }
        prefs.edit().putString(id, values.toString()).apply()
        val event = JSONObject().put("event", "storage").put("value", changes).toString()
        ports.filter { it.endpoint.pkg.id == id && it.endpoint.valid() }.forEach { it.reply(event) }
        return JSONObject()
    }
}
