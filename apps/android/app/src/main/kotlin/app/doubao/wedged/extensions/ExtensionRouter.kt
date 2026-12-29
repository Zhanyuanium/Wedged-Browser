package app.doubao.wedged.extensions

import android.content.SharedPreferences
import app.doubao.wedged.core.BrowserViewModel
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.InstalledExtensionInfo
import app.doubao.wedged.core.ScriptMessage
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabNode
import app.doubao.wedged.core.WebViewLease
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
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

internal fun JsonObject.requiredStringField(key: String): String {
    val primitive = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(primitive.isString) { "Expected string $key" }
    return primitive.content
}

internal fun JsonObject.optionalStringField(key: String): String? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

internal const val MAX_MESSAGE_CHARS = 12 * 1024 * 1024

internal fun checkedDocumentUrl(source: HttpUrl, href: String, inherited: Boolean): String? {
    if (inherited && href.substringBefore('#') in setOf("about:blank", "about:srcdoc")) return href
    val url = href.toHttpUrlOrNull() ?: return null
    if (url.scheme != source.scheme || url.host != source.host || url.port != source.port ||
        url.username.isNotEmpty() || url.password.isNotEmpty()
    ) return null
    return url.toString()
}

internal fun targetsDocument(options: JsonObject, frameId: Int, documentId: String): Boolean =
    ("frameId" !in options || options["frameId"] == JsonPrimitive(frameId)) &&
        ("documentId" !in options || options["documentId"] == JsonPrimitive(documentId))

/** A negative acknowledgement cannot win a race with another listener's deferred response. */
internal class Replies<T>(peers: List<T>) {
    private val remaining = peers.toMutableSet()
    val result = CompletableDeferred<JsonElement?>()
    fun accept(peer: T, handled: Boolean, value: JsonElement?) {
        if (remaining.remove(peer) && (handled || remaining.isEmpty())) {
            result.complete(if (handled) value else null)
        }
    }
}

internal class ExtensionRouter(
    private val core: CoreService,
    private val client: OkHttpClient,
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    open: suspend (String, Boolean, Boolean) -> TabNode = { url, active, pinned ->
        core.openTab(url, null, null, active, pinned)
    },
    navigate: suspend (TabNode, String) -> Unit,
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

    private class Port(
        val endpoint: Endpoint,
        val token: String,
        val senderKey: Any?,
        val origin: String,
        val frameId: Int,
        var url: String,
        val reply: (String) -> Unit,
    ) {
        val documentId = UUID.randomUUID().toString()
        var listening = false
        var connecting = false
        fun matches(key: Any?, nonce: String) = senderKey === key && token == nonce
        fun post(payload: JsonObject) {
            if (endpoint.valid()) reply(payload.toString())
        }
    }

    private class Request(val source: Port, val replies: Replies<Port>)
    private class Connection(val source: Port, val target: Port) {
        fun other(port: Port) = when (port) {
            source -> target
            target -> source
            else -> null
        }
    }

    private val ports = mutableSetOf<Port>()
    private val pending = mutableMapOf<String, Request>()
    private val connections = mutableMapOf<String, Connection>()
    private val changes = MutableStateFlow(0L)
    private var nextFrameId = 1
    private val tabs = ExtensionTabs(core, open, navigate)
    private val storage = ExtensionStorage(prefs)
    private val installations = mutableMapOf<String, JsonObject>()
    private val started = mutableSetOf<String>()
    private val alarms = ExtensionAlarms(scope) { id, value ->
        val event = buildJsonObject { put("event", "alarm"); put("value", value) }
        ports.filter { it.endpoint.pkg.id == id && it.endpoint.plan == null }.forEach { it.post(event) }
    }

    init {
        scope.launch {
            var previous = core.viewModel.value
            core.viewModel.collect { model ->
                if (model.activeTabId != previous.activeTabId || model.spaces != previous.spaces) {
                    notifyTabs(previous, model)
                }
                previous = model
            }
        }
    }

    private fun notifyTabs(previous: BrowserViewModel, model: BrowserViewModel) {
        val before = previous.extensionTabs().associateBy { it.id }
        val after = model.extensionTabs().associateBy { it.id }
        for (port in ports.filter { it.endpoint.plan == null && it.endpoint.valid() }) {
            for (id in before.keys - after.keys) {
                port.post(buildJsonObject { put("event", "removed"); put("tabId", tabs.number(id)) })
            }
            for ((id, page) in after) {
                if (id == model.activeTabId && id != previous.activeTabId) {
                    port.post(buildJsonObject { put("event", "activated"); put("tabId", tabs.number(id)) })
                }
                val old = before[id] ?: continue
                if (old == page) continue
                val tab = tabs.describe(port.endpoint.pkg, page)
                val delta = buildJsonObject {
                    if (old.isLoading != page.isLoading) put("status", tab.getValue("status"))
                    if (old.url != page.url) tab["url"]?.let { put("url", it) }
                    if (old.title != page.title) tab["title"]?.let { put("title", it) }
                    if (old.isPinned != page.isPinned) put("pinned", page.isPinned)
                }
                if (delta.isNotEmpty()) port.post(buildJsonObject {
                    put("event", "updated")
                    put("tab", tab)
                    put("changes", delta)
                })
            }
        }
    }

    fun installed(info: InstalledExtensionInfo, previous: String?) {
        installations[info.extensionId] = buildJsonObject {
            put("reason", if (previous == null) "install" else "update")
            if (previous != null) put("previousVersion", previous)
        }
    }

    private fun drop(port: Port) {
        if (!ports.remove(port)) return
        for ((id, connection) in connections.toMap()) {
            val other = connection.other(port) ?: continue
            connections.remove(id)
            other.post(buildJsonObject { put("event", "disconnect"); put("channel", id) })
        }
        for (request in pending.values.toList()) {
            if (request.source === port) request.replies.result.cancel()
            else request.replies.accept(port, false, null)
        }
        changes.value++
    }

    fun remove(endpoint: Endpoint) {
        ports.filter { it.endpoint === endpoint }.forEach(::drop)
    }

    fun snapshot(id: String) = prefs.getString("gm.$id", "{}") ?: "{}"

    fun clearStorage(id: String) {
        alarms.clear(id)
        storage.clear(id)
        installations.remove(id)
        started.remove(id)
    }

    private fun publishValues(port: Port, remote: Boolean) {
        val plan = port.endpoint.plan ?: return
        if (plan.granted("getValue") || plan.granted("listValues") || plan.granted("addValueChangeListener")) {
            port.post(buildJsonObject {
                put("event", "values")
                put("value", Json.parseToJsonElement(snapshot(port.endpoint.pkg.id)))
                put("remote", remote)
            })
        }
    }

    private fun sender(port: Port) = buildJsonObject {
        val endpoint = port.endpoint
        put("id", endpoint.pkg.id)
        put("url", port.url)
        put("origin", port.origin)
        if (endpoint.plan != null) {
            put("frameId", port.frameId)
            put("documentId", port.documentId)
            val page = core.viewModel.value.extensionTabs().single { it.id == endpoint.lease.owner.id }
            val url = if (port.frameId == 0) port.url else page.url
            put("tab", tabs.describe(endpoint.pkg, page, currentUrl = url))
        }
    }

    private suspend fun recipients(port: Port, data: JsonObject, connect: Boolean): List<Port> {
        val endpoint = port.endpoint
        val target = data["tabId"]?.jsonPrimitive?.int
        require(target == null || endpoint.plan == null)
        val options = data["options"] as? JsonObject ?: JsonObject(emptyMap())
        fun select() = ports.filter { peer ->
            val other = peer.endpoint
            peer !== port && other.valid() && other.pkg.id == endpoint.pkg.id &&
                (if (connect) peer.connecting else peer.listening) &&
                if (target != null) {
                    other.plan != null && tabs.number(other.lease.owner.id) == target &&
                        targetsDocument(options, peer.frameId, peer.documentId)
                } else {
                    other.plan == null
                }
        }
        if (target == null && endpoint.role != SurfaceRole.ExtensionBackground && endpoint.pkg.hasBackground) {
            withTimeoutOrNull(5_000) {
                changes.first {
                    port !in ports || select().any { it.endpoint.role == SurfaceRole.ExtensionBackground }
                }
            }
        }
        check(port in ports && endpoint.valid())
        return select()
    }

    private suspend fun send(port: Port, data: JsonObject, connect: Boolean): JsonElement? {
        val peers = recipients(port, data, connect)
        check(peers.isNotEmpty())
        val sender = sender(port)
        if (connect) {
            val id = data.requiredStringField("channel")
            require(id.length in 1..64 && id !in connections)
            val target = peers.firstOrNull { it.endpoint.role == SurfaceRole.ExtensionBackground } ?: peers.first()
            connections[id] = Connection(port, target)
            target.post(buildJsonObject {
                put("event", "connect")
                put("channel", id)
                put("name", data.optionalStringField("name").orEmpty())
                put("sender", sender)
            })
            return JsonPrimitive(true)
        }
        val id = UUID.randomUUID().toString()
        val replies = Replies(peers)
        pending[id] = Request(port, replies)
        try {
            val message = buildJsonObject {
                put("event", "message")
                put("id", id)
                put("value", data["value"] ?: JsonNull)
                put("sender", sender)
            }.toString()
            for (peer in peers) peer.reply(message)
            return withTimeoutOrNull(30_000) { replies.result.await() }
        } finally {
            pending.remove(id)
        }
    }

    fun receive(endpoint: Endpoint, msg: ScriptMessage, reply: (String) -> Unit) {
        receive(endpoint, msg.origin.toString(), msg.mainFrame, msg.senderKey, msg.body, reply)
    }

    internal fun receive(
        endpoint: Endpoint,
        origin: String,
        mainFrame: Boolean,
        senderKey: Any?,
        body: String,
        reply: (String) -> Unit,
    ) {
        if (!endpoint.valid() || body.length > MAX_MESSAGE_CHARS) return
        val plan = endpoint.plan
        val pkg = endpoint.pkg
        val source = origin.toHttpUrlOrNull() ?: return
        val canonical = source.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().dropLast(1)
        if (plan != null) {
            if (plan.pageWorld || (!mainFrame && !plan.frames) ||
                plan.matches.none { hostAllowed(it, source) } ||
                (plan.userMatches.isNotEmpty() && plan.userMatches.none { hostAllowed(it, source) })
            ) return
        } else if (canonical != pkg.origin || mainFrame != (endpoint.role != SurfaceRole.ExtensionBackground)) {
            return
        }
        val m = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return
        val token = m.optionalStringField("token").orEmpty()
        val id = m.optionalStringField("id").orEmpty()
        val op = m.optionalStringField("op").orEmpty()
        val data = m["data"] as? JsonObject ?: return
        if (token.length !in 1..64 || id.length !in 1..64) return
        val url = checkedDocumentUrl(source, m.optionalStringField("href") ?: return,
            !mainFrame && plan?.matchAboutBlank == true) ?: return
        if (op == "ready" && ports.none { it.endpoint === endpoint && it.matches(senderKey, token) }) {
            ports.filter { old ->
                // A departing iframe may never have reached load or delivered pagehide.
                !old.endpoint.valid() ||
                    (mainFrame && old.endpoint.lease == endpoint.lease && old.endpoint.pkg.id == pkg.id) ||
                    (old.endpoint === endpoint && (plan == null || senderKey != null && old.senderKey === senderKey))
            }.forEach(::drop)
            ports += Port(endpoint, token, senderKey, canonical, if (mainFrame) 0 else nextFrameId++, url, reply)
        }
        val port = ports.firstOrNull {
            it.endpoint === endpoint && it.matches(senderKey, token) && it.origin == canonical &&
                (it.frameId == 0) == mainFrame
        } ?: return
        port.url = url
        if (op == "gone") {
            drop(port)
            return
        }
        scope.launch {
            val response = try {
                val value = dispatch(port, op, data, source)
                buildJsonObject {
                    put("id", id)
                    if (value != null) put("value", value)
                }
            } catch (_: Exception) {
                buildJsonObject {
                    put("id", id)
                    put("error", if (op == "send" || op == "connect") "No receiving end or channel closed" else "Denied or unavailable")
                }
            }
            if (endpoint.valid() && port in ports) reply(response.toString())
        }
    }

    fun disabled(id: String) {
        alarms.clear(id)
        storage.endSession(id)
    }

    private suspend fun script(endpoint: Endpoint, op: String, data: JsonObject): JsonElement? {
        val pkg = endpoint.pkg
        require(endpoint.plan == null && (pkg.manifestVersion == 2 || "scripting" in pkg.permissions))
        val target = data.getValue("target").jsonObject
        val tabId = target["tabId"]?.jsonPrimitive?.int
            ?: tabs.number(checkNotNull(core.viewModel.value.activeTabId))
        val frameIds = (target["frameIds"] as? JsonArray)?.map { it.jsonPrimitive.int }
        val documents = target["documentIds"] as? JsonArray
        val files = (data["files"] as? JsonArray)?.map { it.jsonPrimitive.content.removePrefix("/") }
        val css = if (op == "script") {
            if (data["readUrl"] != JsonPrimitive(true)) {
                require(!files.isNullOrEmpty() && files.all { it in pkg.declaredScripts })
            }
            null
        } else data.optionalStringField("css") ?: withContext(Dispatchers.IO) {
            require(!files.isNullOrEmpty())
            files.joinToString("\n") {
                require(it.endsWith(".css"))
                pkg.assetFile(it).also { file -> require(file.length() <= 1024 * 1024) }.readText()
            }
        }
        check(endpoint.valid())
        val targets = ports.filter { peer ->
            val e = peer.endpoint
            e.plan != null && e.plan.grants.isEmpty() && e.pkg.id == pkg.id && e.valid() &&
                tabs.number(e.lease.owner.id) == tabId &&
                (if (documents != null) JsonPrimitive(peer.documentId) in documents
                else if (frameIds != null) peer.frameId in frameIds
                else target["allFrames"] == JsonPrimitive(true) || peer.frameId == 0) &&
                pkg.hosts.any { hostAllowed(it, checkNotNull(peer.origin.toHttpUrlOrNull())) }
        }
        if (css != null) {
            require(targets.isNotEmpty())
            val event = buildJsonObject { put("event", op); put("css", css) }
            targets.forEach { it.post(event) }
            return null
        }
        // Files already registered at document_start must not run a second time.
        return JsonArray(targets.map { peer ->
            buildJsonObject {
                put("frameId", peer.frameId)
                put("documentId", peer.documentId)
                if (data["readUrl"] == JsonPrimitive(true)) put("result", peer.url)
            }
        })
    }

    private suspend fun dispatch(port: Port, op: String, data: JsonObject, source: HttpUrl): JsonElement? {
        val endpoint = port.endpoint
        val pkg = endpoint.pkg
        val plan = endpoint.plan
        when (op) {
            "ready" -> publishValues(port, false)
            "listening" -> {
                port.listening = data["message"] == JsonPrimitive(true)
                port.connecting = data["connect"] == JsonPrimitive(true)
                changes.value++
            }
            "lifecycle" -> {
                require(endpoint.role == SurfaceRole.ExtensionBackground)
                return buildJsonObject {
                    if (started.add(pkg.id)) put("startup", true)
                    installations.remove(pkg.id)?.let { put("installation", it) }
                }
            }
            "alarm" -> {
                require(plan == null && "alarms" in pkg.permissions)
                return alarms.access(pkg.id, data)
            }
            "script", "insertCSS", "removeCSS" -> return script(endpoint, op, data)
            "query", "getTab", "createTab", "updateTab" -> return tabs.run(endpoint, op, data)
            "send", "connect" -> return send(port, data, op == "connect")
            "portMessage", "disconnect" -> {
                val channel = data.requiredStringField("channel")
                val peer = checkNotNull(connections[channel]?.other(port))
                if (op == "disconnect") connections.remove(channel)
                peer.post(buildJsonObject {
                    put("event", op)
                    put("channel", channel)
                    put("value", data["value"] ?: JsonNull)
                })
            }
            "reply" -> pending[data.requiredStringField("id")]?.replies?.accept(
                port, data["handled"] == JsonPrimitive(true), data["value"],
            )
            "get", "set", "remove", "clear" -> {
                require("storage" in pkg.permissions)
                val area = data.requiredStringField("area")
                require(area != "session" || plan == null)
                return storage.access(pkg.id, area, op, data) { changes ->
                    val event = buildJsonObject {
                        put("event", "storage")
                        put("area", area)
                        put("value", changes)
                    }
                    ports.filter {
                        it.endpoint.pkg.id == pkg.id && (area != "session" || it.endpoint.plan == null)
                    }.forEach { it.post(event) }
                }
            }
            "gmSet", "gmDelete" -> {
                require(plan?.granted(if (op == "gmSet") "setValue" else "deleteValue") == true)
                val values = Json.parseToJsonElement(snapshot(pkg.id)).jsonObject.toMutableMap()
                val key = data.requiredStringField("key")
                if (op == "gmSet") values[key] = data.getValue("v") else values.remove(key)
                prefs.edit().putString("gm.${pkg.id}", JsonObject(values).toString()).apply()
                ports.filter { it.endpoint.pkg.id == pkg.id && it.endpoint.valid() }
                    .forEach { publishValues(it, it !== port) }
            }
            "tab" -> {
                require(plan?.granted("openInTab") == true)
                val url = requireNotNull(data.requiredStringField("url").toHttpUrlOrNull())
                require(!virtualHost(url.host))
                core.openTab(url.toString(), null, null, true, false)
            }
            "xhr", "extFetch" -> {
                if (op == "xhr") require(plan != null && plan.granted("xmlhttpRequest"))
                return withContext(Dispatchers.IO) {
                    check(endpoint.valid())
                    fetch(client, data, pkg.hosts, resource = op == "extFetch", allowText = plan == null) {
                        op != "xhr" || checkNotNull(plan).canConnect(it.host, source.host)
                    }
                }
            }
            else -> error("Unsupported operation")
        }
        return JsonPrimitive(true)
    }
}
