package app.doubao.wedged.ffi

import app.doubao.wedged.core.MemoryRecommendation
import app.doubao.wedged.core.PwaManifestCandidate
import app.doubao.wedged.core.TabMemoryTier
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.serializer

internal object Wire {
    @Serializable
    private data class Icon(val src: String, val sizes: String?, val type: String?, val purpose: String?) {
        val png get() = type == "image/png" || src.endsWith(".png")
        val size get() = sizes.orEmpty().lowercase().split(Regex("\\s+")).maxOfOrNull {
            val width = it.substringBefore('x').toUIntOrNull() ?: 0u
            val height = it.substringAfter('x', "").toUIntOrNull() ?: 0u
            minOf(width, height)
        } ?: 0u
    }

    @Serializable
    private data class Manifest(
        val name: String, val shortName: String?, val startUrl: String, val scope: String,
        val themeColor: String?, val icons: List<Icon>,
    )

    // Mirror the shared WebAppManifest -> PwaManifestCandidate conversion.
    fun candidate(bytes: ByteArray) = with(decode<Manifest>(bytes)) {
        val icon = icons.asReversed().maxWithOrNull(compareBy(Icon::png, Icon::size))
        PwaManifestCandidate(name, startUrl, scope, themeColor, icon?.src)
    }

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
