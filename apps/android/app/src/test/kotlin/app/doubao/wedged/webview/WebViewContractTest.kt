package app.doubao.wedged.webview

import android.webkit.WebResourceRequest
import app.doubao.wedged.core.CosmeticFilterResult
import app.doubao.wedged.core.NavigationHistoryEntry
import org.junit.Assert.*
import org.junit.Test

class WebViewContractTest {
    /** Reading any property other than method fails, including for a virtual origin. */
    private class Request(private val verb: String) : WebResourceRequest {
        override fun getMethod() = verb
        override fun getUrl(): Nothing = error("URL read")
        override fun isForMainFrame(): Nothing = error("frame read")
        override fun isRedirect(): Nothing = error("redirect read")
        override fun hasGesture(): Nothing = error("gesture read")
        override fun getRequestHeaders(): Nothing = error("headers read")
    }

    @Test fun nonGetsNeverReachAnyHandlerOrReadAnyOtherField() {
        val dispatched = mutableListOf<WebResourceRequest>()
        val client = GetOnlyClient { dispatched.add(it); null }
        for (method in listOf("HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "TRACE", "CONNECT",
            "PROPFIND", "get", "Get", "GET ", " GET", "", "CUSTOM")
        ) {
            assertNull(client.shouldInterceptRequest(null, Request(method)))
        }
        assertTrue(dispatched.isEmpty())
        val get = Request("GET")
        assertNull(client.shouldInterceptRequest(null, get))
        assertEquals(listOf(get), dispatched)
    }

    @Test fun blankAndInvalidHistoryCannotReplaceGoodCheckpoint() {
        val urls = listOf("https://first.test", "", "about:blank", "https://current.test", "file:///private")
        fun snapshot(index: Int) = history(urls.size, index, 12, 34) { NavigationHistoryEntry(urls[it], "title") }
        val good = snapshot(3)!!
        assertEquals(1, good.currentIndex)
        assertEquals(2, good.entries.size)
        assertEquals("https://current.test", good.currentUrl)
        for (bad in listOf(-1, 1, 2, 4, 5)) assertNull(snapshot(bad))
        for (bad in listOf(null, " ", " ABOUT:blank ", "about:blank#pending", "javascript:alert(0)", "content://x")) {
            assertNull(pageUrl(bad))
        }
        assertNull(good.copy(currentIndex = 2).currentUrl)
        assertNull(good.copy(scrollY = Double.NaN).currentUrl)
    }

    @Test fun longHistoryIsPrunedAroundTheCurrentEntry() {
        val snapshot = history(500, 420, 0, 200) { NavigationHistoryEntry("https://example.org/$it", "x".repeat(600)) }!!
        assertEquals(31, snapshot.entries.size)
        assertEquals("https://example.org/420", snapshot.currentUrl)
        assertTrue(snapshot.entries.all { it.title.length <= 512 })
    }

    @Test fun rubberBandDoesNotProduceDuplicateConsumedScroll() {
        assertEquals(0, consumedScroll(-3, -15, 200))
        assertEquals(4, consumedScroll(-5, 4, 200))
        assertEquals(10, consumedScroll(190, 235, 200))
        assertEquals(0, consumedScroll(235, 200, 200))
        assertEquals(-12, consumedScroll(205, 188, 200))
    }

    @Test fun rustReceivesDocumentAndResourceTypes() {
        assertEquals("document", resourceType(true, "script", null, "/a.js"))
        assertEquals("subdocument", resourceType(false, "iframe", null, "/frame"))
        assertEquals("xhr", resourceType(false, "empty", null, "/photo.jpg"))
        assertEquals("stylesheet", resourceType(false, null, "text/css,*/*", "/"))
        assertEquals("script", resourceType(false, null, null, "/app.mjs"))
    }

    @Test fun cosmeticScriptEscapesSelectorsAndPreservesScriptlets() {
        val source = CosmeticFilterResult(listOf("[class=\"ad\"]"), "run();").source()
        assertTrue(source.contains("display:none!important"))
        assertTrue(source.contains("\\\"ad\\\""))
        assertTrue(source.endsWith("run();"))
        assertEquals(source, CosmeticFilterResult(listOf(".ad"), source).source())
    }
}
