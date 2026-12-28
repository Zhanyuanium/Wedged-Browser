package app.doubao.wedged.localfiles

import app.doubao.wedged.core.SurfaceOwner
import app.doubao.wedged.core.SurfaceRole
import app.doubao.wedged.core.WebViewLease
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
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

    @Test fun bfsIndexEnforcesDepthAndFileCountLimits() {
        // 1. Verify default MAX_INDEX_DEPTH (32) stops descending into deeper chains (e.g. 40 levels).
        val tree = HashMap<String, List<ChildEntry>>()
        for (depth in 0..40) {
            val parentId = if (depth == 0) "root" else "dir-$depth"
            val children = mutableListOf(
                ChildEntry("file-$depth", "level.js", "text/javascript", 10L, isDirectory = false),
            )
            if (depth < 40) {
                children += ChildEntry("dir-${depth + 1}", "d${depth + 1}", null, null, isDirectory = true)
            }
            tree[parentId] = children
        }
        val boundedDepthIndex = buildProjectIndex("root") { parent -> tree[parent].orEmpty() }
        val level32Path = (1..MAX_INDEX_DEPTH).joinToString("/") { "d$it" } + "/level.js"
        val level33Path = (1..(MAX_INDEX_DEPTH + 1)).joinToString("/") { "d$it" } + "/level.js"
        assertEquals("file-$MAX_INDEX_DEPTH", boundedDepthIndex[level32Path]?.id)
        assertNull("Files deeper than MAX_INDEX_DEPTH must not be indexed", boundedDepthIndex[level33Path])
        assertEquals(MAX_INDEX_DEPTH + 1, boundedDepthIndex.size)

        // 2. Verify maxFiles cap halts indexing immediately once reached.
        val flatFiles = (1..50).map {
            ChildEntry("id-$it", "f$it.txt", "text/plain", it.toLong(), isDirectory = false)
        }
        val boundedCountIndex = buildProjectIndex("root", maxFiles = 12) { parent ->
            if (parent == "root") flatFiles else emptyList()
        }
        assertEquals(12, boundedCountIndex.size)
        assertEquals("id-1", boundedCountIndex["f1.txt"]?.id)
        assertEquals("id-12", boundedCountIndex["f12.txt"]?.id)
        assertNull(boundedCountIndex["f13.txt"])
    }

    @Test fun bfsIndexDeterministicallyRetainsFirstDuplicateSiblingWithoutThrowing() {
        val entries = mapOf(
            "root" to listOf(
                ChildEntry("doc-first", "index.html", "text/html", 120L, isDirectory = false),
                ChildEntry("doc-duplicate", "index.html", "text/html", 999L, isDirectory = false),
                ChildEntry("dir-src-1", "src", null, null, isDirectory = true),
                ChildEntry("dir-src-2", "src", null, null, isDirectory = true),
                ChildEntry("doc-readme", "README.md", "text/markdown", 42L, isDirectory = false),
            ),
            "dir-src-1" to listOf(
                ChildEntry("js-first", "app.js", "text/javascript", 64L, isDirectory = false),
                ChildEntry("js-second", "app.js", "text/javascript", 128L, isDirectory = false),
            ),
            "dir-src-2" to listOf(
                ChildEntry("js-shadow", "shadow.js", "text/javascript", 32L, isDirectory = false),
            ),
        )
        val index = buildProjectIndex("root") { parent -> entries[parent].orEmpty() }
        assertEquals("doc-first", index["index.html"]?.id)
        assertEquals(120L, index["index.html"]?.size)
        assertEquals("doc-readme", index["README.md"]?.id)
        assertEquals("js-first", index["src/app.js"]?.id)
        assertNull("Second duplicate directory must be skipped deterministically", index["src/shadow.js"])
    }

    @Test fun seekInputStreamUsesChannelPositionWithNonZeroStartOffsetAndFallsBackWhenUnseekable() {
        val temp = Files.createTempFile("wedged-seek", ".bin").toFile()
        try {
            temp.writeBytes("HEADER_0123456789ABCDEF".encodeToByteArray())

            // 1. O(1) FileChannel.position seek on FileInputStream, including startOffset > 0.
            var sequentialSkipsOrReads = 0
            val countingFis = object : FileInputStream(temp) {
                override fun skip(n: Long): Long {
                    sequentialSkipsOrReads++
                    return super.skip(n)
                }
                override fun read(): Int {
                    sequentialSkipsOrReads++
                    return super.read()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    sequentialSkipsOrReads++
                    return super.read(b, off, len)
                }
            }
            countingFis.use { fis ->
                // Simulate AssetFileDescriptor.startOffset = 7 ("HEADER_").
                fis.channel.position(7L)
                seekInputStream(fis, 5L)
                assertEquals("seekInputStream must use FileChannel.position without sequential read/skip",
                    0, sequentialSkipsOrReads)
                assertEquals(12L, fis.channel.position())
                assertEquals("5678", Slice(fis, 4L).readBytes().decodeToString())
            }

            // 2. Fallback to skipNBytes when FileInputStream's channel throws IOException (e.g. pipe ESPIPE).
            val unseekableChannel = object : FileChannel() {
                override fun position(): Long = throw IOException("ESPIPE: Illegal seek")
                override fun position(newPosition: Long): FileChannel = throw IOException("ESPIPE: Illegal seek")
                override fun read(dst: ByteBuffer): Int = throw UnsupportedOperationException()
                override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long =
                    throw UnsupportedOperationException()
                override fun read(dst: ByteBuffer, position: Long): Int = throw UnsupportedOperationException()
                override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
                override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long =
                    throw UnsupportedOperationException()
                override fun write(src: ByteBuffer, position: Long): Int = throw UnsupportedOperationException()
                override fun size(): Long = 0L
                override fun truncate(size: Long): FileChannel = throw UnsupportedOperationException()
                override fun force(metaData: Boolean) = Unit
                override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long = 0L
                override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long = 0L
                override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer =
                    throw UnsupportedOperationException()
                override fun lock(position: Long, size: Long, shared: Boolean): FileLock =
                    throw UnsupportedOperationException()
                override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? = null
                override fun implCloseChannel() = Unit
            }
            val pipeLikeFis = object : FileInputStream(temp) {
                override fun getChannel(): FileChannel = unseekableChannel
            }
            pipeLikeFis.use { fis ->
                seekInputStream(fis, 7L)
                assertEquals("0123", Slice(fis, 4L).readBytes().decodeToString())
            }

            // 3. Fallback to skipNBytes for generic non-FileInputStream & zero-offset no-op.
            val generic = "abcdef".byteInputStream()
            seekInputStream(generic, 0L)
            seekInputStream(generic, 3L)
            assertEquals("def", generic.readBytes().decodeToString())
        } finally {
            temp.delete()
        }
    }

    @Test fun revokeSynchronouslyUpdatesRevokedProjectIdsClearsPromptClosesHandlesAndReauthorizeClears() {
        data class TestPrompt(val lease: WebViewLease, val entry: String, val treeId: String)

        val tracker = LocalProjectStateTracker<TestPrompt> { it.lease }
        val lease1 = WebViewLease(SurfaceOwner("Wedged", "tab-1", SurfaceRole.Tab), 0, 1L)
        val lease2 = WebViewLease(SurfaceOwner("Wedged", "tab-2", SurfaceRole.Tab), 1, 2L)

        var handle1Closes = 0
        var handle2Closes = 0
        val tracked1 = tracker.trackHandle("proj-1", lease1) { handle1Closes++ }
        tracker.trackHandle("proj-2", lease2) { handle2Closes++ }

        val prompt1 = TestPrompt(lease1, "index.html", "tree://proj-1")
        tracker.showPrompt(prompt1, projectId = "proj-1")
        assertEquals(prompt1, tracker.folderPrompt.value)
        assertTrue(tracker.revokedProjectIds.value.isEmpty())

        // Revoking proj-1 immediately updates revokedProjectIds, clears its prompt, and detaches its handles.
        val detached = tracker.revoke("proj-1")
        detached.forEach { it.close() }
        assertEquals(setOf("proj-1"), tracker.revokedProjectIds.value)
        assertNull("Associated folderPrompt must be cleared on revoke", tracker.folderPrompt.value)
        assertEquals(1, handle1Closes)
        assertEquals("Unrelated project handles must stay open", 0, handle2Closes)

        // Closing the detached handle again from the tab disposer is idempotent.
        tracked1.close()
        assertEquals(1, handle1Closes)

        // An unrelated project's prompt is preserved when proj-1 is revoked again, but cleared when matching predicate.
        val prompt2 = TestPrompt(lease2, "app.html", "tree://proj-2")
        tracker.showPrompt(prompt2, projectId = "proj-2")
        tracker.revoke("proj-1")
        assertEquals(prompt2, tracker.folderPrompt.value)

        // Re-authorizing proj-1 clears it from revokedProjectIds so new handles attach normally.
        tracker.onAuthorized("proj-1")
        assertFalse("proj-1" in tracker.revokedProjectIds.value)
        var reattachedCloses = 0
        val reattached = tracker.trackHandle("proj-1", lease1) { reattachedCloses++ }
        assertEquals(0, reattachedCloses)
        reattached.close()
        assertEquals(1, reattachedCloses)
    }
}
