package app.doubao.wedged.localfiles

import android.content.Intent
import app.doubao.wedged.incomingOpen
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.NoSuchFileException
import org.junit.Assert.*
import org.junit.Test

class LocalDocumentsTest {
    private val content = "content://provider/document/42"
    private val file = "file:///sdcard/Download/a.html"
    private val html = DocumentType("text/html", null)

    @Test fun viewAcceptsLocalUrisAndSuffixFallbackButNeverConvertsNetworkOrLauncherIntents() {
        for (mime in listOf(null, "text/html; charset=UTF-8", "application/xhtml+xml", "text/plain",
            "text/xml", "application/xml", "image/svg+xml", "application/json", "*/*", "application/octet-stream")
        ) {
            for (uri in listOf(file, content)) {
                assertEquals(DocumentSource.Location(uri, mime), incomingOpen(Intent.ACTION_VIEW, mime, uri))
            }
        }
        assertEquals(DocumentSource.Location(file, "application/other"),
            incomingOpen(Intent.ACTION_VIEW, "application/other", file))
        assertNull(incomingOpen(Intent.ACTION_VIEW, "image/png", content))
        assertNull(incomingOpen(Intent.ACTION_VIEW, "text/html", "https://example.org/a.html"))
        assertNull(incomingOpen(Intent.ACTION_MAIN, "text/html", file))
        assertNull(incomingOpen(Intent.ACTION_VIEW))
    }

    @Test fun sendPrioritizesStreamThenClipThenTextAndKeepsTheExternalTrustBoundary() {
        val link = "https://example.org/path?x=1"
        fun send(stream: String?, clip: String?, text: String?) =
            incomingOpen(Intent.ACTION_SEND, "*/*", stream = stream, clip = clip, text = text)
        assertEquals(DocumentSource.Location(file, "*/*"), send(file, content, link))
        assertEquals(DocumentSource.Location(content, "*/*"), send(null, content, link))
        assertEquals(OpenRequest.Web(link), send(null, null, "请查看 <$link>。"))
        assertEquals(OpenRequest.Web("http://example.org/"), send(null, null, "http://example.org"))
        assertEquals(DocumentSource.Location(file), send(null, null, "打开 $file 。"))
        assertEquals(DocumentSource.Location(content), send(null, null, "文档：$content"))
        val spaced = "file:///sdcard/中文 文档.html"
        assertEquals(DocumentSource.Location(spaced), send(null, null, spaced))
        assertNull(send(null, null, null))
        assertNull(send(null, null, "  "))
        assertNull(send("javascript:alert(0)", null, null))
    }

    @Test fun sharedNotesAreNotInterpretedAsMarkupSearchQueriesOrCommands() {
        for (note in listOf("我的私人笔记\n第二行", "<script>alert(1)</script>", "javascript:alert(0)", "example.org")) {
            assertEquals(DocumentSource.Text(note), incomingOpen(Intent.ACTION_SEND, "text/html", text = note))
        }
    }

    @Test fun addressBarDetectsEvenMalformedLocalInputBeforeSearching() {
        for (input in listOf(" FILE:", "file:relative", file, "Content://authority/abc", "content:", "file://%zz")) {
            assertTrue(input, isLocalInput(input))
        }
        for (input in listOf("file", "filename:abc", "https://example.org/file:", "open content:")) {
            assertFalse(input, isLocalInput(input))
        }
    }

    @Test fun fileUriDecodesOnceAndRejectsRemotePathsAndControlCharacters() {
        assertEquals("/sdcard/中文 文档+a b#1.html",
            localFilePath("file:///sdcard/中文 文档+a%20b%231.html?ignored#part"))
        assertEquals("/a+b%20.txt", localFilePath("FILE:///a%2Bb%2520.txt"))
        assertEquals("/下载/a", localFilePath("file:///%E4%B8%8B%E8%BD%BD/a"))
        for (bad in listOf("file:relative.txt", "file://server/path", "file:////server/path",
            "file:///abc%00.txt", "file:///bad%zz", "file:///bad%ff", content)
        ) assertNull(bad, localFilePath(bad))
    }

    @Test fun allFileInputsRejectPrivateRootsButAllowExternalFilesAndCache() {
        val roots = listOf("data/data", "data/user/0", "data/user_de/0").map { File("$it/app.doubao.wedged") }
        for (root in roots) {
            val target = File(root, "files/../settings.xml")
            assertThrows(SecurityException::class.java) { checkedFile(target, roots) }
            assertThrows(SecurityException::class.java) { checkedFile(root, roots) }
            assertThrows(SecurityException::class.java) { checkedFile(File(root, "databases/core.sqlite"), roots) }
            val sibling = File(root.path + ".other/file.txt")
            assertEquals(sibling.canonicalFile, checkedFile(sibling, roots))
        }
        for (dir in listOf("files", "cache")) {
            val external = File("storage/emulated/0/Android/data/app.doubao.wedged/$dir/index.html")
            assertEquals(external.canonicalFile, checkedFile(external, roots))
        }
    }

    @Test fun eachDocumentHasAnOpaqueHttpsOriginOutsideTheProjectHashNamespace() {
        val first = LocalDocument(DocumentSource.Location(file), file, html)
        val second = LocalDocument(DocumentSource.Location(file), file, html)
        assertNotEquals(first.host, second.host)
        val label = first.host.substringBefore('.')
        assertTrue(label.startsWith("single-"))
        assertTrue(label.length <= 63)
        assertFalse(Regex("[a-fA-F0-9]{32}").matches(label))
        assertTrue(first.entryUrl.startsWith("https://single-"))
        assertTrue(first.entryUrl.endsWith(".local.androidplatform.net/document"))
        assertFalse(first.entryUrl.contains("sdcard"))
        assertTrue(first.matches(first.entryUrl + "?v=1#section"))
        assertFalse(first.matches(second.entryUrl))
        assertFalse(first.matches(first.entryUrl + "/../other"))
        assertFalse(first.matches("https://other.example/?url=" + first.entryUrl))
        assertEquals(DocumentSource.Expired, LocalDocument.expired(first.entryUrl)?.source)
        assertNull(LocalDocument.expired(first.entryUrl.replace("https:", "http:")))
        assertNull(LocalDocument.expired("https://abcdef.local.androidplatform.net/document"))
    }

    @Test fun routeOnlyServesItsOwnMainDocumentAndNeverResolvesSiblingResources() {
        val page = LocalDocument(DocumentSource.Location(file), file, html)
        assertTrue(page.acceptsRequest("GET", true, "https", page.host, "/document"))
        assertFalse(page.acceptsRequest("GET", false, "https", page.host, "/document"))
        assertFalse(page.acceptsRequest("POST", true, "https", page.host, "/document"))
        assertFalse(page.acceptsRequest("GET", true, "http", page.host, "/document"))
        assertFalse(page.acceptsRequest("GET", true, "https", "other." + page.host, "/document"))
        for (path in listOf("/style.css", "/favicon.ico", "/../document", "/%64ocument", "/document/")) {
            assertFalse(page.acceptsRequest("GET", true, "https", page.host, path))
        }
    }

    @Test fun mimeAndCharsetAreResolvedIndependentlyOfTheVirtualEntryPath() {
        val types = mapOf(
            "htm" to "text/html", "HTML" to "text/html", "xhtml" to "application/xhtml+xml",
            "xht" to "application/xhtml+xml", "txt" to "text/plain", "svg" to "image/svg+xml",
            "xml" to "application/xml", "json" to "application/json",
        )
        for ((extension, mime) in types) {
            assertEquals(mime, documentType("file.$extension", "application/octet-stream", "*/*")?.mime)
        }
        assertEquals(html, documentType("42", "text/html", null))
        assertEquals(html, documentType("index.html", "text/plain", null))
        assertEquals(html, documentType("42", null, "text/html; charset=invalid-charset"))
        assertEquals(DocumentType("text/html", "GBK"),
            documentType("42", "text/html", "TEXT/HTML; Charset=\"gbk\""))
        assertEquals(DocumentType("text/plain", "UTF-8"), documentType("readme.txt", null, null))
        assertEquals(DocumentType("text/plain", "UTF-8"), documentType("42", null, "text/markdown"))
        assertEquals(DocumentType("text/plain", "UTF-16LE"),
            documentType("notes.md", "text/markdown; charset=utf-16le", null))
        assertEquals(DocumentType("text/plain", "UTF-8"), documentType("notes.html", "text/markdown", null))
        assertEquals(DocumentType("text/plain", "UTF-16LE"), documentType("notes", "text/plain; charset=utf-16le", null))
        assertEquals(DocumentType("text/xml", null), documentType("doc", "text/xml", "*/*"))
        assertNull(documentType("unknown.pdf", "application/pdf", null))
    }

    @Test fun rangeResponsesOwnTheirStreamsAndRespectOffsetsAndUnknownLength() {
        fun input() = "0123456789".byteInputStream()
        val full = streamResponse(html, 10, null, input())
        assertEquals(200, full.status)
        assertEquals("10", full.headers["Content-Length"])
        assertEquals("no-store", full.headers["Cache-Control"])
        assertEquals("0123456789", full.body.use { it.readBytes().decodeToString() })
        val partial = streamResponse(html, 10, "bytes=3-5", input())
        assertEquals(206, partial.status)
        assertEquals("bytes 3-5/10", partial.headers["Content-Range"])
        assertEquals("3", partial.headers["Content-Length"])
        assertEquals("345", partial.body.use { it.readBytes().decodeToString() })
        val unknown = streamResponse(html, null, "bytes=1-4", input())
        assertEquals(200, unknown.status)
        assertFalse(unknown.headers.containsKey("Content-Length"))
        assertEquals("0123456789", unknown.body.use { it.readBytes().decodeToString() })
        var closed = false
        val tracked = object : ByteArrayInputStream(byteArrayOf(0)) {
            override fun close() { closed = true }
        }
        val invalid = streamResponse(html, 1, "bytes=1-", tracked)
        assertTrue(closed)
        assertEquals(416, invalid.status)
        assertEquals("bytes */1", invalid.headers["Content-Range"])
        assertEquals(-1, invalid.body.read())
    }

    @Test fun errorPageClassifiesWrappedErrnoAndEscapesUntrustedNames() {
        for (code in listOf("EACCES", "EPERM", "ENOENT")) {
            val cause = IOException(code)
            val wrapped = FileNotFoundException("open failed").apply { initCause(cause) }
            val error = documentError(wrapped, false) { if (it === cause) code else null }
            assertEquals(if (code == "ENOENT") DocumentError.Missing else DocumentError.Denied, error)
        }
        assertEquals(DocumentError.Denied, documentError(SecurityException(), false))
        assertEquals(DocumentError.Expired, documentError(SecurityException(), true))
        assertEquals(DocumentError.Missing, documentError(NoSuchFileException("x"), false))
        assertEquals(DocumentError.Unavailable, documentError(FileNotFoundException(), true))
        for (error in DocumentError.entries) {
            val response = errorResponse(error, "a&b<script>attack()</script>")
            assertEquals(DocumentType("text/html", "UTF-8"), response.type)
            assertEquals(error.status, response.status)
            val body = response.body.use { it.readBytes().decodeToString() }
            assertTrue(body.contains("color-scheme: light dark"))
            assertTrue(body.contains(error.description))
            assertTrue(body.contains("打开方式"))
            assertTrue(body.contains("a&amp;b&lt;script&gt;"))
            assertFalse(body.contains("<script>"))
        }
    }
}
