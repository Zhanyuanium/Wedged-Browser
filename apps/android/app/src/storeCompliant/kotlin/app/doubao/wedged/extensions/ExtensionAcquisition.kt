package app.doubao.wedged.extensions

import android.content.Intent
import androidx.compose.runtime.Composable
import app.doubao.wedged.core.Distribution

// [STORE-GATE: ANDROID-PLAY] Only the system document picker is linked in this variant.
object ExtensionAcquisition {
    const val localOnly = true
    @Composable
    internal fun AdditionalSources(host: AndroidExtensionHost, run: (suspend () -> Unit) -> Unit) = Unit
    fun picker(): Intent = Distribution.packagePicker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
