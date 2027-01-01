package app.doubao.wedged.ffi

internal object FlavorExtensionArchive {
    fun unpack(engine: WedgedEngine, sourcePath: String, extensionsRootDir: String): ByteArray =
        throw UnsupportedOperationException("Extension archive unpacking is unavailable in store-compliant builds")
}
