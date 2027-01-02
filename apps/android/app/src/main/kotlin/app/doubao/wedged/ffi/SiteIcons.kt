package app.doubao.wedged.ffi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import app.doubao.wedged.core.SiteIcon
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun siteOrigin(url: String): String? {
    val page = url.toHttpUrlOrNull() ?: return null
    if (page.host.endsWith(".androidplatform.net") || page.host.endsWith(".wedged.local") ||
        page.host == "wedged.local" || page.username.isNotEmpty() || page.password.isNotEmpty()) return null
    return page.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
}

internal class SiteIcons(private val client: WedgedEngineClient, val root: String) {
    private val images = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val changes = MutableSharedFlow<String>(extraBufferCapacity = 16)
    private val io = Dispatchers.IO.limitedParallelism(4)

    fun observe(origin: String) = changes.filter { it == origin }.onStart { emit(origin) }.map {
        images.get(origin) ?: withContext(io) {
            runCatching {
                val hit = Wire.decode<SiteIcon>(client.getCachedFavicon(origin, root))
                hit.path?.let { path -> BitmapFactory.decodeFile(path) }?.let { bitmap ->
                    images.get(origin) ?: bitmap.also { images.put(origin, it) }
                }
            }.getOrNull()
        }
    }

    suspend fun resolve(url: String, candidates: List<String>, received: Bitmap?) = withContext(io) {
        val origin = siteOrigin(url) ?: return@withContext
        var hit = Wire.decode<SiteIcon>(client.resolveSiteFavicon(url, Wire.encode(candidates), root))
        if (received != null && !received.isRecycled && received.width in 1..2048 &&
            received.height in 1..2048 && received.width >= hit.width) {
            val bytes = ByteArrayOutputStream()
            if (received.compress(Bitmap.CompressFormat.PNG, 100, bytes) && bytes.size() <= 2097152) {
                hit = Wire.decode(client.cacheFaviconBytes(url, bytes.toByteArray(), null, root))
            }
        }
        val bitmap = hit.path?.let { BitmapFactory.decodeFile(it) } ?: return@withContext
        images.put(origin, bitmap)
        changes.emit(origin)
    }
}
