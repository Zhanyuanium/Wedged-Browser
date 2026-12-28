package app.doubao.wedged.webview

import android.os.Bundle
import android.os.Build
import android.os.Parcel
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.webkit.WebViewCompat
import app.doubao.wedged.core.NavigationHistoryEntry
import app.doubao.wedged.core.NavigationHistorySnapshot
import app.doubao.wedged.core.WebViewHost
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun pageUrl(value: String?): String? = value?.trim()?.takeIf {
    it.length <= 16_384 && it.toHttpUrlOrNull() != null
}

internal val NavigationHistorySnapshot.currentUrl: String?
    get() = if (scrollX.isFinite() && scrollY.isFinite()) pageUrl(entries.getOrNull(currentIndex)?.url) else null

/** Keep a bounded neighborhood, remapping the index as invalid entries are discarded. */
internal fun history(
    size: Int,
    index: Int,
    x: Int,
    y: Int,
    item: (Int) -> NavigationHistoryEntry?,
): NavigationHistorySnapshot? {
    if (index !in 0 until size) return null
    val entries = mutableListOf<NavigationHistoryEntry>()
    var current = -1
    for (i in maxOf(0, index - 20)..minOf(size - 1, index + 10)) {
        val entry = item(i) ?: continue
        val url = pageUrl(entry.url) ?: continue
        if (i == index) current = entries.size
        entries += NavigationHistoryEntry(url, entry.title.take(512))
    }
    if (current < 0) return null
    return NavigationHistorySnapshot(current, entries, x.coerceAtLeast(0).toDouble(), y.coerceAtLeast(0).toDouble())
}

internal fun WebView.historySnapshot(): NavigationHistorySnapshot? {
    val list = copyBackForwardList()
    return history(list.size, list.currentIndex, scrollX, scrollY) { i ->
        list.getItemAtIndex(i)?.let { NavigationHistoryEntry(it.url.orEmpty(), it.title.orEmpty()) }
    }?.takeIf { it.currentUrl == pageUrl(url) }
}

internal const val NATIVE_KIND = "android_webview_state"

// Parcel is provider/OS specific. Never decode after either changes, or for another URL.
internal fun nativeVersion() =
    "1/${Build.FINGERPRINT}/${WebView.getCurrentWebViewPackage()?.run { "$packageName/$longVersionCode" }}"

internal fun Bundle.encodeState(version: String, url: String): ByteArray? {
    val parcel = Parcel.obtain()
    return try {
        parcel.writeString(version)
        parcel.writeString(url)
        parcel.writeBundle(this)
        if (parcel.dataSize() > WebViewHost.MAX_STATE_BYTES || parcel.hasFileDescriptors()) null
        else parcel.marshall()
    } finally {
        parcel.recycle()
    }
}

internal fun ByteArray.decodeState(version: String, url: String): Bundle? {
    if (size !in 1..WebViewHost.MAX_STATE_BYTES) return null
    val parcel = Parcel.obtain()
    return try {
        parcel.unmarshall(this, 0, size)
        parcel.setDataPosition(0)
        if (parcel.readString() == version && parcel.readString() == url) parcel.readBundle() else null
    } catch (_: RuntimeException) {
        null
    } finally {
        parcel.recycle()
    }
}

/**
 * Measure the bundle before caching. Never put it in Activity state, and invoke only during
 * eviction/teardown or background checkpointing—never from scroll-settle callbacks.
 */
@MainThread
internal fun WebView.boundedState(): Bundle? {
    for (forward in listOf(true, false)) {
        val bundle = Bundle()
        WebViewCompat.saveState(this, bundle, WebViewHost.MAX_STATE_BYTES, forward)
        if (bundle.isEmpty) continue
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(bundle)
            if (parcel.dataSize() <= WebViewHost.MAX_STATE_BYTES) return bundle
        } finally {
            parcel.recycle()
        }
    }
    return null
}
