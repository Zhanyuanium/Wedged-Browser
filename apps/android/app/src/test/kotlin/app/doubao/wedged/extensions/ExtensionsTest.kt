package app.doubao.wedged.extensions

import android.content.SharedPreferences
import app.doubao.wedged.BuildConfig
import app.doubao.wedged.core.AdblockSummary
import app.doubao.wedged.core.BrowserViewModel
import app.doubao.wedged.core.CoreService
import app.doubao.wedged.core.InstalledExtensionInfo
import app.doubao.wedged.core.Space
import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.TabMemoryTier
import app.doubao.wedged.core.TabNode
import app.doubao.wedged.core.WebViewLease
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

class ExtensionsTest {
    private val sampleId = "abcdefghijklmnopabcdefghijklmnop"

    private fun withTempExtensionDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("wedged-ext-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun writeAsset(root: File, relative: String, content: String) {
        val target = File(root, relative)
        target.parentFile?.mkdirs()
        target.writeText(content)
    }

    private fun extensionInfo(
        root: File,
        id: String = sampleId,
        name: String = "Sample Ext",
        version: String = "1.0.0",
        description: String = "Sample description",
        popup: String? = null,
        hasBackground: Boolean = true,
    ) = InstalledExtensionInfo(
        extensionId = id,
        name = name,
        version = version,
        description = description,
        enabled = true,
        unpackedDir = root.absolutePath,
        defaultPopupPath = popup,
        iconPath = null,
        hasBackground = hasBackground,
        targetProfile = "AndroidIsolated",
    )

    @Test fun acquisitionExposesUnifiedNonUiContractAcrossVariants() {
        assertEquals(BuildConfig.DIRECT_DIST, ExtensionAcquisition.supportsRemoteInstall)
        assertNotEquals(BuildConfig.STORE_COMPLIANT, ExtensionAcquisition.supportsRemoteInstall)
        assertArrayEquals(
            arrayOf("application/zip", "application/x-chrome-extension", "application/octet-stream"),
            ExtensionAcquisition.PACKAGE_MIME_TYPES,
        )
        val methods = ExtensionAcquisition::class.java.declaredMethods
        val methodNames = methods.map { it.name }
        val fieldNames = ExtensionAcquisition::class.java.declaredFields.map { it.name }
        assertTrue("picker" in methodNames)
        assertTrue("installRemote" in methodNames)
        assertFalse("localOnly" in fieldNames)
        assertFalse("getLocalOnly" in methodNames)
        assertFalse("installFromChromeWebStore" in methodNames)
        assertTrue(methods.none { it.name.contains("AdditionalSources") })
        assertTrue(methods.none { m -> m.parameterTypes.any { it.name.startsWith("androidx.compose.") } })

        if (BuildConfig.STORE_COMPLIANT) {
            assertTrue(
                ExtensionAcquisition::class.java.declaredFields.none {
                    it.type.name.startsWith("okhttp3.")
                },
            )
            assertThrows(UnsupportedOperationException::class.java) {
                runBlocking {
                    ExtensionAcquisition.installRemote(sampleId) { _, _ ->
                        error("stage callback must not be invoked in storeCompliant")
                    }
                }
            }
        } else {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    ExtensionAcquisition.installRemote("InvalidId") { _, _ ->
                        error("stage callback must not be invoked for invalid ID")
                    }
                }
            }
        }
    }

    @Test fun consumesWedgedAndroidJsonBackgroundModuleAndStructuredUserscripts() = withTempExtensionDir { dir ->
        writeAsset(
            dir,
            "_wedged_android_bg.mjs",
            """
            export const extensionId = "$sampleId";
            export async function start() { await import("./bg.js"); }
            """.trimIndent(),
        )
        writeAsset(dir, "bg.js", "console.log('bg');")
        writeAsset(dir, "ui/popup.html", "<!doctype html><p>Popup</p>")
        writeAsset(dir, "styles/site.css", "body { background: transparent; }")
        writeAsset(dir, "scripts/user.js", "GM_setValue('k', 'v');")
        writeAsset(dir, "scripts/plain.js", "document.body.dataset.ready = '1';")
        writeAsset(
            dir,
            "manifest.json",
            """{"name":"Sample Ext","version":"1.2.0","manifest_version":3}""",
        )
        writeAsset(
            dir,
            "_wedged_android.json",
            """
            {
              "extension_id": "$sampleId",
              "origin": "https://$sampleId.ext.wedged.local/",
              "manifest_version": 3,
              "name": "Sample Ext",
              "version": "1.2.0",
              "description": "Structured Android summary",
              "background": { "service_worker": "bg.js", "type": "module" },
              "background_module": "_wedged_android_bg.mjs",
              "userscripts": [
                {
                  "path": "scripts/user.js",
                  "content_script_index": 0,
                  "world": "ISOLATED",
                  "metadata": {
                    "grant": ["GM_setValue", "GM_getValue"],
                    "match": ["https://app.example.com/*"],
                    "run-at": ["document-start"],
                    "connect": ["api.example.com"]
                  }
                }
              ],
              "content_scripts": [
                {
                  "matches": ["https://*.example.com/*"],
                  "exclude_matches": ["https://auth.example.com/*"],
                  "css": ["styles/site.css"],
                  "js": ["scripts/user.js", "scripts/plain.js"],
                  "run_at": "document_end",
                  "all_frames": true
                }
              ],
              "permissions": ["storage", "tabs"],
              "host_permissions": ["https://*.example.com/*"],
              "action": { "default_popup": "ui/popup.html" }
            }
            """.trimIndent(),
        )

        val pkg = ExtensionPackage(extensionInfo(dir, version = "1.2.0", popup = "ui/popup.html"))
        assertEquals(3, pkg.manifestVersion)
        assertEquals("Sample Ext", pkg.name)
        assertEquals("1.2.0", pkg.version)
        assertEquals("Structured Android summary", pkg.description)
        assertEquals("ui/popup.html", pkg.defaultPopupPath)
        assertEquals(listOf("storage", "tabs"), pkg.permissions)
        assertEquals(listOf("https://*.example.com/*"), pkg.hosts)
        assertEquals("_wedged_android_bg.mjs", pkg.backgroundModule)
        assertTrue(pkg.hasBackground)
        assertEquals("_wedged_background.html", pkg.backgroundEntryPath)
        assertEquals(
            """<!doctype html><script type="module">import { start } from '/_wedged_android_bg.mjs'; start();</script>""",
            pkg.backgroundDocumentHtml(),
        )

        assertEquals(3, pkg.scripts.size)
        val cssPlan = pkg.scripts[0]
        val userPlan = pkg.scripts[1]
        val plainPlan = pkg.scripts[2]
        assertEquals("document_start", cssPlan.timing)
        assertFalse(cssPlan.pageWorld)
        assertTrue(cssPlan.grants.isEmpty())

        assertEquals("GM_setValue('k', 'v');", userPlan.code)
        assertEquals("document_start", userPlan.timing)
        assertFalse(userPlan.pageWorld)
        assertTrue(userPlan.frames)
        assertEquals(setOf("GM_setValue", "GM_getValue"), userPlan.grants)
        assertEquals(listOf("api.example.com"), userPlan.connections)
        assertEquals(listOf("https://app.example.com/*"), userPlan.userMatches)

        assertEquals("document.body.dataset.ready = '1';", plainPlan.code)
        assertEquals("document_end", plainPlan.timing)
        assertFalse(plainPlan.pageWorld)
        assertTrue(plainPlan.grants.isEmpty())
        assertTrue(plainPlan.userMatches.isEmpty())

        for (unsafe in listOf("../manifest.json", "/bg.js", "ui/../bg.js", "scripts/%2e%2e/bg.js", "ui\\popup.html")) {
            assertThrows(unsafe, IllegalArgumentException::class.java) { pkg.assetFile(unsafe) }
        }
    }

    @Test fun mv2AndMv3PackagesLoadBackgroundAndUserscriptsWithoutRegexParsing() = withTempExtensionDir { root ->
        // 1. MV3 package: userscript file has NO ==UserScript== comment, while plain JS has a decoy header.
        val mv3Dir = File(root, "mv3").apply { mkdirs() }
        writeAsset(mv3Dir, "_wedged_android_bg.mjs", "export async function start() {}")
        writeAsset(mv3Dir, "sw.js", "self.oninstall = () => {};")
        writeAsset(mv3Dir, "clean.js", "globalThis.structuredOnly = true;")
        writeAsset(
            mv3Dir,
            "decoy_plain.js",
            """
            // ==UserScript==
            // @grant GM_openInTab
            // @inject-into page
            // @run-at document-start
            // ==/UserScript==
            console.log('must stay plain isolated script');
            """.trimIndent(),
        )
        writeAsset(
            mv3Dir,
            "_wedged_android.json",
            """
            {
              "extension_id": "$sampleId",
              "origin": "https://$sampleId.ext.wedged.local/",
              "manifest_version": 3,
              "name": "MV3 Ext",
              "version": "3.0.0",
              "description": null,
              "background": { "service_worker": "sw.js" },
              "background_module": "_wedged_android_bg.mjs",
              "userscripts": [
                {
                  "path": "clean.js",
                  "content_script_index": 0,
                  "world": "ISOLATED",
                  "metadata": {
                    "grant": ["GM.xmlHttpRequest"],
                    "connect": ["cdn.example.org"],
                    "run-at": ["document-start"]
                  }
                }
              ],
              "content_scripts": [
                {
                  "matches": ["https://*.example.org/*"],
                  "js": ["clean.js", "decoy_plain.js"]
                }
              ],
              "permissions": [],
              "host_permissions": ["https://*.example.org/*"],
              "action": { "default_popup": null }
            }
            """.trimIndent(),
        )
        val mv3 = ExtensionPackage(extensionInfo(mv3Dir, name = "MV3 Ext", version = "3.0.0"))
        assertEquals(3, mv3.manifestVersion)
        assertEquals(2, mv3.scripts.size)
        val structured = mv3.scripts[0]
        assertTrue(structured.granted("xmlhttpRequest"))
        assertEquals(listOf("cdn.example.org"), structured.connections)
        assertEquals("document_start", structured.timing)
        assertFalse(structured.pageWorld)

        val decoy = mv3.scripts[1]
        assertTrue(decoy.grants.isEmpty())
        assertFalse(decoy.granted("openInTab"))
        assertFalse(decoy.pageWorld)
        assertEquals("document_idle", decoy.timing)

        // 2. MV2 package with background.scripts -> Rust generated _wedged_android_bg.mjs + host permission in permissions.
        val mv2ScriptsDir = File(root, "mv2-scripts").apply { mkdirs() }
        writeAsset(mv2ScriptsDir, "_wedged_android_bg.mjs", "export async function start() {}")
        writeAsset(mv2ScriptsDir, "bg1.js", "console.log(1);")
        writeAsset(mv2ScriptsDir, "bg2.js", "console.log(2);")
        writeAsset(mv2ScriptsDir, "legacy_user.js", "window.legacyRan = true;")
        writeAsset(
            mv2ScriptsDir,
            "_wedged_android.json",
            """
            {
              "extension_id": "$sampleId",
              "origin": "https://$sampleId.ext.wedged.local/",
              "manifest_version": 2,
              "name": "MV2 Scripts Ext",
              "version": "2.1.0",
              "description": "Legacy MV2 with background.scripts",
              "background": { "scripts": ["bg1.js", "bg2.js"], "persistent": false },
              "background_module": "_wedged_android_bg.mjs",
              "userscripts": [
                {
                  "path": "legacy_user.js",
                  "content_script_index": 0,
                  "world": "MAIN",
                  "metadata": { "run-at": ["document-end"] }
                }
              ],
              "content_scripts": [
                {
                  "matches": ["https://legacy.example/*"],
                  "js": ["legacy_user.js"]
                }
              ],
              "permissions": ["storage", "https://*.legacy.example/*"],
              "host_permissions": [],
              "action": { "default_popup": null }
            }
            """.trimIndent(),
        )
        val mv2Scripts = ExtensionPackage(extensionInfo(mv2ScriptsDir, name = "MV2 Scripts Ext", version = "2.1.0"))
        assertEquals(2, mv2Scripts.manifestVersion)
        assertEquals(listOf("https://*.legacy.example/*"), mv2Scripts.hosts)
        assertEquals("_wedged_android_bg.mjs", mv2Scripts.backgroundModule)
        assertEquals("_wedged_background.html", mv2Scripts.backgroundEntryPath)
        assertTrue(mv2Scripts.backgroundDocumentHtml()!!.contains("import { start } from '/_wedged_android_bg.mjs'; start();"))
        assertTrue(runtimeApi(mv2Scripts, "Wedged_mv2", null, "{}").contains("manifest_version:2"))
        assertTrue(mv2Scripts.scripts.single().pageWorld)
        assertEquals("document_end", mv2Scripts.scripts.single().timing)

        // 3. MV2 package with background.page and null background_module.
        val mv2PageDir = File(root, "mv2-page").apply { mkdirs() }
        writeAsset(mv2PageDir, "ui/bg.html", "<!doctype html><script src='bg.js'></script>")
        writeAsset(
            mv2PageDir,
            "_wedged_android.json",
            """
            {
              "extension_id": "$sampleId",
              "origin": "https://$sampleId.ext.wedged.local/",
              "manifest_version": 2,
              "name": "MV2 Page Ext",
              "version": "2.0.0",
              "description": "",
              "background": { "page": "/ui/bg.html", "persistent": false },
              "background_module": null,
              "userscripts": [],
              "content_scripts": [],
              "permissions": [],
              "host_permissions": [],
              "action": { "default_popup": null }
            }
            """.trimIndent(),
        )
        val mv2Page = ExtensionPackage(extensionInfo(mv2PageDir, name = "MV2 Page Ext", version = "2.0.0"))
        assertNull(mv2Page.backgroundModule)
        assertEquals("ui/bg.html", mv2Page.backgroundPage)
        assertTrue(mv2Page.hasBackground)
        assertEquals("ui/bg.html", mv2Page.backgroundEntryPath)
    }

    @Test fun structuredUserscriptWorldAndMetadataRespectManifestConstraints() = withTempExtensionDir { dir ->
        writeAsset(dir, "isolated.user.js", "GM_getValue('a');")
        writeAsset(dir, "main.user.js", "window.pageHook = true;")
        writeAsset(dir, "unlisted.user.js", "console.log('not in content_scripts');")
        writeAsset(
            dir,
            "_wedged_android.json",
            """
            {
              "extension_id": "$sampleId",
              "origin": "https://$sampleId.ext.wedged.local/",
              "manifest_version": 3,
              "name": "Constrained Userscripts",
              "version": "1.0.0",
              "description": "",
              "background": null,
              "background_module": null,
              "userscripts": [
                {
                  "path": "isolated.user.js",
                  "content_script_index": 0,
                  "world": "ISOLATED",
                  "metadata": {
                    "match": ["https://app.example.org/dashboard/*"],
                    "exclude-match": ["https://app.example.org/dashboard/raw/*"],
                    "grant": ["GM_getValue", "GM.xmlHttpRequest", "none"],
                    "connect": ["api.example.org", "unapproved.test"]
                  }
                },
                {
                  "path": "main.user.js",
                  "content_script_index": 0,
                  "world": "MAIN",
                  "metadata": {
                    "match": ["<all_urls>"],
                    "grant": ["GM_xmlhttpRequest", "GM_openInTab"],
                    "connect": ["*"]
                  }
                }
              ],
              "content_scripts": [
                {
                  "matches": ["https://*.example.org/*"],
                  "exclude_matches": ["https://admin.example.org/*"],
                  "js": ["isolated.user.js", "main.user.js"],
                  "all_frames": false
                }
              ],
              "permissions": [],
              "host_permissions": ["https://api.example.org/*"],
              "action": { "default_popup": null }
            }
            """.trimIndent(),
        )

        val pkg = ExtensionPackage(extensionInfo(dir, hasBackground = false))
        assertEquals(2, pkg.scripts.size)

        val isolated = pkg.scripts[0]
        assertFalse(isolated.pageWorld)
        assertFalse(isolated.frames)
        // Manifest matches remain authoritative; @match only narrows via userMatches.
        assertEquals(listOf("https://*.example.org/*"), isolated.matches)
        assertEquals(setOf("https://*.example.org", "https://example.org"), originRules(isolated.matches))
        assertEquals(listOf("https://app.example.org/dashboard/*"), isolated.userMatches)
        assertEquals(
            listOf("https://admin.example.org/*", "https://app.example.org/dashboard/raw/*"),
            isolated.excludes,
        )
        assertEquals(setOf("GM_getValue", "GM.xmlHttpRequest"), isolated.grants)
        assertTrue(isolated.granted("xmlhttpRequest"))
        assertFalse(isolated.granted("openInTab"))
        assertTrue(isolated.canConnect("api.example.org", "app.example.org"))
        assertFalse(isolated.canConnect("other.example.org", "app.example.org"))

        // Even when @connect lists unapproved.test, manifest host_permissions still block fetch().
        val unapprovedClient = restrictedClient().newBuilder().addInterceptor { error("Must not hit network") }.build()
        assertThrows(IllegalArgumentException::class.java) {
            fetch(
                unapprovedClient,
                buildJsonObject { put("url", "https://unapproved.test/secret") },
                pkg.hosts,
            )
        }

        val mainWorld = pkg.scripts[1]
        assertTrue(mainWorld.pageWorld)
        assertEquals(listOf("https://*.example.org/*"), mainWorld.matches)
        // MAIN world scripts never receive privileged GM grants or connections.
        assertTrue(mainWorld.grants.isEmpty())
        assertTrue(mainWorld.connections.isEmpty())
        assertFalse(mainWorld.granted("xmlhttpRequest"))
        assertFalse(mainWorld.granted("openInTab"))

        // Reject userscript entries whose path is not declared in the indexed content_scripts entry
        // or whose content_script_index is out of bounds.
        for ((badPath, badIndex) in listOf("unlisted.user.js" to 0, "isolated.user.js" to 3)) {
            writeAsset(
                dir,
                "_wedged_android.json",
                """
                {
                  "extension_id": "$sampleId",
                  "origin": "https://$sampleId.ext.wedged.local/",
                  "manifest_version": 3,
                  "name": "Bad Index",
                  "version": "1.0.0",
                  "description": "",
                  "background": null,
                  "background_module": null,
                  "userscripts": [
                    {
                      "path": "$badPath",
                      "content_script_index": $badIndex,
                      "world": "ISOLATED",
                      "metadata": {}
                    }
                  ],
                  "content_scripts": [
                    { "matches": ["https://*.example.org/*"], "js": ["isolated.user.js"] }
                  ],
                  "permissions": [],
                  "host_permissions": [],
                  "action": { "default_popup": null }
                }
                """.trimIndent(),
            )
            assertThrows(IllegalArgumentException::class.java) {
                ExtensionPackage(extensionInfo(dir, hasBackground = false))
            }
        }
    }

    @Test fun redirectsAreClosedWithoutReadingOrFollowing() {
        for (code in listOf(300, 301, 302, 303, 304, 307, 308, 399)) {
            var calls = 0
            var closed = false
            val body = object : ForwardingSource(Buffer()) {
                override fun read(sink: Buffer, byteCount: Long): Long = error("Redirect body consumed")
                override fun close() {
                    closed = true
                    super.close()
                }
            }.buffer().asResponseBody("text/html".toMediaType())
            val client = restrictedClient().newBuilder().addInterceptor { chain ->
                calls++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(code).message("Redirect").header("Location", "https://other.test/").body(body).build()
            }.build()
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
            assertNull(probe(client, Request.Builder().url("https://example.org/").build()))
            assertTrue(closed)
            assertEquals(1, calls)
        }
    }

    @Test fun cspRemovalIsLimitedToHtmlGet() {
        val html = """<meta charset=utf-8><META content="a > b" http-equiv='Content-Security-Policy'><p>Hello"""
        var calls = 0
        val client = restrictedClient().newBuilder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").header("Content-Security-Policy", "script-src 'none'")
                .header("X-Test", "kept").body(html.toResponseBody("text/html".toMediaType())).build()
        }.build()
        val request = Request.Builder().url("https://example.org/").build()
        assertNull(probe(client, request.newBuilder().head().build()))
        assertEquals(0, calls)
        val result = probe(client, request)!!
        assertEquals("<meta charset=utf-8><p>Hello", result.bytes.decodeToString())
        assertEquals(listOf("X-Test" to "kept"), result.headers)
    }

    @Test fun probeAndRufflePreserveMultiValueHeadersAndDeliverAllSetCookies() {
        val cookie1 = "sid=alpha; Path=/; HttpOnly; Secure"
        val cookie2 = "pref=dark; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/"
        val cookie3 = "csrf=token123; SameSite=Lax"
        val html = """<!doctype html><meta http-equiv="Content-Security-Policy" content="script-src 'none'"><p>Flash"""

        val client = restrictedClient().newBuilder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .addHeader("Set-Cookie", cookie1)
                .addHeader("set-cookie", cookie2)
                .addHeader("Set-Cookie", cookie3)
                .addHeader("Vary", "Accept-Encoding")
                .addHeader("vary", "User-Agent")
                .addHeader("Link", "<https://cdn.example.org/ruffle.wasm>; rel=preload")
                .addHeader("Link", "<https://cdn.example.org>; rel=preconnect")
                .addHeader("X-Single", "kept")
                .addHeader("Content-Security-Policy", "default-src 'none'")
                .addHeader("Content-Security-Policy-Report-Only", "default-src 'self'")
                .addHeader("Content-Encoding", "identity")
                .addHeader("Transfer-Encoding", "chunked")
                .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
                .build()
        }.build()

        val targetUrl = "https://games.example.org/arcade/index.html"
        val probed = probe(client, Request.Builder().url(targetUrl).build())!!
        assertEquals("<!doctype html><p>Flash", probed.bytes.decodeToString())
        assertEquals(
            listOf(
                "Set-Cookie" to cookie1,
                "set-cookie" to cookie2,
                "Set-Cookie" to cookie3,
                "Vary" to "Accept-Encoding",
                "vary" to "User-Agent",
                "Link" to "<https://cdn.example.org/ruffle.wasm>; rel=preload",
                "Link" to "<https://cdn.example.org>; rel=preconnect",
                "X-Single" to "kept",
            ),
            probed.headers,
        )

        val deliveredCookies = mutableListOf<Pair<String, String>>()
        val payload = ruffleProbe(
            client = client,
            method = "GET",
            isForMainFrame = true,
            url = targetUrl,
            requestHeaders = mapOf("Accept" to "text/html,application/xhtml+xml"),
            cookieSink = { url, cookie -> deliveredCookies += url to cookie },
        )!!
        assertEquals(
            listOf(
                targetUrl to cookie1,
                targetUrl to cookie2,
                targetUrl to cookie3,
            ),
            deliveredCookies,
        )
        assertFalse(payload.responseHeaders.keys.any { it.equals("Set-Cookie", ignoreCase = true) })
        assertEquals("Accept-Encoding, User-Agent", payload.responseHeaders["Vary"])
        assertEquals(
            "<https://cdn.example.org/ruffle.wasm>; rel=preload, <https://cdn.example.org>; rel=preconnect",
            payload.responseHeaders["Link"],
        )
        assertEquals("kept", payload.responseHeaders["X-Single"])

        // Verify fetch() also preserves multi-value headers without overwriting duplicates.
        val fetchResponse = fetch(
            client,
            buildJsonObject { put("url", targetUrl) },
            listOf("https://*.example.org/*"),
        )
        val rawHeaderText = fetchResponse.getValue("responseHeaders").jsonPrimitive.content
        assertTrue(rawHeaderText.contains("Set-Cookie: $cookie1"))
        assertTrue(rawHeaderText.contains("set-cookie: $cookie2"))
        assertTrue(rawHeaderText.contains("Set-Cookie: $cookie3"))
        val mergedHeaders = fetchResponse.getValue("headers").jsonObject
        assertEquals("Accept-Encoding, User-Agent", mergedHeaders.getValue("Vary").jsonPrimitive.content)
        assertEquals(
            listOf(cookie1, cookie2, cookie3).joinToString("\n"),
            mergedHeaders.getValue("Set-Cookie").jsonPrimitive.content,
        )
    }

    @Test fun ruffleEligibilityStrictlyMatchesHttpsWebViewRules() {
        val eligible = listOf(
            "https://example.com/" to "https://example.com",
            "https://example.com/flash/game.swf?x=1#stage" to "https://example.com",
            "https://example.com:443/index.html" to "https://example.com",
            "https://sub.arcade.example.org/play" to "https://sub.arcade.example.org",
        )
        for ((url, expectedOrigin) in eligible) {
            assertTrue(url, isRuffleEligibleUrl(url))
            assertEquals(expectedOrigin, canonicalHttpsOrigin(url))
        }

        val rejected = listOf(
            "http://example.com/",
            "http://example.com:443/",
            "HTTPS://example.com/",
            "https://example.com:8443/",
            "https://example.com:80/",
            "https://example.com:/",
            "https://user:pass@example.com/",
            "https://user@example.com/",
            "https://:pass@example.com/",
            "https://@example.com/",
            "https://$sampleId.ext.wedged.local/popup.html",
            "https://devtools.wedged.local/inspector.html",
            "https://background.wedged.local/",
            "https://wedged.local/",
            "https://project.local.androidplatform.net/index.html",
            "https://local.androidplatform.net/",
            "https://example.com./",
            "javascript:alert(1)",
            "file:///sdcard/index.html",
            "about:blank",
            "",
        )

        var networkCalls = 0
        val guardClient = restrictedClient().newBuilder().addInterceptor {
            networkCalls++
            error("Ineligible URL must not reach network")
        }.build()

        for (url in rejected) {
            assertFalse("Expected rejected: $url", isRuffleEligibleUrl(url))
            assertThrows("Expected origin failure: $url", IllegalArgumentException::class.java) {
                canonicalHttpsOrigin(url)
            }
            assertNull(
                ruffleProbe(
                    client = guardClient,
                    method = "GET",
                    isForMainFrame = true,
                    url = url,
                    requestHeaders = mapOf("Accept" to "text/html"),
                    cookieSink = { _, _ -> error("Cookie sink must not run") },
                ),
            )
        }
        assertEquals(0, networkCalls)

        // Also verify host pattern matching bounds.
        val pattern = "https://*.example.org/*"
        assertTrue(hostAllowed(pattern, "https://cdn.example.org/s.css".toHttpUrl()))
        assertFalse(hostAllowed(pattern, "https://evil-example.org/".toHttpUrl()))
        assertFalse(hostAllowed(pattern, "http://example.org/".toHttpUrl()))
    }

    private fun json(source: String) = Json.parseToJsonElement(source).jsonObject

    @Test fun darkReaderManifestAndLocaleFallbackArePreserved() = withTempExtensionDir { dir ->
        writeAsset(dir, "ui/popup/index.html", "<body>")
        writeAsset(dir, "inject/index.js", "chrome.runtime.onMessage.addListener(()=>{});")
        writeAsset(dir, "inject/watcher.js", "void chrome.runtime.id;")
        writeAsset(dir, "manifest.json", """
            {"manifest_version":2,"default_locale":"fr","version":"1.0.0","name":"test",
             "browser_action":{"default_popup":"/ui/popup/index.html"},"optional_permissions":["contextMenus"]}
        """.trimIndent())
        writeAsset(dir, "_locales/zh_CN/messages.json", """{"ON":{"message":"开启"}}""")
        writeAsset(dir, "_locales/zh/messages.json", """{"on":{"message":"開"},"off":{"message":"关"}}""")
        writeAsset(dir, "_locales/fr/messages.json", """{"menu":{"message":"Menu FR"}}""")
        writeAsset(dir, "_locales/en/messages.json", """{"menu":{"message":"Menu"},"last":{"message":"Last"}}""")
        writeAsset(dir, "_wedged_android.json", """
            {"extension_id":"$sampleId","origin":"https://$sampleId.ext.wedged.local/",
             "manifest_version":2,"version":"1.0.0","name":"test",
             "content_scripts":[
              {"matches":["<all_urls>"],"js":["inject/index.js"],"all_frames":true,
               "match_about_blank":true,"run_at":"document_start"},
              {"matches":["<all_urls>"],"js":["inject/watcher.js"],"run_at":"document_idle"}
             ]}
        """.trimIndent())
        val pkg = ExtensionPackage(extensionInfo(dir), Locale.SIMPLIFIED_CHINESE)
        assertEquals("ui/popup/index.html", pkg.defaultPopupPath)
        assertTrue("optional_permissions" in pkg.manifest)
        assertFalse("contextMenus" in pkg.permissions)
        fun message(key: String) = pkg.messages.getValue(key).jsonObject.requiredStringField("message")
        assertEquals("开启", message("on"))
        assertEquals("关", message("off"))
        assertEquals("Menu FR", message("menu"))
        assertEquals("Last", message("last"))
        assertTrue(pkg.scripts.first().matchAboutBlank)
        assertFalse(pkg.scripts.last().matchAboutBlank)
        assertEquals(setOf("inject/index.js", "inject/watcher.js"), pkg.declaredScripts)
        val first = runtimeApi(pkg, "Wedged_1", pkg.scripts.first(), "{}")
        val second = runtimeApi(pkg, "Wedged_2", pkg.scripts.last(), "{}")
        for (source in listOf(first, second)) {
            assertTrue(source.contains("Symbol.for('wedged.runtime.$sampleId')"))
            assertTrue(source.contains("globalThis[runtimeKey]??="))
            assertTrue(source.contains("href:location.href"))
            assertFalse(source.contains("globalThis[grant]"))
        }
        assertEquals("${pkg.origin}/ui/popup/index.html", extensionNavigationUrl(pkg, "ui/popup/index.html"))
        for (url in listOf("javascript:alert(1)", "file:///test", "https://other.ext.wedged.local/index.html")) {
            assertThrows(IllegalArgumentException::class.java) { extensionNavigationUrl(pkg, url) }
        }
        for (suffix in listOf("config", "drconf")) assertEquals("text/plain", extensionMime("file.$suffix", null))
        assertEquals("text/javascript", extensionMime("bg.mjs", null))
        assertEquals("application/json", extensionMime("_locales/en/messages.json", null))
    }

    @Test fun senderUrlAndMessageTargetRespectFrameBoundaries() {
        val source = "https://github.com".toHttpUrl()
        val url = "https://github.com/user/repo?q=1#abc"
        assertEquals(url, checkedDocumentUrl(source, url, false))
        assertEquals("about:blank", checkedDocumentUrl(source, "about:blank", true))
        assertNull(checkedDocumentUrl(source, "about:blank", false))
        for (spoof in listOf("https://github.com.evil.org/", "http://github.com/", "file:///tmp",
            "https://github.com:8080/", "https://evil@github.com/", "https://$sampleId.ext.wedged.local/")) {
            assertNull(checkedDocumentUrl(source, spoof, true))
        }
        assertTrue(targetsDocument(json("{}"), 1, "abc"))
        assertTrue(targetsDocument(json("""{"documentId":"abc"}"""), 1, "abc"))
        assertTrue(targetsDocument(json("""{"frameId":0}"""), 0, "abc"))
        assertFalse(targetsDocument(json("""{"frameId":0}"""), 1, "abc"))
        assertFalse(targetsDocument(json("""{"frameId":1,"documentId":"old"}"""), 1, "abc"))
        assertTrue(MAX_MESSAGE_CHARS >= 8 * 1024 * 1024)
    }

    @Test fun firstHandledReplyWinsEvenAfterNegativeAcknowledgement() = runBlocking {
        val pending = Replies(listOf("watcher", "background", "late"))
        pending.accept("stranger", true, JsonPrimitive("wrong extension"))
        pending.accept("watcher", false, null)
        pending.accept("watcher", true, JsonPrimitive("duplicate"))
        assertFalse(pending.result.isCompleted)
        pending.accept("background", true, JsonPrimitive("data"))
        pending.accept("late", true, JsonPrimitive("late"))
        assertEquals(JsonPrimitive("data"), pending.result.await())
        val none = Replies(listOf(1, 2))
        none.accept(1, false, null)
        none.accept(2, false, null)
        assertNull(none.result.await())
    }

    @Test fun tabQueriesRespectActiveWindowAndMatchPatterns() {
        val tab = json("""{"id":7,"active":true,"url":"https://www.example.org/path?q=1","windowId":1}""")
        assertTrue(tabMatches(tab, json("""{"active":true,"currentWindow":true,"url":"*://*.example.org/*"}""")))
        assertTrue(tabMatches(tab, json("""{"url":["https://other.org/*","https://www.example.org/path*"]}""")))
        assertFalse(tabMatches(tab, json("""{"active":false}""")))
        assertFalse(tabMatches(tab, json("""{"currentWindow":false}""")))
        assertFalse(tabMatches(tab, json("""{"windowId":2}""")))
        assertFalse(tabMatches(tab, json("""{"url":"http://*.example.org/*"}""")))
        assertFalse(tabMatches(tab, json("""{"url":"https://*.example.org/private/*"}""")))
    }

    @Test fun alarmsFireOnceAndRemainScopedToEachExtension() = runBlocking {
        val fired = CompletableDeferred<Pair<String, JsonObject>>()
        val alarms = ExtensionAlarms(this) { id, alarm -> fired.complete(id to alarm) }
        val create = json("""{"method":"create","name":"wake","info":{"delayInMinutes":0}}""")
        val get = json("""{"method":"get","name":"wake"}""")
        for (period in listOf("1e-9", "0.499")) {
            val tiny = json("""{"method":"create","name":"wake","info":{"periodInMinutes":$period}}""")
            assertThrows(IllegalArgumentException::class.java) { alarms.access(sampleId, tiny) }
            assertNull(alarms.access(sampleId, get))
        }
        alarms.access(sampleId, create)
        alarms.access("other", json("""{"method":"create","name":"wake","info":{"periodInMinutes":0.5}}"""))
        try {
            val (id, alarm) = withTimeout(2000) { fired.await() }
            assertEquals(sampleId, id)
            assertEquals("wake", alarm.requiredStringField("name"))
            assertNull(alarms.access(sampleId, get))
            assertNotNull(alarms.access("other", get))
            assertEquals(JsonPrimitive(true), alarms.access("other", json("""{"method":"clearAll"}""")))
        } finally {
            alarms.clear("other")
            alarms.clear(sampleId)
        }
        Unit
    }

    private fun preferences(values: MutableMap<String, String>): SharedPreferences {
        val loader = javaClass.classLoader
        val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> { values[args!![0] as String] = args[1] as String; proxy }
                "remove" -> { values.remove(args!![0] as String); proxy }
                "apply" -> null
                else -> error(method.name)
            }
        }
        return Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "edit" -> editor
                "contains" -> values.containsKey(args!![0] as String)
                "getString" -> values[args!![0] as String] ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences
    }

    @Test fun storageMigratesLegacyKeysOnceWithoutMergingAreas() {
        val disk = mutableMapOf(sampleId to """{"enabled":true}""")
        val store = ExtensionStorage(preferences(disk))
        val events = mutableListOf<JsonObject>()
        fun access(area: String, op: String = "get", payload: String = "{}") =
            store.access(sampleId, area, op, json(payload)) { events.add(it) }
        access("local", "set", """{"items":{"enabled":false}}""")
        assertEquals(json("""{"enabled":false}"""), access("local"))
        assertEquals(json("""{"enabled":true}"""), access("sync"))
        assertEquals(json("""{"enabled":{"oldValue":true,"newValue":false}}"""), events.single())
        access("local", "set", """{"items":{"enabled":false}}""")
        assertEquals(1, events.size)
        access("session", "set", """{"items":{"tab":9}}""")
        assertEquals(json("""{"tab":9,"other":1}"""), access("session", "get", """{"keys":{"tab":null,"other":1}}"""))
        assertFalse(disk.containsKey("session.$sampleId"))
        store.endSession(sampleId)
        assertEquals(json("{}"), access("session"))
        access("sync", "clear")
        assertEquals(json("{}"), access("sync"))
        assertEquals(json("""{"enabled":false}"""), access("local"))
        store.clear(sampleId)
        assertTrue(disk.isEmpty())
    }

    private fun tabCore(onUpdate: (String) -> Unit = { error("Unexpected navigation") }): CoreService {
        val page = TabNode("t", "space", orderKey = "0", title = "GitHub", url = "https://github.com/",
            isPinned = false, isActive = true, isLoading = false, canGoBack = false, canGoForward = false,
            isMuted = false, isAudible = false, memoryTier = TabMemoryTier.Active, blockedCount = 0,
            isLocalProject = false, lastActiveUnixMs = 0L, depth = 0)
        val model = MutableStateFlow(BrowserViewModel("space", "t",
            listOf(Space("space", "", "", "", "", emptyList(), listOf(page))),
            AdblockSummary(false, 0L, 0, false), emptyList(), emptyList(), emptyList(), 0L, "device"))
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CoreService::class.java)) { _, method, args ->
            when (method.name) {
                "getViewModel" -> model
                "updateTabNavigation" -> {
                    onUpdate(args!![1] as String)
                    model.value
                }
                else -> error(method.name)
            }
        } as CoreService
    }

    @Test fun tabsUpdateAuthorizesPrivateAssetsAndReadyBeforeModelPublication() = withTempExtensionDir { root ->
        writeAsset(root, "ui/options/index.html", """<script src="index.js"></script>""")
        writeAsset(root, "ui/options/index.js", "void 0")
        writeAsset(root, "_wedged_android.json", """
            {"extension_id":"$sampleId","origin":"https://$sampleId.ext.wedged.local/",
             "manifest_version":3,"name":"test","version":"1","permissions":["tabs"]}
        """.trimIndent())
        val pkg = ExtensionPackage(extensionInfo(root, hasBackground = false))
        val persisted = mutableListOf<String>()
        val core = tabCore { persisted.add(it) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val owners = ExtensionPageOwners()
        val tab = WebViewLease(SurfaceOwner("p", "t", SurfaceRole.Tab), 0, 1)
        val popup = WebViewLease(SurfaceOwner("p", sampleId, SurfaceRole.ExtensionPopup), 1, 1)
        val caller = ExtensionRouter.Endpoint(pkg, popup, null, tab) { true }
        val target = ExtensionRouter.Endpoint(pkg, tab, null, tab) { owners.owns("t", pkg) }
        val router = ExtensionRouter(core, restrictedClient(), preferences(mutableMapOf()), scope) { _, _ ->
            error("Unexpected nested navigation")
        }
        val replies = mutableListOf<JsonObject>()
        var attached = true
        fun script() = pkg.requestedAsset("ui/options/index.js", publicOnly = !owners.owns("t", pkg))
        val tabs = ExtensionTabs(core, { _, _, _ -> error("Unexpected new tab") }) { page, url ->
            owners.update(core, page, url, pkg.takeIf { url.startsWith("${it.origin}/") }) {
                if (!attached) return@update false
                // Simulate synchronous subresource and bridge requests inside host.load().
                assertEquals("https://github.com/", core.viewModel.value.extensionTabs().single().url)
                assertEquals("void 0", script()?.readText())
                val ready = """{"op":"ready","id":"init","token":"options","href":"$url","data":{}}"""
                router.receive(target, pkg.origin, true, Any(), ready) { replies.add(json(it)) }
                true
            }
        }
        fun update(url: String) = runBlocking {
            tabs.run(caller, "updateTab", json("""{"tabId":${tabs.number("t")},"url":"$url"}"""))
        }
        try {
            val path = "ui/options/index.html"
            val destination = "${pkg.origin}/$path"
            assertNull(script())
            assertEquals(destination, update(path).jsonObject.requiredStringField("url"))
            assertEquals(json("""{"id":"init","value":true}"""), replies.single())
            assertTrue(persisted.isEmpty())
            owners.onMainFrame("t", pkg.origin)
            assertTrue(target.valid())
            owners.onMainFrame("t", "https://github.com")
            assertFalse(target.valid())
            assertNull(script())

            attached = false
            update(path)
            assertTrue(owners.owns("t", pkg))
            update("https://bing.com/")
            assertFalse(owners.owns("t", pkg))
            assertEquals(listOf(destination, "https://bing.com/"), persisted)
        } finally {
            scope.cancel()
        }
    }

    @Test fun coldPopupAndContentMessagesKeepNativeDocumentIdentity() = withTempExtensionDir { root ->
        writeAsset(root, "bg.html", "<body>")
        writeAsset(root, "inject.js", "void 0")
        writeAsset(root, "_wedged_android.json", """
            {"extension_id":"$sampleId","origin":"https://$sampleId.ext.wedged.local/",
             "manifest_version":3,"name":"test","version":"1","host_permissions":["*://*/*"],
             "background":{"page":"bg.html"},
             "content_scripts":[{"matches":["<all_urls>"],"all_frames":true,"js":["inject.js"]}]}
        """.trimIndent())
        val pkg = ExtensionPackage(extensionInfo(root))
        val core = tabCore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val router = ExtensionRouter(core, restrictedClient(), preferences(mutableMapOf()), scope) { _, _ -> error("navigation") }
        fun lease(slot: Int, role: SurfaceRole) = WebViewLease(SurfaceOwner("p", "t", role), slot, 1)
        val tab = lease(0, SurfaceRole.Tab)
        val content = ExtensionRouter.Endpoint(pkg, tab, pkg.scripts.single(), tab) { true }
        val bg = ExtensionRouter.Endpoint(pkg, lease(1, SurfaceRole.ExtensionBackground), null, null) { true }
        val popup = ExtensionRouter.Endpoint(pkg, lease(2, SurfaceRole.ExtensionPopup), null, tab) { true }
        val popupUrl = "${pkg.origin}/ui/popup/index.html"
        val replies = mutableMapOf<String, MutableList<JsonObject>>()
        val keys = mutableMapOf<String, Any>()
        fun post(client: String, op: String, data: String = "{}", key: Any = keys.getOrPut(client) { Any() }) {
            val endpoint = when (client) { "bg" -> bg; "popup" -> popup; else -> content }
            val origin = if (endpoint == content) "https://github.com" else pkg.origin
            val href = when (client) { "bg" -> "$origin/bg.html"; "popup" -> popupUrl; else -> "$origin/$client" }
            val body = buildJsonObject {
                put("op", op)
                put("id", "$client-$op")
                put("href", href)
                put("token", client)
                put("data", json(data))
            }
            router.receive(endpoint, origin, client != "child" && client != "bg", key, body.toString()) {
                replies.getOrPut(client) { mutableListOf() }.add(json(it))
            }
        }
        fun messages(client: String) = replies[client].orEmpty().filter { it.optionalStringField("event") == "message" }
        try {
            post("popup", "ready")
            post("popup", "send", """{"value":{"type":"ui-bg-get-data"}}""")
            post("bg", "ready")
            assertTrue(messages("bg").isEmpty())
            post("bg", "listening", """{"message":true,"connect":true}""")
            val request = messages("bg").single()
            val sender = request.getValue("sender").jsonObject
            assertEquals(popupUrl, sender.requiredStringField("url"))
            assertEquals(pkg.origin, sender.requiredStringField("origin"))
            assertFalse("tab" in sender)
            val id = request.requiredStringField("id")
            post("bg", "reply", """{"id":"$id","handled":true,"value":{"data":{"isReady":true}}}""")
            assertEquals(json("""{"data":{"isReady":true}}"""), replies.getValue("popup").last()["value"])
            for (client in listOf("main", "child")) {
                post(client, "ready")
                post(client, "listening", """{"message":true}""")
                post(client, "send", """{"value":{"type":"cs-bg-document-connect"}}""")
            }
            val main = messages("bg")[1].getValue("sender").jsonObject
            val child = messages("bg")[2].getValue("sender").jsonObject
            assertEquals(JsonPrimitive(0), main["frameId"])
            assertNotEquals(main["frameId"], child["frameId"])
            assertNotEquals(main["documentId"], child["documentId"])
            assertEquals("https://github.com/main", main.requiredStringField("url"))
            assertEquals(main["url"], main.getValue("tab").jsonObject["url"])
            val tabId = main.getValue("tab").jsonObject.getValue("id")
            val doc = child.getValue("documentId")
            post("bg", "send", """{"tabId":$tabId,"options":{"documentId":$doc},"value":"theme"}""")
            assertTrue(messages("main").isEmpty())
            assertEquals("theme", messages("child").single().requiredStringField("value"))
            post("main", "send", key = Any())
            assertEquals(3, messages("bg").size)
            post("main", "send")
            assertEquals(main["documentId"], messages("bg").last().getValue("sender").jsonObject["documentId"])
            // An iframe that never reached pagehide cannot receive or send after main-frame replacement.
            post("new-main", "ready")
            post("new-main", "listening", """{"message":true}""")
            val count = messages("bg").size
            post("child", "send")
            post("main", "send")
            assertEquals(count, messages("bg").size)
            post("bg", "send", """{"tabId":$tabId,"value":"new theme"}""")
            assertTrue(messages("main").isEmpty())
            assertEquals(1, messages("child").size)
            assertEquals("new theme", messages("new-main").single().requiredStringField("value"))
            post("popup", "connect", """{"channel":"p","name":"test"}""")
            assertEquals("connect", replies.getValue("bg").last().requiredStringField("event"))
            post("bg", "portMessage", """{"channel":"p","value":"reply"}""")
            assertEquals("reply", replies.getValue("popup").last().requiredStringField("value"))
            router.remove(bg)
            assertTrue(replies.getValue("popup").any { it.optionalStringField("event") == "disconnect" })
        } finally {
            scope.cancel()
        }
    }

    @Test fun extensionFetchRevalidatesEveryRedirectAndStripsSensitiveHeaders() {
        val calls = mutableListOf<Request>()
        var next = "https://cdn.example.org/final"
        val client = restrictedClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            calls.add(request)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Test")
            if (request.url.host == "example.org") {
                response.code(302).header("Location", next).body("".toResponseBody()).build()
            } else {
                response.code(200).body("body{}".toResponseBody("text/css".toMediaType())).build()
            }
        }.build()
        val request = json("""{"url":"https://example.org/start","headers":{"Authorization":"private","X-ID":"abc"}}""")
        val hosts = listOf("https://*.example.org/*")
        assertEquals(next, fetch(client, request, hosts).requiredStringField("finalUrl"))
        assertEquals(2, calls.size)
        assertEquals("private", calls.first().header("Authorization"))
        assertNull(calls.last().header("Authorization"))
        assertNull(calls.last().header("X-ID"))
        assertEquals("body{}", fetch(client, request, hosts, resource = true).requiredStringField("responseText"))
        assertThrows(IllegalArgumentException::class.java) {
            fetch(client, request, hosts) { it.host == "example.org" }
        }
        for (bad in listOf("https://other.org/", "https://background.wedged.local/",
            "https://p.local.androidplatform.net/", "https://cdn.androidplatform.net/",
            "http://cdn.example.org/", "file:///bad")) {
            calls.clear()
            next = bad
            val permissions = if (bad == "https://other.org/") hosts else listOf("<all_urls>")
            assertThrows(IllegalArgumentException::class.java) { fetch(client, request, permissions, resource = true) }
            assertEquals(1, calls.size)
        }
        calls.clear()
        next = "/loop"
        assertThrows(IllegalArgumentException::class.java) { fetch(client, request, hosts, resource = true) }
        assertEquals(6, calls.size)
        assertFalse(client.followRedirects)
    }

    @Test fun resourceFetchPreservesImageBytesAndLimitsMimeTypes() {
        var type = "image/png"
        val client = restrictedClient().newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK").code(200)
                .body(byteArrayOf(0, -1, 1).toResponseBody(type.toMediaType())).build()
        }.build()
        val request = json("""{"url":"https://example.org/icon.png"}""")
        val hosts = listOf("*://*/*")
        val image = fetch(client, request, hosts, resource = true)
        assertEquals("AP8B", image.requiredStringField("base64"))
        assertFalse("responseText" in image)
        type = "text/html"
        assertThrows(IllegalArgumentException::class.java) { fetch(client, request, hosts, resource = true) }
    }
}
