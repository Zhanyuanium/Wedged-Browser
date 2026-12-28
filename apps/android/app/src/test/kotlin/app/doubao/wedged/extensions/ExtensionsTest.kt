package app.doubao.wedged.extensions

import app.doubao.wedged.BuildConfig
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
    @Test fun acquisitionIsCompiledOnlyInTheIntendedVariant() {
        assertEquals(BuildConfig.STORE_COMPLIANT, ExtensionAcquisition.localOnly)
        val methods = ExtensionAcquisition::class.java.declaredMethods.map { it.name }
        assertEquals(BuildConfig.DIRECT_DIST, "installFromChromeWebStore" in methods)
        assertTrue("picker" in methods)
    }

    @Test fun redirectsAreClosedWithoutReadingOrFollowing() {
        for (code in listOf(300, 301, 302, 303, 304, 307, 308, 399)) {
            var calls = 0
            var closed = false
            val body = object : ForwardingSource(Buffer()) {
                override fun read(sink: Buffer, byteCount: Long): Long = error("Redirect body consumed")
                override fun close() { closed = true; super.close() }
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
        assertEquals("kept", result.headers.entries.single().value)
    }

    @Test fun matchingIsBoundedByHostAndScriptGrants() {
        val pattern = "https://*.example.org/*"
        assertEquals(setOf("https://*.example.org", "https://example.org"), originRules(listOf(pattern)))
        assertTrue(hostAllowed(pattern, "https://cdn.example.org/s.css".toHttpUrl()))
        assertFalse(hostAllowed(pattern, "https://evil-example.org/".toHttpUrl()))
        assertFalse(hostAllowed(pattern, "http://example.org/".toHttpUrl()))
        val meta = metadata("""
            // ==UserScript==
            // @grant GM.xmlHttpRequest
            // @connect cdn.example.org
            // @inject-into page
            // ==/UserScript==
            // @connect *
        """.trimIndent())
        assertEquals(listOf("cdn.example.org"), meta["connect"])
        assertEquals(listOf("page"), meta["inject-into"])
        val plan = ScriptPlan("", listOf(pattern), emptyList(), false, "document_start", false,
            meta.getValue("grant").toSet(), meta.getValue("connect"), emptyList())
        assertTrue(plan.granted("xmlhttpRequest"))
        assertFalse(plan.granted("openInTab"))
        assertTrue(plan.canConnect("cdn.example.org", "example.org"))
        assertFalse(plan.canConnect("evilcdn.example.org", "example.org"))
    }
}
