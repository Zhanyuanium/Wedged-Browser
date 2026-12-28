package app.doubao.wedged.localfiles

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ProjectFilesTest {
    @Test fun opaqueIdsHaveOneMapLookupPerResource() {
        val lookups = AtomicInteger()
        val map = object : HashMap<String, Document>() {
            override fun get(key: String): Document? {
                lookups.incrementAndGet()
                return super.get(key)
            }
        }
        repeat(10000) { map["src/$it.mjs"] = Document("opaque:$it/42", null, null) }
        val index = ProjectIndex(map)
        assertEquals("opaque:9999/42", index["src/9999.mjs"]!!.id)
        assertNull(index["missing.js"])
        assertEquals(2, lookups.get())
    }

    @Test fun encodedPathMustRemainInsideTree() {
        assertEquals("dir/a+b #1.js", relativePath("/dir/a+b%20%231.js"))
        for (bad in listOf("../x", "/../x", "/./x", "/a//b", "/%2e./secret", "/%252E%252e/x",
            "/dir%2Fname", "/%5Cfoo", "/a\\b", "/a%00", "/%zz", "/%ff", "/%")) {
            assertNull(bad, relativePath(bad))
        }
        assertEquals("text/javascript", contentType("a.MJS", "application/octet-stream"))
        assertEquals("text/javascript", contentType("a.js", null))
        assertEquals("application/wasm", contentType("binary.wasm", null))
    }

    @Test fun partialContentUsesInclusiveBoundsAndLimitsReads() {
        assertEquals(2L..5L, byteRange("bytes=2-5", 10))
        assertEquals(7L..9L, byteRange("bytes=-3", 10))
        assertEquals(0L..9L, byteRange("bytes=-20", 10))
        assertEquals(8L..9L, byteRange("bytes=8-", 10))
        assertEquals(9L..9L, byteRange("bytes=9-200", 10))
        assertNull(byteRange("bytes=0-", 0))
        for (bad in listOf("bytes=9-1", "bytes=10-", "bytes=--1", "bytes=-0", "bytes=0-2,4-5",
            "bytes=9999999999999999999999-")) assertNull(bad, byteRange(bad, 10))
        val source = "0123456789".byteInputStream()
        source.skipNBytes(2)
        assertEquals("2345", Slice(source, 4).readBytes().decodeToString())
        assertEquals('6'.code, source.read())
    }
}
