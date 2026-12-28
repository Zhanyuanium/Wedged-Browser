package app.doubao.wedged.extensions

import android.content.Intent
import app.doubao.wedged.core.InstalledExtensionInfo
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

// [STORE-GATE: ANDROID-PLAY] Compiled exclusively into direct distribution.
object ExtensionAcquisition {
    const val supportsRemoteInstall: Boolean = true

    internal val PACKAGE_MIME_TYPES = arrayOf(
        "application/zip",
        "application/x-chrome-extension",
        "application/octet-stream",
    )

    fun picker(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, PACKAGE_MIME_TYPES.copyOf())
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun installRemote(
        id: String,
        stage: suspend (String, InputStream) -> InstalledExtensionInfo,
    ): InstalledExtensionInfo = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[a-p]{32}"))) { "Invalid extension ID" }
        var url = "https://clients2.google.com/service/update2/crx".toHttpUrl().newBuilder()
            .addQueryParameter("response", "redirect")
            .addQueryParameter("prodversion", "150.0.0.0")
            .addQueryParameter("acceptformat", "crx3")
            .addQueryParameter("x", "id=$id&installsource=ondemand&uc")
            .build()
        repeat(5) {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.isRedirect) {
                    url = requireNotNull(url.resolve(requireNotNull(response.header("Location"))))
                    require(
                        url.isHttps && url.port == 443 && (
                            url.host.endsWith(".google.com") ||
                                url.host.endsWith(".googleusercontent.com") ||
                                url.host.endsWith(".gvt1.com")
                            ),
                    )
                } else {
                    check(response.code == 200)
                    return@withContext stage("$id.crx", response.body.byteStream())
                }
            }
        }
        error("Too many package redirects")
    }
}
