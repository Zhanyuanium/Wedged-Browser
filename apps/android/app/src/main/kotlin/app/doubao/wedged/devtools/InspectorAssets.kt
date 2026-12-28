package app.doubao.wedged.devtools

import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.localfiles.contentType
import app.doubao.wedged.localfiles.relativePath
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/** Chromium publishes compiled frontend resources by revision, including lazy panel chunks. */
internal class InspectorAssets(root: File, private val hash: String) {
    private val dir = File(root, "inspector/$hash")
    internal val client = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun asset(path: String): File {
        require(relativePath("/$path") == path && path.matches(Regex("[a-zA-Z0-9_./@+-]+")))
        val file = File(dir, path)
        if (file.isFile) return file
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
        return file
    }

    fun cancel() = client.dispatcher.cancelAll()

    fun handler(current: () -> Boolean, failed: (Throwable) -> Unit): GetHandler {
        val loader = WebViewAssetLoader.Builder().setDomain(INSPECTOR_HOST).addPathHandler("/") { path ->
            val type = contentType(path, MimeTypeMap.getSingleton().getMimeTypeFromExtension(path.substringAfterLast('.')))
            WebResourceResponse(type, null, 200, "OK", mapOf(
                "Cache-Control" to "no-store",
                "Content-Security-Policy" to "default-src 'self' blob: data: 'unsafe-inline' 'unsafe-eval'; frame-ancestors 'none'",
            ), asset(path).inputStream())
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
                if (request.isForMainFrame || uri.path?.endsWith(".js") == true) failed(e)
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
        if (!this.readyState) {
          this.readyState=1; this.emit(new Event('open'));
        } else this.emit(new MessageEvent('message', {data:e.detail}));
      };
      document.addEventListener('wedged-cdp-in', this.receive);
      this.post('open');
    }
    emit(e) { this.dispatchEvent(e); this['on'+e.type]?.(e); }
    post(data) { document.dispatchEvent(new CustomEvent('wedged-cdp-out', {detail:data})); }
    send(data) { if(this.readyState===1) this.post(data); }
    close() {
      document.removeEventListener('wedged-cdp-in', this.receive);
      this.readyState=3; this.post('close'); this.emit(new CloseEvent('close'));
    }
  }
  window.WebSocket=LocalCDP;
})();
"""
