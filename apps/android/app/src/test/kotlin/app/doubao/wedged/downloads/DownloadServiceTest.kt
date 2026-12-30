package app.doubao.wedged.downloads

import android.app.DownloadManager
import app.doubao.wedged.core.DownloadRecord
import app.doubao.wedged.core.DownloadState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DownloadServiceTest {
    private fun record(state: DownloadState) = DownloadRecord(
        id = "42", fileName = "报告.txt", url = "https://example.org/report",
        mimeType = "text/plain", bytesDownloaded = 1024L, totalBytes = 4096L,
        state = state, createdAtMillis = 1_800_000_000_000L,
    )

    @Test fun removingTerminalOrInlineRecordsNeverTargetsSystemFiles() {
        for (state in listOf(DownloadState.Succeeded, DownloadState.Failed, DownloadState.Cancelled)) {
            assertNull(record(state).activeSystemId)
        }
        for (state in listOf(DownloadState.Queued, DownloadState.Running, DownloadState.Paused)) {
            assertEquals(42L, record(state).activeSystemId)
        }
        assertNull(record(DownloadState.Running).copy(id = "inline-id").activeSystemId)
    }

    @Test fun downloadHistoryRestoresOrderProgressAndOpenableUris() {
        val history = listOf(
            record(DownloadState.Running),
            record(DownloadState.Succeeded).copy(
                id = "inline-id", bytesDownloaded = 4096L, localUri = "content://downloads/17",
            ),
            record(DownloadState.Failed).copy(id = "12", totalBytes = -1L, mimeType = null, failureReason = "文件已存在"),
        )
        val encoded = encodeDownloads(history)
        assertEquals(history, decodeDownloads(encoded))
        assertEquals(history, decodeDownloads(encoded.replaceFirst("[", "[{}, ")))
        val paused = record(DownloadState.Paused).copy(failureReason = "2")
        assertNull(decodeDownloads(encodeDownloads(listOf(paused))).single().failureReason)
        assertEquals(emptyList<DownloadRecord>(), decodeDownloads(null))
        assertEquals(emptyList<DownloadRecord>(), decodeDownloads("invalid"))
    }

    @Test fun failuresExplainTheCauseAndPausesNeverSetFailureText() {
        fun failure(reason: Int) = downloadFailureReason(DownloadState.Failed, reason)
        assertEquals("存储空间不足", failure(DownloadManager.ERROR_INSUFFICIENT_SPACE))
        assertEquals("无法续传，请重新下载", failure(DownloadManager.ERROR_CANNOT_RESUME))
        assertEquals("文件已存在", failure(DownloadManager.ERROR_FILE_ALREADY_EXISTS))
        assertEquals("网络数据错误", failure(DownloadManager.ERROR_HTTP_DATA_ERROR))
        assertEquals("HTTP 错误 403", failure(403))
        assertEquals("下载失败，请稍后重试", failure(DownloadManager.ERROR_UNKNOWN))
        assertEquals("等待网络连接", downloadPauseReason(DownloadManager.PAUSED_WAITING_FOR_NETWORK))
        assertEquals("等待 Wi-Fi 连接", downloadPauseReason(DownloadManager.PAUSED_QUEUED_FOR_WIFI))
        assertNull(downloadFailureReason(DownloadState.Paused, DownloadManager.PAUSED_WAITING_TO_RETRY))
        assertNull(downloadFailureReason(DownloadState.Succeeded, 0))
    }

    @Test fun utf8FileNameWinsOverQuotedFallbackInEitherOrder() {
        val regular = "filename=\"fallback; name.txt\""
        val extended = "filename*=UTF-8'zh'%E6%8A%A5%E5%91%8A+%20A.txt"
        assertEquals("报告+ A.txt", dispositionFileName("attachment; $regular; $extended"))
        assertEquals("报告+ A.txt", dispositionFileName("inline; $extended; $regular"))
        assertEquals("fallback; name.txt", dispositionFileName("attachment; $regular; filename*=UTF-8''%XX"))
        assertEquals("simple.zip", dispositionFileName("attachment; FILENAME = simple.zip"))
    }

    @Test fun pathsAndControlCharactersCannotEscapeDownloads() {
        assertEquals("ok.txt", dispositionFileName("attachment; filename=\"../../..\\o\u0000k.txt\""))
        assertEquals("safe.txt", dispositionFileName("filename*=utf-8''..%2F..%5Csa%0D%0Afe.txt"))
        assertNull(safeFileName("../.."))
        assertNull(safeFileName("..\u0000/"))
        assertNull(dispositionFileName("attachment"))
    }

    @Test fun rawBase64AndDataUrisDecodeToTheSameBytes() {
        val bytes = byteArrayOf(0xfb.toByte(), 0xff.toByte())
        assertArrayEquals(bytes, decodeInlinePayload("+/8=\n").bytes)
        val uri = decodeInlinePayload("DATA:image/png;charset=utf-8;BASE64,+%2F8%3D")
        assertEquals("image/png", uri.mime)
        assertArrayEquals(bytes, uri.bytes)
        assertArrayEquals(bytes, decodeInlinePayload("data:application/octet-stream,%FB%FF").bytes)
    }

    @Test fun textPayloadKeepsPlusAndCommasAndRejectsMalformedData() {
        val text = decodeInlinePayload("data:text/plain;charset=utf-8,%E4%B8%AD+%20A,B")
        assertEquals("text/plain", text.mime)
        assertEquals("中+ A,B", text.bytes.decodeToString())
        assertEquals("hello", decodeInlinePayload("data:,hello").bytes.decodeToString())
        assertThrows(IllegalArgumentException::class.java) { decodeInlinePayload("data:text/plain") }
        assertThrows(IllegalArgumentException::class.java) { decodeInlinePayload("data:;base64,?!") }
    }

    @Test fun refererDropsCredentialsFragmentsAndCrossOriginSecrets() {
        val page = "https://me:pwd@example.org/path?private=yes#fragment"
        assertEquals("https://example.org/path?private=yes", downloadReferer(page, "https://example.org/file"))
        assertEquals("https://example.org/", downloadReferer(page, "https://cdn.example.org/file"))
        assertNull(downloadReferer(page, "http://example.org/file"))
        assertNull(downloadReferer("file:///tmp/report", "https://example.org/file"))
    }
}
