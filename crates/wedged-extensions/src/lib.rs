//! Unified CRX3 unpacker, Zip-Slip guard, target-aware Manifest sanitizer
//! (WinWebView2 / AppleWKExt / AndroidIsolated), and WebView2 Multi-Tab Prelude Shim synthesizer.

pub fn extensions_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
