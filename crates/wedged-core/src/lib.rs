//! Headless Wedged browser core. Run synchronous CoreRuntime calls on a
//! shell worker thread. The reducer, view and memory policy require no I/O.
pub mod effects;
pub mod frac_index;
pub mod hlc;
pub mod i18n;
pub mod memory_policy;
pub mod menus;
pub mod model;
pub mod omnibar;
pub mod reducer;
mod runtime;
pub mod schema;
mod storage;
pub mod sync;

pub use effects::Effect;
pub use memory_policy::evaluate_memory_policy_tick;
pub use model::{Model, Space, view};
pub use omnibar::normalize_url;
pub use reducer::{Action, Event, Navigation, update};
pub use runtime::CoreRuntime;
pub use schema::*;

#[derive(thiserror::Error, Debug)]
pub enum CoreError {
    #[error(transparent)]
    Sqlite(#[from] rusqlite::Error),
    #[error(transparent)]
    Json(#[from] serde_json::Error),
    #[error("{0}")]
    Invalid(&'static str),
    #[error("core runtime lock poisoned")]
    Poisoned,
}
pub type Result<T> = std::result::Result<T, CoreError>;

pub fn new_id() -> String {
    uuid::Uuid::now_v7().to_string()
}

pub fn core_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}
