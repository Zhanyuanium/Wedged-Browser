//! Web App Manifest parser, multi-size ICO icon synthesizer, and deterministic
//! local project folder-hash origin generator.

pub fn pwa_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
