//! WebKit scopes ignore-previous-rules to one compiled rule list.
use super::AdblockEngine;
use adblock::content_blocking::{CbAction, CbRule, CbTrigger, CbType};
use serde::{Serialize, Serializer};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::sync::Arc;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SafariExport {
    pub version: u32,
    pub revision: String,
    pub enabled: bool,
    pub allowlist: Vec<String>,
    pub diagnostics: SafariDiagnostics,
    /// Each inner array can be passed directly to WKContentRuleListStore.
    pub batches: Vec<SafariBatch>,
}

#[derive(Debug)]
pub struct SafariBatch {
    rules: Vec<CbRule>,
    exceptions: Arc<[CbRule]>,
}

impl Serialize for SafariBatch {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        // Keep one shared exception tail and only one JSON tree at a time
        // when encoding large lists for a memory-constrained WebKit host.
        serializer.collect_seq(
            self.rules
                .iter()
                .chain(self.exceptions.iter())
                .map(canonical),
        )
    }
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SafariDiagnostics {
    pub source_rules: usize,
    pub converted_rules: usize,
    /// Source lines omitted by the converter (including disabled filters).
    pub unsupported_rules: usize,
    pub exceptions_per_batch: usize,
}

fn canonical(rule: &CbRule) -> Value {
    let mut value = serde_json::to_value(rule).expect("serializable WebKit rule");
    // adblock-rust stores resource types in a randomly seeded HashSet.
    for key in [
        "resource-type",
        "if-domain",
        "unless-domain",
        "if-top-url",
        "unless-top-url",
    ] {
        if let Some(items) = value["trigger"].get_mut(key).and_then(Value::as_array_mut) {
            items.sort_unstable_by(|a, b| a.as_str().cmp(&b.as_str()));
        }
    }
    value
}

impl AdblockEngine {
    pub fn export_safari_content_blocker_batches(
        &self,
        max_rules_per_batch: u32,
    ) -> Result<SafariExport, &'static str> {
        let limit = max_rules_per_batch.min(150_000) as usize;
        if limit == 0 {
            return Err("empty Safari batch limit");
        }
        let enabled = self.enabled();
        // A leading '*' has wildcard semantics in WebKit. Only emit exact hosts.
        let allowlist: Vec<_> = self
            .settings
            .allowlist
            .iter()
            .filter(|host| !host.contains('*'))
            .cloned()
            .collect();
        let mut revision = Sha256::new();
        let version = 1;
        revision.update(serde_json::to_vec(&(version, limit, enabled, &allowlist)).unwrap());
        let mut source_rules = 0;
        for list in self
            .settings
            .lists
            .iter()
            .chain(self.settings.custom.values())
        {
            revision.update((list.len() as u64).to_be_bytes());
            revision.update(list.as_bytes());
            source_rules += list
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty() && !s.starts_with(['!', '[']) && !s.starts_with("# "))
                .count();
        }
        let (mut rules, used) = Self::filters(&self.settings)
            .into_content_blocking()
            .map_err(|_| "Safari rule conversion failed")?;
        if !allowlist.is_empty() {
            rules.push(CbRule {
                action: CbAction {
                    typ: CbType::IgnorePreviousRules,
                    selector: None,
                },
                trigger: CbTrigger {
                    url_filter: ".*".into(),
                    if_domain: Some(allowlist.clone()),
                    ..Default::default()
                },
            });
        }
        let split = rules.partition_point(|rule| rule.action.typ != CbType::IgnorePreviousRules);
        let exceptions = rules.len() - split;
        let mut batches = Vec::new();
        if enabled && split != 0 {
            if limit <= exceptions {
                return Err("Safari batch limit must fit the exceptions and at least one rule");
            }
            let capacity = limit - exceptions;
            // Prevent pathological expansion when the caller barely fits the exceptions.
            if split.div_ceil(capacity).saturating_mul(exceptions) > 2_000_000 {
                return Err("too many repeated Safari exceptions; increase the batch limit");
            }
            let tail: Arc<[CbRule]> = rules.split_off(split).into();
            let mut iter = rules.into_iter();
            while iter.len() != 0 {
                batches.push(SafariBatch {
                    rules: iter.by_ref().take(capacity).collect(),
                    exceptions: tail.clone(),
                });
            }
        }
        Ok(SafariExport {
            version,
            revision: format!("{:x}", revision.finalize()),
            enabled,
            allowlist,
            batches,
            diagnostics: SafariDiagnostics {
                source_rules,
                converted_rules: used.len(),
                unsupported_rules: source_rules.saturating_sub(used.len()),
                exceptions_per_batch: exceptions,
            },
        })
    }
}
