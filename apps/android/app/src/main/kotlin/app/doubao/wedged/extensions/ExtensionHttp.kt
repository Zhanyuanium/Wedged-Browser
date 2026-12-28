package app.doubao.wedged.extensions

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

internal fun restrictedClient() = OkHttpClient.Builder()
    .followRedirects(false)
    .followSslRedirects(false)
    .callTimeout(25, TimeUnit.SECONDS)
    .build()

private val strippedProbeHeaders = setOf(
    "content-security-policy",
    "content-security-policy-report-only",
    "content-length",
    "content-encoding",
    "transfer-encoding",
)

private val forwardedRuffleRequestHeaders = setOf(
    "accept",
    "accept-language",
    "user-agent",
    "cookie",
    "referer",
)

private val meta = Regex("""<meta\b(?:[^>"']|"[^"]*"|'[^']*')*>""", RegexOption.IGNORE_CASE)
private val policy = Regex(
    """\shttp-equiv\s*=\s*["']?content-security-policy(?:-report-only)?(?=[\s"'/>])""",
    RegexOption.IGNORE_CASE,
)

internal fun stripMeta(html: String) = meta.replace(html) { if (policy.containsMatchIn(it.value)) "" else it.value }

private fun isVirtualExtensionOrLocalHost(host: String): Boolean {
    val normalized = host.lowercase().trimEnd('.')
    return normalized.isEmpty() ||
        normalized == "wedged.local" ||
        normalized.endsWith(".wedged.local") ||
        normalized == "local.androidplatform.net" ||
        normalized.endsWith(".local.androidplatform.net")
}

/**
 * Matches [app.doubao.wedged.webview.Requests] document interception rules:
 * HTTPS only, default/443 port, no credentials/userInfo, and never a virtual host.
 */
internal fun isRuffleEligibleUrl(url: String): Boolean {
    if (!url.startsWith("https://")) return false
    val authority = url.removePrefix("https://")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    if (authority.isEmpty() || '@' in authority || authority.endsWith(':')) return false
    val parsed = url.toHttpUrlOrNull() ?: return false
    if (parsed.scheme != "https" || parsed.port != 443) return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    val rawHost = parsed.host.lowercase()
    if (rawHost.endsWith('.')) return false
    return !isVirtualExtensionOrLocalHost(rawHost)
}

internal fun canonicalHttpsOrigin(url: String): String {
    require(isRuffleEligibleUrl(url)) { "URL is not eligible for Ruffle CSP relaxation" }
    val parsed = requireNotNull(url.toHttpUrlOrNull())
    return parsed.newBuilder()
        .username("")
        .password("")
        .encodedPath("/")
        .query(null)
        .fragment(null)
        .build()
        .toString()
        .trimEnd('/')
}

internal fun canonicalUrlWithoutFragment(url: String): String? =
    url.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()?.toString()

internal data class HtmlProbe(
    val bytes: ByteArray,
    val charset: String,
    val headers: List<Pair<String, String>>,
)

internal data class SplitResponseHeaders(
    val setCookies: List<String>,
    val responseHeaders: Map<String, String>,
)

internal fun splitResponseHeaders(headers: List<Pair<String, String>>): SplitResponseHeaders {
    val setCookies = mutableListOf<String>()
    val canonicalNames = LinkedHashMap<String, String>()
    val mergedValues = LinkedHashMap<String, MutableList<String>>()
    for ((name, value) in headers) {
        if (name.equals("Set-Cookie", ignoreCase = true)) {
            setCookies += value
        } else {
            val lower = name.lowercase()
            val canonical = canonicalNames.getOrPut(lower) { name }
            mergedValues.getOrPut(canonical) { mutableListOf() } += value
        }
    }
    val responseHeaders = mergedValues.mapValues { (_, values) -> values.joinToString(", ") }
    return SplitResponseHeaders(setCookies = setCookies, responseHeaders = responseHeaders)
}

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
        val headers = buildList {
            for (i in 0 until response.headers.size) {
                val name = response.headers.name(i)
                if (name.lowercase() !in strippedProbeHeaders) {
                    add(name to response.headers.value(i))
                }
            }
        }
        return HtmlProbe(stripMeta(String(bytes, charset)).toByteArray(charset), charset.name(), headers)
    }
}

internal data class RufflePayload(
    val mimeType: String,
    val charset: String,
    val responseHeaders: Map<String, String>,
    val bytes: ByteArray,
)

internal fun ruffleProbe(
    client: OkHttpClient,
    method: String,
    isForMainFrame: Boolean,
    url: String,
    requestHeaders: Map<String, String>,
    cookieSink: (url: String, cookie: String) -> Unit,
): RufflePayload? {
    if (method != "GET" || !isForMainFrame || !isRuffleEligibleUrl(url)) return null
    if (requestHeaders.any { (key, value) ->
            key.equals("Range", ignoreCase = true) ||
                (key.equals("Accept", ignoreCase = true) && !value.contains("text/html", ignoreCase = true))
        }
    ) return null
    return runCatching {
        val builder = Request.Builder().url(url)
        for ((key, value) in requestHeaders) {
            if (key.lowercase() in forwardedRuffleRequestHeaders) {
                builder.header(key, value)
            }
        }
        val result = probe(client, builder.build()) ?: return null
        val split = splitResponseHeaders(result.headers)
        for (cookie in split.setCookies) {
            cookieSink(url, cookie)
        }
        RufflePayload(
            mimeType = "text/html",
            charset = result.charset,
            responseHeaders = split.responseHeaders,
            bytes = result.bytes,
        )
    }.getOrNull()
}

internal fun ruffle(
    client: OkHttpClient,
    request: WebResourceRequest,
    cookieSink: (url: String, cookie: String) -> Unit = { url, cookie ->
        CookieManager.getInstance().setCookie(url, cookie)
    },
): WebResourceResponse? {
    if (request.method != "GET") return null
    if (!request.isForMainFrame) return null
    val payload = ruffleProbe(
        client = client,
        method = request.method,
        isForMainFrame = request.isForMainFrame,
        url = request.url.toString(),
        requestHeaders = request.requestHeaders,
        cookieSink = cookieSink,
    ) ?: return null
    return WebResourceResponse(
        payload.mimeType,
        payload.charset,
        200,
        "OK",
        payload.responseHeaders,
        ByteArrayInputStream(payload.bytes),
    )
}

internal fun hostAllowed(pattern: String, url: HttpUrl): Boolean {
    if (pattern == "<all_urls>") return true
    val scheme = pattern.substringBefore("://")
    if (scheme != "*" && scheme != url.scheme) return false
    val rule = pattern.substringAfter("://", "").substringBefore('/').lowercase()
    return rule == "*" || url.host == rule || rule.startsWith("*.") &&
        (url.host == rule.drop(2) || url.host.endsWith(rule.drop(1)))
}

internal fun fetch(client: OkHttpClient, data: JsonObject, hosts: List<String>, cssOnly: Boolean): JsonObject {
    val rawUrl = (data["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw IllegalArgumentException("Missing fetch url")
    val url = requireNotNull(rawUrl.toHttpUrlOrNull())
    require(url.username.isEmpty() && url.password.isEmpty() && hosts.any { hostAllowed(it, url) })
    val method = ((data["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "GET").uppercase()
    require(method in setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD") && (!cssOnly || method == "GET"))
    val builder = Request.Builder().url(url)
    if (!cssOnly) {
        data["headers"]?.takeUnless { it is JsonNull }?.jsonObject?.forEach { (key, element) ->
            val value = element.jsonPrimitive.contentOrNull ?: return@forEach
            if (key.lowercase() in setOf("accept", "accept-language", "content-type", "authorization") ||
                key.startsWith("X-", ignoreCase = true)
            ) {
                builder.header(key, value)
            }
        }
    }
    val payloadText = (data["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    val body = if (method in setOf("GET", "HEAD")) {
        null
    } else {
        payloadText.toRequestBody("text/plain".toMediaTypeOrNull())
    }
    return client.newCall(builder.method(method, body).build()).execute().use { response ->
        if (cssOnly) require(response.body.contentType()?.subtype == "css")
        val bytes = response.body.byteStream().readNBytes(4 * 1024 * 1024 + 1)
        require(bytes.size <= 4 * 1024 * 1024)
        val text = String(bytes, response.body.contentType()?.charset() ?: StandardCharsets.UTF_8)
        val rawHeaders = buildList {
            for (i in 0 until response.headers.size) {
                add(response.headers.name(i) to response.headers.value(i))
            }
        }
        val split = splitResponseHeaders(rawHeaders)
        val headerMap = buildJsonObject {
            for ((k, v) in split.responseHeaders) {
                put(k, v)
            }
            if (split.setCookies.isNotEmpty()) {
                put("Set-Cookie", split.setCookies.joinToString("\n"))
            }
        }
        val rawHeaderLines = rawHeaders.joinToString("\r\n") { (name, value) -> "$name: $value" }
        buildJsonObject {
            put("status", response.code)
            put("statusText", response.message)
            put("responseHeaders", rawHeaderLines)
            put("headers", headerMap)
            put("responseText", text)
            put("response", text)
            put("finalUrl", url.toString())
        }
    }
}
