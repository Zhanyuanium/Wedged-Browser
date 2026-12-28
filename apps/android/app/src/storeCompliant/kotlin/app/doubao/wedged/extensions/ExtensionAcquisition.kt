package app.doubao.wedged.extensions

import android.content.Intent
import app.doubao.wedged.core.Distribution

// [STORE-GATE: ANDROID-PLAY] Only the system document picker is linked in this variant.
object ExtensionAcquisition {
    const val localOnly = true
    fun picker(): Intent = Distribution.packagePicker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
