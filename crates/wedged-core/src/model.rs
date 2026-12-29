use crate::schema::*;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Space {
    pub id: String,
    pub name: String,
    pub icon_glyph: String,
    pub accent_hex: String,
    pub order_key: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Model {
    pub(crate) device_node_id: String,
    pub(crate) active_space_id: String,
    pub(crate) active_tab_id: Option<String>,
    pub(crate) spaces: BTreeMap<String, Space>,
    pub(crate) tabs: BTreeMap<String, TabNodeSnapshot>,
    pub(crate) settings: BTreeMap<String, String>,
    pub(crate) extensions: BTreeMap<String, InstalledExtensionInfo>,
    pub(crate) pwas: BTreeMap<String, PwaAppInfo>,
    pub(crate) projects: BTreeMap<String, LocalProjectInfo>,
    pub(crate) pending: i64,
}

impl Model {
    pub fn new(device_node_id: impl Into<String>) -> Self {
        Self {
            device_node_id: device_node_id.into(),
            active_space_id: String::new(),
            active_tab_id: None,
            spaces: BTreeMap::new(),
            tabs: BTreeMap::new(),
            settings: crate::schema::defaults(),
            extensions: BTreeMap::new(),
            pwas: BTreeMap::new(),
            projects: BTreeMap::new(),
            pending: 0,
        }
    }
    pub fn setting(&self, key: &str) -> Option<&str> {
        self.settings.get(key).map(String::as_str)
    }
    /// Return the projected tab, including its current focus flag and depth.
    pub fn tab(&self, id: &str) -> Option<TabNodeSnapshot> {
        view(self)
            .spaces
            .into_iter()
            .flat_map(|s| s.pinned_tabs.into_iter().chain(s.tree_tabs))
            .find(|t| t.id == id)
    }
    pub(crate) fn ordered_spaces(&self) -> Vec<&Space> {
        let mut spaces: Vec<_> = self.spaces.values().collect();
        spaces.sort_by_key(|s| (&s.order_key, &s.id));
        spaces
    }

    /// Resolve missing parents and concurrent cyclic moves in a projection.
    /// Keep the original LWW edges on disk so later arrivals can repair them.
    pub(crate) fn resolve_tree(&mut self) {
        self.tabs
            .retain(|_, t| self.spaces.contains_key(&t.space_id));
        let ids: Vec<_> = self.tabs.keys().cloned().collect();
        for id in &ids {
            let t = &self.tabs[id];
            if t.is_pinned
                || t.parent_tab_id.as_ref().is_some_and(|p| {
                    self.tabs
                        .get(p)
                        .is_none_or(|parent| parent.space_id != t.space_id || parent.is_pinned)
                })
            {
                self.tabs.get_mut(id).unwrap().parent_tab_id = None;
            }
        }
        let mut done = BTreeSet::new();
        for id in ids {
            let mut path = Vec::new();
            let mut current = Some(id);
            while let Some(node) = current {
                if !done.insert(node.clone()) {
                    if let Some(start) = path.iter().position(|v| v == &node) {
                        // Drop exactly one edge per cycle, independent of arrival order.
                        let cut = path[start..].iter().max().unwrap();
                        self.tabs.get_mut(cut).unwrap().parent_tab_id = None;
                    }
                    break;
                }
                current = self.tabs[&node].parent_tab_id.clone();
                path.push(node);
            }
        }
    }
}

pub fn view(model: &Model) -> BrowserViewModel {
    let mut children: BTreeMap<(&str, Option<&str>, bool), Vec<&TabNodeSnapshot>> = BTreeMap::new();
    for tab in model.tabs.values() {
        children
            .entry((&tab.space_id, tab.parent_tab_id.as_deref(), tab.is_pinned))
            .or_default()
            .push(tab);
    }
    for group in children.values_mut() {
        group.sort_by_key(|t| (&t.order_key, &t.id));
    }
    let snapshot = |tab: &TabNodeSnapshot, depth| TabNodeSnapshot {
        depth,
        is_active: model.active_tab_id.as_ref() == Some(&tab.id),
        ..tab.clone()
    };
    let spaces = model
        .ordered_spaces()
        .into_iter()
        .map(|s| {
            let group = |parent, pinned| {
                children
                    .get(&(s.id.as_str(), parent, pinned))
                    .into_iter()
                    .flatten()
                    .copied()
            };
            let pinned_tabs = group(None, true).map(|t| snapshot(t, 0)).collect();
            let mut tree_tabs = Vec::new();
            let mut stack: Vec<_> = group(None, false).rev().map(|t| (t, 0)).collect();
            while let Some((tab, depth)) = stack.pop() {
                tree_tabs.push(snapshot(tab, depth));
                stack.extend(group(Some(&tab.id), false).rev().map(|t| (t, depth + 1)));
            }
            SpaceSnapshot {
                id: s.id.clone(),
                name: s.name.clone(),
                accent_hex: s.accent_hex.clone(),
                icon_glyph: s.icon_glyph.clone(),
                order_key: s.order_key.clone(),
                pinned_tabs,
                tree_tabs,
            }
        })
        .collect();
    let host = model
        .active_tab_id
        .as_ref()
        .and_then(|id| model.tabs.get(id))
        .and_then(|t| url::Url::parse(&t.url).ok())
        .filter(|url| matches!(url.scheme(), "http" | "https"))
        .and_then(|url| url.host_str().map(String::from));
    BrowserViewModel {
        active_space_id: model.active_space_id.clone(),
        active_tab_id: model.active_tab_id.clone(),
        spaces,
        adblock: AdblockSummary {
            enabled: model.settings["adblock.enabled"] == "true",
            total_blocked_count: model
                .settings
                .get("adblock.total")
                .and_then(|v| v.parse().ok())
                .unwrap_or_default(),
            current_site_allowlisted: host
                .is_some_and(|h| model.setting(&format!("adblock.allow.{h}")) == Some("true")),
            rule_count: 0,
        },
        extensions: model.extensions.values().cloned().collect(),
        pwa_apps: model.pwas.values().cloned().collect(),
        local_projects: model.projects.values().cloned().collect(),
        sync_pending_op_count: model.pending,
        device_node_id: model.device_node_id.clone(),
    }
}
