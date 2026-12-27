//! UniFFI 0.32.2 control plane & zero-reflection byte transport bridge
//! shared across Windows (.NET 11 [LibraryImport] Native AOT), macOS/iOS (Swift 6), and Android (Kotlin K2).

uniffi::setup_scaffolding!();

#[uniffi::export]
pub fn wedged_core_version() -> String {
    wedged_core::core_version().to_string()
}
