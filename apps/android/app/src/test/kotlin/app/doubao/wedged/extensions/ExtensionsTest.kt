package app.doubao.wedged.extensions

import app.doubao.wedged.BuildConfig
import app.doubao.wedged.core.InstalledExtensionInfo
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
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
                cssOnly = false,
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
            cssOnly = false,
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
}
