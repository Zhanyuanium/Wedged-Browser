package app.doubao.wedged.ffi

internal object FlavorExtensionArchive {
    fun unpack(engine: WedgedEngine, sourcePath: String, extensionsRootDir: String): ByteArray =
        engine.installExtensionPackageForTarget(sourcePath, extensionsRootDir, "android_isolated")
}
