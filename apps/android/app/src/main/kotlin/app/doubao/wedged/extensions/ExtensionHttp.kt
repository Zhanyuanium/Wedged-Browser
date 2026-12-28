package app.doubao.wedged.extensions

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal fun restrictedClient() = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false)
    .callTimeout(25, TimeUnit.SECONDS)
    .build()

private val policyHeaders = setOf("content-security-policy", "content-security-policy-report-only")
private val meta = Regex("""<meta\b(?:[^>"']|"[^"]*"|'[^']*')*>""", RegexOption.IGNORE_CASE)
private val policy = Regex("""\shttp-equiv\s*=\s*["']?content-security-policy(?:-report-only)?(?=[\s"'/>])""",
    RegexOption.IGNORE_CASE)

internal fun stripMeta(html: String) = meta.replace(html) { if (policy.containsMatchIn(it.value)) "" else it.value }

internal data class HtmlProbe(val bytes: ByteArray, val charset: String, val headers: Map<String, String>)

internal fun probe(client: OkHttpClient, request: Request): HtmlProbe? {
    if (request.method != "GET" || client.followRedirects || client.followSslRedirects) return null
    client.newCall(request).execute().use { response ->
        // Chromium must receive redirects through its own stack, including method and origin changes.
        if (response.code in 300..399 || response.code != 200) return null
        val type = response.body.contentType() ?: return null
        if (type.type != "text" || type.subtype != "html") return null
        val charset = type.charset(StandardCharsets.UTF_8) ?: return null
        val bytes = response.body.byteStream().readNBytes(8 * 1024 * 1024 + 1)
        if (bytes.size > 8 * 1024 * 1024) return null
        val headers = response.headers.toMap().filterKeys {
            it.lowercase() !in policyHeaders && it.lowercase() !in setOf("content-length", "content-encoding", "transfer-encoding")
        }
        return HtmlProbe(stripMeta(String(bytes, charset)).toByteArray(charset), charset.name(), headers)
    }
}

internal fun ruffle(client: OkHttpClient, request: WebResourceRequest): WebResourceResponse? {
    if (request.method != "GET") return null
    if (!request.isForMainFrame || request.url.scheme !in setOf("http", "https")) return null
    val headers = request.requestHeaders
    if (headers.any { (key, value) -> key.equals("Range", true) ||
            key.equals("Accept", true) && !value.contains("text/html", true) }) return null
    return runCatching {
        val builder = Request.Builder().url(request.url.toString())
        for ((key, value) in headers) {
            if (key.lowercase() in setOf("accept", "accept-language", "user-agent", "cookie", "referer")) {
                builder.header(key, value)
            }
        }
        val result = probe(client, builder.build()) ?: return null
        WebResourceResponse("text/html", result.charset, 200, "OK", result.headers, ByteArrayInputStream(result.bytes))
    }.getOrNull()
}

internal fun hostAllowed(pattern: String, url: HttpUrl): Boolean {
    if (pattern == "<all_urls>") return true
    val scheme = pattern.substringBefore("://")
    if (scheme != "*" && scheme != url.scheme) return false
    val rule = pattern.substringAfter("://", "").substringBefore('/').lowercase()
    return rule == "*" || url.host == rule || rule.startsWith("*.") &&
        (url.host == rule.drop(2) || url.host.endsWith(rule.drop(1)))
}

internal fun fetch(client: OkHttpClient, data: JSONObject, hosts: List<String>, cssOnly: Boolean): JSONObject {
    val url = requireNotNull(data.getString("url").toHttpUrlOrNull())
    require(url.username.isEmpty() && url.password.isEmpty() && hosts.any { hostAllowed(it, url) })
    val method = data.optString("method", "GET").uppercase()
    require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD") && (!cssOnly || method == "GET"))
    val builder = Request.Builder().url(url)
    if (!cssOnly) data.optJSONObject("headers")?.let { headers ->
        headers.keys().forEach { key ->
            if (key.lowercase() in setOf("accept", "accept-language", "content-type", "authorization") ||
                key.startsWith("X-", true)) builder.header(key, headers.getString(key))
        }
    }
    val body = if (method in setOf("GET", "HEAD")) null
        else data.optString("data", "").toRequestBody("text/plain".toMediaTypeOrNull())
    return client.newCall(builder.method(method, body).build()).execute().use { response ->
        if (cssOnly) require(response.body.contentType()?.subtype == "css")
        val bytes = response.body.byteStream().readNBytes(4 * 1024 * 1024 + 1)
        require(bytes.size <= 4 * 1024 * 1024)
        val text = String(bytes, response.body.contentType()?.charset() ?: StandardCharsets.UTF_8)
        JSONObject().put("status", response.code).put("statusText", response.message)
            .put("responseText", text).put("response", text).put("finalUrl", url.toString())
    }
}
