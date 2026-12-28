package app.doubao.wedged.extensions

import android.content.Intent
import app.doubao.wedged.core.InstalledExtensionInfo
import java.io.InputStream

// [STORE-GATE: ANDROID-PLAY] Only explicit local document selection is linked in this variant.
object ExtensionAcquisition {
    const val supportsRemoteInstall: Boolean = false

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

    suspend fun installRemote(
        id: String,
        stage: suspend (String, InputStream) -> InstalledExtensionInfo,
    ): InstalledExtensionInfo {
        throw UnsupportedOperationException("Remote extension installation is unavailable in this build")
    }
}
