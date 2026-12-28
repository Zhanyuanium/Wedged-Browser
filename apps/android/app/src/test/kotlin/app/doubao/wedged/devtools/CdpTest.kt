package app.doubao.wedged.devtools

import org.junit.Assert.*
import org.junit.Test

class CdpTest {
    @Test fun discoveryAndUpgradeAlwaysUseLocalhost() {
        for (path in listOf("/json", "/json/version", "/devtools/page/F8C2")) {
            val request = cdpRequest(path)
            assertEquals("localhost", request.header("Host"))
            assertEquals(path, request.url.encodedPath)
        }
        assertThrows(IllegalArgumentException::class.java) { cdpRequest("/devtools/page/foo/../browser") }
    }

    @Test fun exactWebKitRevisionOrExplicitFailure() {
        val hash = "0123456789abcdef".repeat(2) + "01234567"
        assertEquals(hash, revision("""{"Browser":"Chrome/150","WebKit-Version":"537.36 (@$hash)"}"""))
        assertThrows(IllegalStateException::class.java) { revision("""{"Browser":"Chrome/150"}""") }
        assertThrows(IllegalStateException::class.java) { revision("""{"WebKit-Version":"@deadbeef"}""") }
    }

    @Test fun bindsOnlyAnUnambiguousPageAndNeverAnAuxiliaryHost() {
        val url = "https://site.example/index"
        fun page(url: String) = """{"id":"A1","type":"page","url":"$url"}"""
        val worker = """{"id":"wrong","type":"worker","url":"$url"}"""
        val target = page(url)
        assertEquals("A1", selectedTarget("[$worker,$target]", url))
        assertThrows(IllegalStateException::class.java) { selectedTarget("[$target,$target]", url) }
        assertThrows(IllegalStateException::class.java) { selectedTarget("[$worker]", url) }
        for (aux in listOf("https://devtools.wedged.local/inspector.html",
            "https://a.ext.wedged.local/popup", "https://background.wedged.local/")) {
            assertThrows(IllegalArgumentException::class.java) { selectedTarget("[${page(aux)}]", aux) }
        }
    }
}
