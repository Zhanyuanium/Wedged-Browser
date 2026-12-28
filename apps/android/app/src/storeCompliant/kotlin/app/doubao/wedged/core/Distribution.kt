package app.doubao.wedged.core

// [STORE-GATE: ANDROID-PLAY] Explicit SAF import only. Validate the selected package after staging.
internal object Distribution {
    const val localImportsOnly = true
    val packagePicker get() = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(android.content.Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(android.content.Intent.EXTRA_MIME_TYPES, arrayOf(
            "application/zip", "application/x-chrome-extension", "application/octet-stream",
        ))
}
