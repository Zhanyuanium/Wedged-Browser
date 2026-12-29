package app.doubao.wedged.extensions

import android.content.SharedPreferences
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class ExtensionStorage(private val prefs: SharedPreferences) {
    private val sessions = mutableMapOf<String, JsonObject>()

    fun endSession(id: String) { sessions.remove(id) }

    fun clear(id: String) {
        sessions.remove(id)
        prefs.edit().remove(id).remove("sync.$id").remove("gm.$id").apply()
    }

    // A legacy installation used the local key for both local and sync. Seed sync once,
    // before either area can be changed, so existing syncSettings users retain their theme.
    fun access(
        id: String,
        area: String,
        op: String,
        data: JsonObject,
        notify: (JsonObject) -> Unit,
    ): JsonElement? {
        require(area in setOf("local", "sync", "session"))
        val key = if (area == "local") id else "$area.$id"
        if (area != "session" && !prefs.contains("sync.$id")) {
            prefs.edit().putString("sync.$id", prefs.getString(id, "{}")).apply()
        }
        val current = if (area == "session") sessions[id] ?: JsonObject(emptyMap()) else
            Json.parseToJsonElement(prefs.getString(key, "{}") ?: "{}").jsonObject
        val arg = data["keys"]
        val keys = when {
            arg == null || arg is JsonNull -> current.keys.toList()
            arg is JsonPrimitive && arg.isString -> listOf(arg.content)
            arg is JsonArray -> arg.map { require(it.jsonPrimitive.isString); it.jsonPrimitive.content }
            arg is JsonObject -> arg.keys.toList()
            else -> error("Invalid storage keys")
        }
        if (op == "get") {
            val result = (arg as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            for (k in keys) current[k]?.let { result[k] = it }
            return JsonObject(result)
        }
        val next = current.toMutableMap()
        val changes = mutableMapOf<String, JsonElement>()
        val items = if (op == "set") data.getValue("items").jsonObject else null
        for (k in items?.keys ?: keys) {
            val old = current[k]
            val value = items?.get(k)
            if (old == value) continue
            if (value == null) next.remove(k) else next[k] = value
            changes[k] = buildJsonObject {
                old?.let { put("oldValue", it) }
                value?.let { put("newValue", it) }
            }
        }
        if (changes.isNotEmpty()) {
            val updated = JsonObject(next)
            if (area == "session") sessions[id] = updated
            else prefs.edit().putString(key, updated.toString()).apply()
            notify(JsonObject(changes))
        }
        return null
    }
}
