//! Recommendations only. The shell acknowledges successful changes with
//! SetTabMemoryTier after suspension or a durable navigation backup.
use crate::{Model, TabMemoryTier};

pub fn evaluate_memory_policy_tick(
    model: &Model,
    now_unix_ms: i64,
) -> Vec<(String, TabMemoryTier)> {
    use TabMemoryTier::*;
    let seconds = |key: &str| {
        model.settings[key]
            .parse::<u64>()
            .expect("validated threshold")
    };
    let suspend = seconds(crate::schema::SUSPEND);
    let dispose = seconds(crate::schema::DISPOSE).max(suspend);
    let mut changes = Vec::new();
    for tab in model.tabs.values() {
        if tab.is_audible || model.active_tab_id.as_ref() == Some(&tab.id) {
            continue;
        }
        // Pinned tabs receive twice the idle budget at both transitions.
        let idle = now_unix_ms.saturating_sub(tab.last_active_unix_ms).max(0) as u64
            / if tab.is_pinned { 2000 } else { 1000 };
        let target = match tab.memory_tier {
            Active if idle >= suspend => Suspended,
            Suspended if idle >= dispose => Disposed,
            _ => continue,
        };
        changes.push((tab.id.clone(), target));
    }
    changes
}
