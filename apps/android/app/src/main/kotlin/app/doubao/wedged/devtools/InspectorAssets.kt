package app.doubao.wedged.devtools

import android.content.res.AssetManager
import app.doubao.wedged.core.Ui
import kotlinx.serialization.json.Json
import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.localfiles.contentType
import app.doubao.wedged.localfiles.relativePath
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/** APK resources supersede partial Chromium caches. JVM fixtures can override the source tree. */
internal class InspectorAssets(
    root: File,
    private val hash: String,
    private val assets: AssetManager?,
) {
    constructor(root: File, hash: String) : this(root, hash, null)

    private val dir = File(root, "inspector/$hash")
    internal val client = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private fun bundled(path: String): InputStream? {
        if (assets == null) {
            // JVM tests run from the app module, Android project or repository root.
            return listOf(".", "app", "apps/android/app")
                .map { File(it, "src/main/assets/devtools/$path") }
                .firstOrNull { it.isFile }?.inputStream()
        }
        return try {
            assets.open("devtools/$path")
        } catch (_: FileNotFoundException) {
            null
        }
    }

    fun asset(path: String): InputStream {
        require(relativePath("/$path") == path && path.matches(Regex("[a-zA-Z0-9_./@+-]+")))
        if (path == "locale.js") {
            return ("export default " + Json.encodeToString(Ui.catalog)).byteInputStream()
        }
        val file = File(dir, path)
        if (assets == null && file.isFile) return file.inputStream()
        bundled(path)?.let { return it }
        if (file.isFile) return file.inputStream()
        val url = "https://chrome-devtools-frontend.appspot.com/serve_rev/@$hash/$path"
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.code == 200) { "Missing DevTools resource @$hash/$path" }
            val parent = checkNotNull(file.parentFile)
            parent.mkdirs()
            val temp = File.createTempFile("cdt", ".part", parent)
            try {
                temp.outputStream().use { response.body.byteStream().copyTo(it) }
                check(temp.length() > 0)
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                temp.delete()
            }
        }
        return file.inputStream()
    }

    fun cancel() = client.dispatcher.cancelAll()

    fun handler(current: () -> Boolean, failed: (Throwable) -> Unit): GetHandler {
        val loader = WebViewAssetLoader.Builder().setDomain(INSPECTOR_HOST).addPathHandler("/") { path ->
            val type = contentType(path, MimeTypeMap.getSingleton().getMimeTypeFromExtension(path.substringAfterLast('.')))
            WebResourceResponse(type, if (type.startsWith("text/")) "UTF-8" else null, 200, "OK", mapOf(
                "Cache-Control" to "no-store",
                "Content-Security-Policy" to "default-src 'self'; style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
            ), asset(path))
        }.build()
        return GetHandler { request ->
            if (request.method != "GET") return@GetHandler null
            val uri = request.url
            try {
                if (current() && uri.scheme == "https" && uri.authority == INSPECTOR_HOST &&
                    relativePath(uri.encodedPath.orEmpty()) != null) {
                    loader.shouldInterceptRequest(uri)?.let { return@GetHandler it }
                }
            } catch (e: Exception) {
                if (request.isForMainFrame || uri.path?.endsWith(".js") == true || uri.path?.endsWith(".css") == true) {
                    failed(e)
                }
            }
            WebResourceResponse("text/plain", null, 404, "Not Found", emptyMap(), null)
        }
    }
}

internal const val INSPECTOR_RELAY = """
(() => {
  const bridge = globalThis.WedgedCDP;
  bridge.onmessage = e => document.dispatchEvent(new CustomEvent('wedged-cdp-in', {detail:e.data}));
  document.addEventListener('wedged-cdp-out', e => bridge.postMessage(e.detail));
})();
"""

internal fun socketShim(id: String) = """
(() => {
  const Native = WebSocket;
  class LocalCDP extends EventTarget {
    static CONNECTING=0; static OPEN=1; static CLOSING=2; static CLOSED=3;
    readyState=0; bufferedAmount=0; protocol='';
    constructor(url) {
      super();
      const u = new URL(url);
      if (u.hostname !== 'localhost' || u.pathname !== '/devtools/page/$id') return new Native(url);
      this.url=u.href;
      this.receive = e => {
        if (e.detail === 'disconnected') {
          document.removeEventListener('wedged-cdp-in', this.receive);
          this.readyState=3; this.emit(new CloseEvent('close', {code:1006}));
        } else if (e.detail === 'open') {
          this.readyState=1; this.emit(new Event('open'));
        } else if (this.readyState===1) this.emit(new MessageEvent('message', {data:e.detail}));
      };
      document.addEventListener('wedged-cdp-in', this.receive);
      this.post('open');
    }
    emit(e) { this.dispatchEvent(e); this['on'+e.type]?.(e); }
    post(data) { document.dispatchEvent(new CustomEvent('wedged-cdp-out', {detail:data})); }
    send(data) { if(this.readyState===1) this.post(data); }
    close() {
      if(this.readyState===3) return;
      document.removeEventListener('wedged-cdp-in', this.receive);
      this.readyState=3; this.post('close'); this.emit(new CloseEvent('close'));
    }
  }
  window.WebSocket=LocalCDP;
})();
"""
