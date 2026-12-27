//! Native adblock-rust (Brave) content blocking engine with snapshot persistence,
//! per-site allowlisting, and cosmetic CSS / scriptlet extraction.

pub fn adblock_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
