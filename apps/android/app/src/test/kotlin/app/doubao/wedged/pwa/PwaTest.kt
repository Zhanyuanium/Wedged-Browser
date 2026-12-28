package app.doubao.wedged.pwa

import org.junit.Assert.*
import org.junit.Test

class PwaTest {
    @Test fun shortcutIdentityAndScopeAreBoundToTheRecord() {
        assertEquals("app.doubao.wedged.pwa.abc-123", shortcutId("abc-123"))
        assertThrows(IllegalArgumentException::class.java) { shortcutId("../spoof") }
        val home = "https://example.org/app/index.html"
        assertTrue(withinScope(home, "/app/", "https://example.org:443/app/next?q=test"))
        assertTrue(withinScope(home, "https://example.org/app", home))
        for (url in listOf("https://example.org/app2", "https://example.org.evil/app/",
            "https://example.org/app/%2e%2e/private", "https://example.org:444/app/",
            "http://example.org/app/", "javascript:alert(1)")) assertFalse(url, withinScope(home, "/app/", url))
        assertFalse(withinScope(home, "https://other.test/", "https://other.test/"))
    }
}
