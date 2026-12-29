package app.doubao.wedged.extensions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Profile-local timers survive popup dismissal and do not depend on hidden-frame timer throttling. */
internal class ExtensionAlarms(
    private val scope: CoroutineScope,
    private val fire: (String, JsonObject) -> Unit,
) {
    private class Alarm(val name: String, var scheduled: Long, val period: Double?) {
        var job: Job? = null
        fun json() = buildJsonObject {
            put("name", name)
            put("scheduledTime", scheduled)
            period?.let { put("periodInMinutes", it) }
        }
    }

    private val byExtension = mutableMapOf<String, MutableMap<String, Alarm>>()

    fun clear(id: String): Boolean {
        val alarms = byExtension.remove(id) ?: return false
        alarms.values.forEach { it.job?.cancel() }
        return alarms.isNotEmpty()
    }

    fun access(id: String, data: JsonObject): JsonElement? {
        val alarms = byExtension.getOrPut(id) { mutableMapOf() }
        val name = data.optionalStringField("name").orEmpty()
        require(name.length <= 256)
        when (data.requiredStringField("method")) {
            "get" -> return alarms[name]?.json()
            "getAll" -> return JsonArray(alarms.values.map { it.json() })
            "clearAll" -> return JsonPrimitive(clear(id))
            "clear" -> {
                val removed = alarms.remove(name)
                removed?.job?.cancel()
                return JsonPrimitive(removed != null)
            }
            "create" -> {
                require(name in alarms || alarms.size < 500)
                val info = data.getValue("info").jsonObject
                val period = info["periodInMinutes"]?.jsonPrimitive?.double
                require(period == null || period.isFinite() && period >= 0.5) {
                    "Repeating alarms require a period of at least 30 seconds"
                }
                val minutes = info["delayInMinutes"]?.jsonPrimitive?.double ?: period ?: 0.0
                require(minutes.isFinite() && minutes >= 0)
                val start = info["when"]?.jsonPrimitive?.double ?: (System.currentTimeMillis() + minutes * 60_000)
                require(start.isFinite() && start >= 0)
                val alarm = Alarm(name, start.toLong(), period)
                alarms.put(name, alarm)?.job?.cancel()
                alarm.job = scope.launch {
                    while (alarms[name] === alarm) {
                        delay((alarm.scheduled - System.currentTimeMillis()).coerceAtLeast(1L))
                        if (period == null) alarms.remove(name)
                        fire(id, alarm.json())
                        if (period == null) break
                        alarm.scheduled = (System.currentTimeMillis() + period * 60_000).toLong()
                    }
                }
                return null
            }
            else -> error("Unknown alarm operation")
        }
    }
}
