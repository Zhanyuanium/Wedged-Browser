package app.doubao.wedged.extensions

import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import app.doubao.wedged.core.*
import app.doubao.wedged.localfiles.contentType
import app.doubao.wedged.localfiles.relativePath
import app.doubao.wedged.localfiles.validSegment
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray?.strings() = if (this == null) emptyList() else List(length()) { getString(it) }

internal data class ScriptPlan(
    val code: String, val matches: List<String>, val excludes: List<String>, val frames: Boolean,
    val timing: String, val pageWorld: Boolean, val grants: Set<String>, val connections: List<String>, val userMatches: List<String>,
)

internal fun metadata(code: String): Map<String, List<String>> {
    val header = code.substringAfter("// ==UserScript==", "").substringBefore("// ==/UserScript==", "")
    return Regex("""(?m)^\s*//\s*@([\w-]+)\s+([^\r\n]+)""").findAll(header)
        .groupBy({ it.groupValues[1] }, { it.groupValues[2].trim() })
}

internal fun originRules(patterns: List<String>): Set<String> {
    val rules = mutableSetOf<String>()
    for (pattern in patterns) {
        if (pattern == "<all_urls>") return setOf("*")
        val host = pattern.substringAfter("://", "").substringBefore("/")
        if (host == "*") return setOf("*")
        require(host.isNotBlank())
        for (scheme in listOf("https", "http")) {
            if (pattern.startsWith("$scheme://") || pattern.startsWith("*://")) {
                rules += "$scheme://$host"
                if (host.startsWith("*.")) rules += "$scheme://${host.drop(2)}"
            }
        }
    }
    require(rules.isNotEmpty())
    return rules
}

internal fun originOf(url: String) = url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore('/')

internal fun missing() = WebResourceResponse("text/plain", null, 404, "Not Found", emptyMap(), null)
internal fun html(source: String) = WebResourceResponse("text/html", "utf-8", source.byteInputStream())

internal class ExtensionPackage(val info: InstalledExtensionInfo) {
    val id = info.extensionId
    val domain = "$id.ext.wedged.local"
    val origin = "https://$domain"
    val world = "extension.$id"
    private val root = File(info.unpackedDir).canonicalFile
    private fun asset(path: String): File {
        require(path.split('/').all(::validSegment))
        return File(root, path).canonicalFile.also { require(it.toPath().startsWith(root.toPath()) && it.isFile) }
    }

    init {
        require(info.targetProfile == "AndroidIsolated" && id.matches(Regex("[a-p]{32}")))
    }
    private val manifest = JSONObject(asset("_wedged_android.json").readText()).also {
        require(it.getString("extension_id") == id && it.getInt("manifest_version") == 3)
    }
    val permissions = manifest.optJSONArray("permissions").strings()
    val hosts = manifest.optJSONArray("host_permissions").strings()
    val worker = manifest.optJSONObject("background")?.optString("service_worker")?.takeIf { it.isNotBlank() }
    private val module = manifest.optJSONObject("background")?.optString("type") == "module"
    val scripts = buildList {
        val entries = manifest.optJSONArray("content_scripts") ?: JSONArray()
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val css = entry.optJSONArray("css").strings().joinToString("\n") { asset(it).readText() }
            val source = entry.optJSONArray("js").strings().joinToString("\n;\n") { asset(it).readText() }
            val meta = metadata(source)
            val runAt = meta["run-at"]?.firstOrNull()?.replace('-', '_') ?: entry.optString("run_at", "document_idle")
            val matches = entry.getJSONArray("matches").strings()
            val userscriptMatches = meta["match"]
            val style = if (css.isEmpty()) "" else """
                (()=>{const add=()=>{const s=document.createElement('style');s.textContent=${JSONObject.quote(css)};
                document.documentElement.append(s)};
                if(document.documentElement)add();else document.addEventListener('DOMContentLoaded',add,{once:true})})();
            """
            val plan = ScriptPlan(source, matches, entry.optJSONArray("exclude_matches").strings() +
                meta["exclude-match"].orEmpty(), entry.optBoolean("all_frames"), runAt,
                meta["inject-into"]?.firstOrNull() in setOf("page", "main") || entry.optString("world") == "MAIN",
                meta["grant"].orEmpty().toSet(), meta["connect"].orEmpty(), userscriptMatches.orEmpty())
            if (style.isNotEmpty()) add(plan.copy(code = style, timing = "document_start", pageWorld = false,
                grants = emptySet()))
            if (source.isNotEmpty()) add(plan)
        }
    }

    private val accessible = buildList {
        val entries = JSONObject(asset("manifest.json").readText()).optJSONArray("web_accessible_resources")
            ?: return@buildList
        for (i in 0 until entries.length()) {
            entries.optJSONObject(i)?.optJSONArray("resources").strings().forEach { path ->
                add(Regex(path.split("*").joinToString(".*") { Regex.escape(it) }))
            }
        }
    }

    fun assets(role: SurfaceRole, current: () -> Boolean): GetHandler {
        val loader = WebViewAssetLoader.Builder().setDomain(domain).addPathHandler("/") { path ->
            if (role == SurfaceRole.Tab && accessible.none { it.matches(path) }) return@addPathHandler missing()
            if (role == SurfaceRole.ExtensionBackground && path == "_wedged_background.html") {
                val file = requireNotNull(worker)
                asset(file)
                val type = if (module) "type=module" else ""
                return@addPathHandler html("""<!doctype html><script $type src="/${android.net.Uri.encode(file, "/")}"></script>""")
            }
            val file = asset(path)
            val mime = contentType(path, MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension))
            val headers = mutableMapOf("Content-Security-Policy" to
                "script-src 'self' 'wasm-unsafe-eval'; object-src 'none'; base-uri 'none'")
            if (role == SurfaceRole.Tab) headers["Access-Control-Allow-Origin"] = "*"
            WebResourceResponse(mime, null, 200, "OK", headers, file.inputStream())
        }.build()
        return GetHandler { request ->
            if (request.method != "GET") return@GetHandler null
            val url = request.url
            if (!current() || url.scheme != "https" || url.authority != domain ||
                relativePath(url.encodedPath.orEmpty()) == null) return@GetHandler missing()
            runCatching { loader.shouldInterceptRequest(url) }.getOrNull() ?: missing()
        }
    }
}
