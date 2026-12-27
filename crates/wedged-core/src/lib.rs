//! Headless Crux-style browser state machine, neutral semantic UI schemas,
//! Day-1 E2EE sync-ready SQLite (WAL + FTS5 + UUIDv7 + HLC + Fractional Indexing + Tombstones),
//! and 3-tier WebView memory squeeze policy.

pub fn core_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
