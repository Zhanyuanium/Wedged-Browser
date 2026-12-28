package app.doubao.wedged.ffi

import app.doubao.wedged.core.MemoryRecommendation
import app.doubao.wedged.core.TabMemoryTier
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.serializer

internal object Wire {
    // Rust Option<T> accepts a missing field and writes explicit nulls on output.
    val json = Json { encodeDefaults = true }

    inline fun <reified T> encode(value: T): ByteArray =
        json.encodeToString(serializer<T>(), value).encodeToByteArray()

    inline fun <reified T> decode(bytes: ByteArray): T =
        json.decodeFromString(serializer<T>(), bytes.decodeToString(throwOnInvalidSequence = true))

    fun recommendations(bytes: ByteArray): List<MemoryRecommendation> =
        decode<List<JsonArray>>(bytes).map { pair ->
            if (pair.size != 2) throw SerializationException("Expected [tabId, tier]")
            MemoryRecommendation(
                json.decodeFromJsonElement<String>(pair[0]),
                json.decodeFromJsonElement<TabMemoryTier>(pair[1]),
            )
        }
}
