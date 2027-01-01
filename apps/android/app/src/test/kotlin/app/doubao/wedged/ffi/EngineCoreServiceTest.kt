package app.doubao.wedged.ffi

import app.doubao.wedged.core.InstalledExtensionInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EngineCoreServiceTest {
    @Test fun archiveUnpackingPublishesTheRefreshedExtensionList() = runBlocking {
        val extension = InstalledExtensionInfo(
            "sample", "Sample", "1", "", true, "root/sample",
            hasBackground = false, targetProfile = "AndroidIsolated",
        )
        val initial = StubEngineClient.emptyView
        val client = object : WedgedEngineClient by StubEngineClient(initial.copy(extensions = listOf(extension))) {
            override fun unpackExtensionArchive(sourcePath: String, extensionsRootDir: String): ByteArray {
                assertEquals("sample.zip", sourcePath)
                assertEquals("root", extensionsRootDir)
                return Wire.encode(extension)
            }
        }
        val core = EngineCoreService(client, initial)
        assertEquals(extension, core.unpackExtensionArchive("sample.zip", "root"))
        assertEquals(listOf(extension), core.viewModel.value.extensions)
        core.close()
    }

    @Test fun parsedManifestUsesLargestPngAndPreservesNullTheme() {
        val manifest = """{"name":"Web","shortName":null,"startUrl":"https://example.org/",
            "scope":"https://example.org/","themeColor":null,"icons":[
            {"src":"large.svg","type":"image/svg+xml","sizes":"512x512","purpose":null},
            {"src":"small.png","type":null,"sizes":"32x32","purpose":"any"},
            {"src":"icon","type":"image/png","sizes":"16x16 192X192","purpose":null}]}"""
        val candidate = Wire.candidate(manifest.encodeToByteArray())
        assertEquals("icon", candidate.iconUrl)
        assertNull(candidate.themeColor)
        assertNull(candidate.iconPngBytes)
    }

    @Test fun failedInitialDecodeClosesProfileOffCallerThread() = runBlocking {
        val caller = Thread.currentThread()
        var closed = false
        val factory = WedgedEngineClient.Factory { _, _ ->
            assertNotSame(caller, Thread.currentThread())
            object : WedgedEngineClient by StubEngineClient() {
                override fun getViewModel() = byteArrayOf()
                override fun close() {
                    assertNotSame(caller, Thread.currentThread())
                    closed = true
                }
            }
        }
        val result = runCatching { EngineCoreService.open(factory, "test.db") }
        assertTrue(result.isFailure)
        assertTrue(closed)
    }

    @Test fun onlyLatestOmniBarQueryReturns() = runBlocking {
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val client = object : WedgedEngineClient by StubEngineClient() {
            override fun queryOmniBar(query: String, limit: Int): ByteArray {
                if (query == "old") {
                    started.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                return "[]".encodeToByteArray()
            }
        }
        val core = EngineCoreService(client, StubEngineClient.emptyView)
        val first = async(start = CoroutineStart.UNDISPATCHED) { core.queryOmniBar("old", 5) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val second = async(start = CoroutineStart.UNDISPATCHED) { core.queryOmniBar("new", 5) }
        resume.countDown()
        first.join()
        assertTrue(first.isCancelled)
        assertTrue(second.await().isEmpty())
        core.close()
    }
}
