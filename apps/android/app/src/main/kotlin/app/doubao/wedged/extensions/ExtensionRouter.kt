package app.doubao.wedged.extensions

import android.content.SharedPreferences
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.ScriptMessage
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

internal fun ScriptPlan.granted(key: String) = grants.any {
    it.removePrefix("GM_").removePrefix("GM.").equals(key, ignoreCase = true)
}

internal fun ScriptPlan.canConnect(host: String, source: String): Boolean =
    connections.any { rule ->
        when (rule) {
            "*" -> true
            "self" -> host == source
            else -> host == rule || host.endsWith(".$rule")
        }
    } || connections.isEmpty() && host == source

private fun JsonObject.requiredStringField(key: String): String {
    val primitive = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(primitive.isString) { "Expected string $key" }
    return primitive.content
}

private fun JsonObject.optionalStringField(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/** Each endpoint belongs to one scoped listener and document. Never trust an extension-supplied sender. */
internal class ExtensionRouter(
    private val core: CoreService,
    private val client: OkHttpClient,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
) {
    class Endpoint(
        val pkg: ExtensionPackage,
        val lease: WebViewLease,
        val plan: ScriptPlan?,
        val tab: WebViewLease?,
        val valid: () -> Boolean,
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

    fun snapshot(id: String) = prefs.getString("gm.$id", "{}") ?: "{}"

    fun clearStorage(id: String) {
        prefs.edit().remove(id).remove("gm.$id").apply()
    }

    private fun publishValues(port: Port, remote: Boolean) {
        val plan = port.endpoint.plan ?: return
        if (plan.granted("getValue") || plan.granted("listValues") || plan.granted("addValueChangeListener")) {
            val values = Json.parseToJsonElement(snapshot(port.endpoint.pkg.id)).jsonObject
            val payload = buildJsonObject {
                put("event", "values")
                put("value", values)
                put("remote", remote)
            }
            port.reply(payload.toString())
        }
    }

    private fun tab(endpoint: Endpoint): JsonObject {
        val model = core.viewModel.value
        val id = endpoint.tab?.owner?.id ?: model.activeTabId ?: error("No active tab")
        val page = model.spaces.flatMap { it.treeTabs + it.pinnedTabs }.single { it.id == id }
        val numericId = tabIds.getOrPut(id) { tabIds.size + 1 }
        val includeUrl = "tabs" in endpoint.pkg.permissions || page.url.toHttpUrlOrNull()?.let { url ->
            endpoint.pkg.hosts.any { hostAllowed(it, url) }
        } == true
        return buildJsonObject {
            put("id", numericId)
            put("active", true)
            put("windowId", 1)
            if (includeUrl) {
                put("url", page.url)
                put("title", page.title)
            }
        }
    }

    fun receive(endpoint: Endpoint, msg: ScriptMessage, reply: (String) -> Unit) {
        if (!endpoint.valid() || msg.body.length > 1024 * 1024) return
        val plan = endpoint.plan
        val pkg = endpoint.pkg
        val source = msg.origin.toString().toHttpUrlOrNull() ?: return
        if (plan != null) {
            if (plan.pageWorld || (!msg.mainFrame && !plan.frames) ||
                plan.matches.none { hostAllowed(it, source) } ||
                (plan.userMatches.isNotEmpty() && plan.userMatches.none { hostAllowed(it, source) })
            ) return
        } else if (msg.origin.toString() != pkg.origin || msg.mainFrame != (endpoint.role == SurfaceRole.ExtensionPopup)) {
            return
        }
        val m = runCatching { Json.parseToJsonElement(msg.body).jsonObject }.getOrNull() ?: return
        val token = m.optionalStringField("token").orEmpty()
        val id = m.optionalStringField("id").orEmpty()
        val op = m.optionalStringField("op").orEmpty()
        val data = m["data"]?.takeUnless { it is JsonNull } as? JsonObject ?: return
        if (token.length !in 1..64 || id.length !in 1..64) return
        if (op == "ready") {
            if (msg.mainFrame || plan == null) remove(endpoint)
            ports += Port(endpoint, token, reply)
        }
        val port = ports.firstOrNull { it.endpoint == endpoint && it.token == token } ?: return
        scope.launch {
            val response = try {
                val value: JsonElement = when (op) {
                    "ready" -> {
                        publishValues(port, false)
                        JsonPrimitive(true)
                    }
                    "query" -> {
                        require(plan == null)
                        buildJsonArray { add(tab(endpoint)) }
                    }
                    "send" -> {
                        val toTab = "tabId" in data && data["tabId"] !is JsonNull
                        require(!toTab || plan == null)
                        val targetTabId = if (toTab) data.getValue("tabId").jsonPrimitive.int else -1
                        val peers = ports.filter { peer ->
                            val e = peer.endpoint
                            e.valid() && e.pkg.id == pkg.id && peer !== port &&
                                if (toTab) {
                                    e.role == SurfaceRole.Tab && tab(e).getValue("id").jsonPrimitive.int == targetTabId
                                } else {
                                    e.role == SurfaceRole.ExtensionBackground ||
                                        (endpoint.role == SurfaceRole.ExtensionBackground && e.role == SurfaceRole.ExtensionPopup)
                                }
                        }
                        val sender = buildJsonObject {
                            put("id", pkg.id)
                            if (plan != null) put("tab", tab(endpoint))
                        }
                        val message = buildJsonObject {
                            put("event", "message")
                            put("id", id)
                            put("value", data["value"] ?: JsonNull)
                            put("sender", sender)
                        }.toString()
                        if (peers.isNotEmpty()) {
                            require(id !in pending)
                            pending[id] = port to peers.first()
                            peers.forEach { it.reply(message) }
                            delay(30_000)
                            if (pending.remove(id) == null) return@launch
                        }
                        JsonNull
                    }
                    "reply" -> {
                        val key = data.requiredStringField("id")
                        val pair = pending[key]
                        if (pair?.second === port && pending.remove(key) != null && pair.first.endpoint.valid()) {
                            val replyPayload = buildJsonObject {
                                put("id", key)
                                put("value", data["value"] ?: JsonNull)
                            }
                            pair.first.reply(replyPayload.toString())
                        }
                        JsonPrimitive(true)
                    }
                    "get", "set", "remove", "clear" -> {
                        require("storage" in pkg.permissions)
                        storage(pkg.id, op, data)
                    }
                    "gmSet", "gmDelete" -> {
                        require(plan?.granted(if (op == "gmSet") "setValue" else "deleteValue") == true)
                        val values = Json.parseToJsonElement(snapshot(pkg.id)).jsonObject.toMutableMap()
                        val key = data.requiredStringField("key")
                        if (op == "gmSet") {
                            require("v" in data)
                            values[key] = data.getValue("v")
                        } else {
                            values.remove(key)
                        }
                        prefs.edit().putString("gm.${pkg.id}", JsonObject(values).toString()).apply()
                        ports.filter { it.endpoint.pkg.id == pkg.id && it.endpoint.valid() }
                            .forEach { publishValues(it, it !== port) }
                        JsonPrimitive(true)
                    }
                    "tab" -> {
                        require(plan?.granted("openInTab") == true)
                        val url = requireNotNull(data.requiredStringField("url").toHttpUrlOrNull())
                        core.openTab(url.toString(), null, null, true, false)
                        JsonPrimitive(true)
                    }
                    "xhr", "css" -> {
                        val url = requireNotNull(data.requiredStringField("url").toHttpUrlOrNull())
                        if (op == "xhr") {
                            require(
                                plan != null && !plan.pageWorld &&
                                    plan.granted("xmlhttpRequest") &&
                                    plan.canConnect(url.host, source.host),
                            )
                        }
                        withContext(Dispatchers.IO) {
                            check(endpoint.valid())
                            fetch(client, data, pkg.hosts, op == "css")
                        }
                    }
                    else -> error("Unsupported operation")
                }
                buildJsonObject {
                    put("id", id)
                    put("value", value)
                }
            } catch (_: Exception) {
                buildJsonObject {
                    put("id", id)
                    put("error", "Denied or unavailable")
                }
            }
            if (endpoint.valid() && port in ports) reply(response.toString())
        }
    }

    private fun storage(id: String, op: String, data: JsonObject): JsonObject {
        val current = Json.parseToJsonElement(prefs.getString(id, "{}") ?: "{}").jsonObject.toMutableMap()
        val keysArg = data["keys"]
        val keys = when {
            keysArg is JsonNull || keysArg == null -> current.keys.toList()
            keysArg is JsonPrimitive && keysArg.isString -> listOf(keysArg.content)
            keysArg is JsonArray -> keysArg.map { item ->
                val prim = item.jsonPrimitive
                require(prim.isString)
                prim.content
            }
            keysArg is JsonObject -> keysArg.keys.toList()
            else -> error("Invalid storage keys")
        }
        if (op == "get") {
            val result = (keysArg as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            for (key in keys) {
                current[key]?.let { result[key] = it }
            }
            return JsonObject(result)
        }
        val changes = mutableMapOf<String, JsonElement>()
        val items = data["items"]?.takeUnless { it is JsonNull } as? JsonObject
        val targetKeys = if (op == "set") requireNotNull(items).keys.toList() else keys
        for (key in targetKeys) {
            val previous = current[key]
            val change = buildJsonObject {
                if (previous != null) put("oldValue", previous)
                if (op == "set") {
                    val next = items!!.getValue(key)
                    current[key] = next
                    put("newValue", next)
                } else {
                    current.remove(key)
                }
            }
            changes[key] = change
        }
        prefs.edit().putString(id, JsonObject(current).toString()).apply()
        val event = buildJsonObject {
            put("event", "storage")
            put("value", JsonObject(changes))
        }.toString()
        ports.filter { it.endpoint.pkg.id == id && it.endpoint.valid() }.forEach { it.reply(event) }
        return JsonObject(emptyMap())
    }
}
