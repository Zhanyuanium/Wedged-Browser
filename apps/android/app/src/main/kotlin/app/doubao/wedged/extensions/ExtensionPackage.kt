package app.doubao.wedged.extensions

import android.webkit.MimeTypeMap
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import app.doubao.wedged.core.GetHandler
import app.doubao.wedged.core.InstalledExtensionInfo
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.localfiles.contentType
import app.doubao.wedged.localfiles.relativePath
import app.doubao.wedged.localfiles.validSegment
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val BACKGROUND_DOCUMENT_PATH = "_wedged_background.html"

internal data class ScriptPlan(
    val code: String,
    val matches: List<String>,
    val excludes: List<String>,
    val frames: Boolean,
    val timing: String,
    val pageWorld: Boolean,
    val grants: Set<String>,
    val connections: List<String>,
    val userMatches: List<String>,
    val matchAboutBlank: Boolean = false,
)

internal data class UserscriptEntry(
    val path: String,
    val contentScriptIndex: Int,
    val world: String,
    val metadata: Map<String, List<String>>,
)

internal fun isHostPattern(pattern: String): Boolean =
    pattern == "<all_urls>" ||
        pattern.startsWith("https://") ||
        pattern.startsWith("http://") ||
        pattern.startsWith("*://")

internal fun normalizeRunAt(raw: String?): String? = when (raw?.trim()?.replace('-', '_')) {
    "document_start" -> "document_start"
    "document_end" -> "document_end"
    "document_idle" -> "document_idle"
    else -> null
}

internal fun encodeUrlPath(path: String): String =
    path.split('/').joinToString("/") { segment ->
        URLEncoder.encode(segment, StandardCharsets.UTF_8)
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%24", "$")
            .replace("%26", "&")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%2A", "*")
            .replace("%2B", "+")
            .replace("%2C", ",")
            .replace("%3A", ":")
            .replace("%3B", ";")
            .replace("%3D", "=")
            .replace("%40", "@")
            .replace("%7E", "~")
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

internal fun missing() = WebResourceResponse("text/plain", null, 404, "Not Found", emptyMap(), null)
internal fun html(source: String) = WebResourceResponse("text/html", "utf-8", source.byteInputStream())

private fun JsonObject.requiredString(key: String): String {
    val primitive = this[key] as? JsonPrimitive ?: throw IllegalArgumentException("Missing string field: $key")
    require(primitive.isString) { "Expected string field: $key" }
    return primitive.content
}

private fun JsonObject.optionalString(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw IllegalArgumentException("Invalid string field: $key")
    require(primitive.isString) { "Expected string field: $key" }
    return primitive.content
}

private fun JsonObject.requiredInt(key: String): Int {
    val primitive = this[key] as? JsonPrimitive ?: throw IllegalArgumentException("Missing integer field: $key")
    require(!primitive.isString) { "Expected integer field: $key" }
    return primitive.int
}

private fun JsonObject.optionalBoolean(key: String): Boolean? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: throw IllegalArgumentException("Invalid boolean field: $key")
    return primitive.booleanOrNull ?: throw IllegalArgumentException("Expected boolean field: $key")
}

private fun JsonObject.stringList(key: String): List<String> {
    val element = this[key] ?: return emptyList()
    if (element is JsonNull) return emptyList()
    val array = element as? JsonArray ?: throw IllegalArgumentException("Expected array field: $key")
    return array.map { item ->
        val primitive = item as? JsonPrimitive ?: throw IllegalArgumentException("Expected string item in $key")
        require(primitive.isString) { "Expected string item in $key" }
        primitive.content
    }
}

internal fun extensionMime(path: String, fallback: String?) = when (path.substringAfterLast('.').lowercase()) {
    "config", "drconf" -> "text/plain"
    else -> contentType(path, fallback)
}

internal class ExtensionPackage(val info: InstalledExtensionInfo, locale: Locale = Locale.getDefault()) {
    val id: String = info.extensionId
    val domain: String = "$id.ext.wedged.local"
    val origin: String = "https://$domain"
    val world: String = "extension.$id"
    private val root: File = File(info.unpackedDir).canonicalFile

    internal fun assetFile(path: String): File {
        require(path.split('/').all(::validSegment)) { "Unsafe extension asset path: $path" }
        return File(root, path).canonicalFile.also {
            require(it.toPath().startsWith(root.toPath()) && it.isFile) {
                "Extension asset missing or outside package root: $path"
            }
        }
    }

    private fun normalizeManifestAssetPath(raw: String): String {
        val normalized = raw.removePrefix("/")
        assetFile(normalized)
        return normalized
    }

    init {
        require(info.targetProfile == "AndroidIsolated" && id.matches(Regex("[a-p]{32}")))
    }

    private val summary: JsonObject =
        Json.parseToJsonElement(assetFile("_wedged_android.json").readText()).jsonObject.also {
            require(it.requiredString("extension_id") == id) { "Mismatched extension_id in _wedged_android.json" }
            val summaryOrigin = it.requiredString("origin")
            require(summaryOrigin == "$origin/" || summaryOrigin == origin) {
                "Mismatched extension origin in _wedged_android.json"
            }
        }

    val manifestVersion: Int = summary.requiredInt("manifest_version").also {
        require(it == 2 || it == 3) { "Unsupported manifest_version: $it" }
    }
    val name: String = summary.requiredString("name").also { require(it.isNotBlank()) }
    val version: String = summary.requiredString("version").also { require(it.isNotBlank()) }
    val description: String = summary.optionalString("description") ?: info.description
    val permissions: List<String> = summary.stringList("permissions")
    val hosts: List<String> = (
        summary.stringList("host_permissions") +
            permissions.filter(::isHostPattern)
        ).distinct()

    val manifest: JsonObject = if (File(root, "manifest.json").isFile) {
        Json.parseToJsonElement(assetFile("manifest.json").readText()).jsonObject
    } else {
        JsonObject(summary.filterKeys { it !in setOf("extension_id", "origin", "background_module", "userscripts") })
    }

    val messages: JsonObject = run {
        val translations = linkedMapOf<String, JsonElement>()
        val locales = listOfNotNull(
            if (locale.country.isNotEmpty()) "${locale.language}_${locale.country}" else null,
            locale.language, manifest.optionalString("default_locale"), "en",
        ).distinct()
        for (language in locales) {
            if (!language.matches(Regex("[a-zA-Z0-9_-]+"))) continue
            val path = "_locales/$language/messages.json"
            if (!File(root, path).isFile) continue
            val file = assetFile(path)
            if (file.length() > 2L * 1024 * 1024) continue
            val entries = runCatching {
                Json.parseToJsonElement(file.readText().removePrefix("\uFEFF")).jsonObject
            }.getOrNull() ?: continue
            for ((key, value) in entries) {
                if (value is JsonObject && value["message"] is JsonPrimitive) {
                    translations.putIfAbsent(key.lowercase(), value)
                }
            }
        }
        JsonObject(translations)
    }

    val defaultPopupPath: String? = sequenceOf(
        summary["action"], manifest["action"], manifest["browser_action"],
    ).mapNotNull { (it as? JsonObject)?.optionalString("default_popup") }
        .firstOrNull { it.isNotEmpty() }?.let(::normalizeManifestAssetPath)

    private val backgroundObject: JsonObject? = summary["background"]
        ?.takeUnless { it is JsonNull }
        ?.jsonObject
        ?.also { bg ->
            bg.optionalString("service_worker")?.takeIf { it.isNotEmpty() }?.let(::normalizeManifestAssetPath)
            bg.stringList("scripts").forEach(::normalizeManifestAssetPath)
        }

    val backgroundModule: String? = summary.optionalString("background_module")
        ?.takeIf { it.isNotEmpty() }
        ?.also(::assetFile)

    val backgroundPage: String? = if (backgroundModule == null) {
        backgroundObject?.optionalString("page")
            ?.takeIf { it.isNotEmpty() }
            ?.let(::normalizeManifestAssetPath)
    } else {
        null
    }

    val backgroundEntryPath: String?
        get() = if (backgroundModule != null) BACKGROUND_DOCUMENT_PATH else backgroundPage

    val hasBackground: Boolean
        get() = backgroundEntryPath != null

    internal fun backgroundDocumentHtml(): String? {
        val modulePath = backgroundModule ?: return null
        assetFile(modulePath)
        val encoded = encodeUrlPath(modulePath)
        return """<!doctype html><script type="module">import { start } from '/$encoded'; start();</script>"""
    }

    internal val userscripts: List<UserscriptEntry> = buildList {
        val contentCount = summary["content_scripts"]?.takeUnless { it is JsonNull }?.jsonArray?.size ?: 0
        val entries = summary["userscripts"]?.takeUnless { it is JsonNull }?.jsonArray ?: return@buildList
        for (item in entries) {
            val obj = item.jsonObject
            val path = obj.requiredString("path").also(::assetFile)
            val index = obj.requiredInt("content_script_index")
            require(index in 0 until contentCount) { "Userscript content_script_index out of bounds: $index" }
            val scriptWorld = obj.requiredString("world")
            require(scriptWorld == "MAIN" || scriptWorld == "ISOLATED") { "Invalid userscript world: $scriptWorld" }
            val metaElement = obj["metadata"]?.takeUnless { it is JsonNull }?.jsonObject
                ?: throw IllegalArgumentException("Missing userscript metadata for $path")
            val metadata = buildMap<String, List<String>> {
                for ((key, value) in metaElement) {
                    val values = value.jsonArray.map { v ->
                        val primitive = v.jsonPrimitive
                        require(primitive.isString) { "Expected string metadata value for @$key" }
                        primitive.content
                    }
                    put(key.lowercase(), values)
                }
            }
            add(UserscriptEntry(path = path, contentScriptIndex = index, world = scriptWorld, metadata = metadata))
        }
        require(distinctBy { it.contentScriptIndex to it.path }.size == size) {
            "Duplicate userscript entry in _wedged_android.json"
        }
    }

    val declaredScripts = (summary["content_scripts"] as? JsonArray).orEmpty()
        .flatMap { it.jsonObject.stringList("js") }.map { it.removePrefix("/") }.toSet()

    val scripts: List<ScriptPlan> = buildList {
        val entries = summary["content_scripts"]?.takeUnless { it is JsonNull }?.jsonArray ?: return@buildList
        for (index in entries.indices) {
            val entry = entries[index].jsonObject
            val manifestMatches = entry.stringList("matches")
            require(manifestMatches.isNotEmpty()) { "content_scripts[$index].matches must not be empty" }
            originRules(manifestMatches)
            val manifestExcludes = entry.stringList("exclude_matches")
            val allFrames = entry.optionalBoolean("all_frames") ?: false
            val matchBlank = entry.optionalBoolean("match_about_blank") ?: false
            val manifestTiming = normalizeRunAt(entry.optionalString("run_at")) ?: "document_idle"
            val manifestWorld = entry.optionalString("world") ?: "ISOLATED"
            require(manifestWorld == "MAIN" || manifestWorld == "ISOLATED") {
                "Unsupported content_scripts[$index].world: $manifestWorld"
            }

            val cssPaths = entry.stringList("css").map(::normalizeManifestAssetPath)
            val jsPaths = entry.stringList("js").map(::normalizeManifestAssetPath)

            val indexedUserscripts = userscripts.filter { it.contentScriptIndex == index }
            require(indexedUserscripts.all { it.path in jsPaths }) {
                "Userscript path must be declared in content_scripts[$index].js"
            }
            val userscriptsByPath = indexedUserscripts.associateBy { it.path }

            if (cssPaths.isNotEmpty()) {
                val css = cssPaths.joinToString("\n") { assetFile(it).readText() }
                if (css.isNotEmpty()) {
                    val style = """
                        (()=>{const add=()=>{const s=document.createElement('style');s.textContent=${JsonPrimitive(css)};
                        document.documentElement.append(s)};
                        if(document.documentElement)add();else document.addEventListener('DOMContentLoaded',add,{once:true})})();
                    """.trimIndent()
                    add(
                        ScriptPlan(
                            code = style,
                            matches = manifestMatches,
                            excludes = manifestExcludes,
                            frames = allFrames,
                            matchAboutBlank = matchBlank,
                            timing = "document_start",
                            pageWorld = false,
                            grants = emptySet(),
                            connections = emptyList(),
                            userMatches = emptyList(),
                        ),
                    )
                }
            }

            val plainBuffer = mutableListOf<String>()
            fun flushPlainScripts() {
                if (plainBuffer.isEmpty()) return
                val source = plainBuffer.joinToString("\n;\n") { assetFile(it).readText() }
                plainBuffer.clear()
                if (source.isNotEmpty()) {
                    add(
                        ScriptPlan(
                            code = source,
                            matches = manifestMatches,
                            excludes = manifestExcludes,
                            frames = allFrames,
                            matchAboutBlank = matchBlank,
                            timing = manifestTiming,
                            pageWorld = manifestWorld == "MAIN",
                            grants = emptySet(),
                            connections = emptyList(),
                            userMatches = emptyList(),
                        ),
                    )
                }
            }

            for (jsPath in jsPaths) {
                val userscript = userscriptsByPath[jsPath]
                if (userscript == null) {
                    plainBuffer += jsPath
                } else {
                    flushPlainScripts()
                    val source = assetFile(userscript.path).readText()
                    if (source.isNotEmpty()) {
                        val meta = userscript.metadata
                        val pageWorld = userscript.world == "MAIN"
                        val timing = normalizeRunAt(meta["run-at"]?.firstOrNull()) ?: manifestTiming
                        val excludes = (manifestExcludes + meta["exclude-match"].orEmpty()).distinct()
                        val grants = if (pageWorld) {
                            emptySet()
                        } else {
                            meta["grant"].orEmpty().filterNot { it.equals("none", ignoreCase = true) }.toSet()
                        }
                        val connections = if (pageWorld) emptyList() else meta["connect"].orEmpty()
                        val userMatches = meta["match"].orEmpty()
                        add(
                            ScriptPlan(
                                code = source,
                                matches = manifestMatches,
                                excludes = excludes,
                                frames = allFrames,
                                matchAboutBlank = matchBlank,
                                timing = timing,
                                pageWorld = pageWorld,
                                grants = grants,
                                connections = connections,
                                userMatches = userMatches,
                            ),
                        )
                    }
                }
            }
            flushPlainScripts()
        }
    }

    private val accessible: List<Regex> = buildList {
        if (!File(root, "manifest.json").isFile) return@buildList
        val entries = manifest["web_accessible_resources"]?.takeUnless { it is JsonNull }?.jsonArray
            ?: return@buildList
        for (entry in entries) {
            val patterns = when (entry) {
                is JsonPrimitive -> if (entry.isString) listOf(entry.content) else emptyList()
                is JsonObject -> entry.stringList("resources")
                else -> emptyList()
            }
            for (pattern in patterns) {
                val clean = pattern.removePrefix("/")
                add(Regex(clean.split("*").joinToString(".*") { Regex.escape(it) }))
            }
        }
    }

    internal fun requestedAsset(path: String, publicOnly: Boolean): File? {
        if (publicOnly && accessible.none { it.matches(path) }) return null
        return assetFile(path)
    }

    fun assets(role: SurfaceRole, current: () -> Boolean, ownsPage: () -> Boolean): GetHandler {
        val loader = WebViewAssetLoader.Builder().setDomain(domain).addPathHandler("/") { path ->
            if (role == SurfaceRole.ExtensionBackground && path == BACKGROUND_DOCUMENT_PATH) {
                val doc = backgroundDocumentHtml() ?: return@addPathHandler missing()
                return@addPathHandler html(doc)
            }
            val publicOnly = role == SurfaceRole.Tab && !ownsPage()
            val file = requestedAsset(path, publicOnly) ?: return@addPathHandler missing()
            val mime = extensionMime(path, MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension))
            val headers = mutableMapOf(
                "Content-Security-Policy" to
                    "script-src 'self' 'wasm-unsafe-eval'; object-src 'none'; base-uri 'none'",
            )
            if (publicOnly) headers["Access-Control-Allow-Origin"] = "*"
            WebResourceResponse(mime, null, 200, "OK", headers, file.inputStream())
        }.build()
        return GetHandler { request ->
            if (request.method != "GET") return@GetHandler null
            val url = request.url
            if (!current() || url.scheme != "https" || url.authority != domain ||
                relativePath(url.encodedPath.orEmpty()) == null
            ) return@GetHandler missing()
            runCatching { loader.shouldInterceptRequest(url) }.getOrNull() ?: missing()
        }
    }
}
