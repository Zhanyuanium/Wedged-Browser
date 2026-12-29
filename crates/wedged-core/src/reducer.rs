//! Discrete, replayable inputs. The caller supplies IDs and time.
use crate::{
    frac_index::{key_between, would_create_cycle},
    sync::{Entity, EntityType},
    *,
};
use std::collections::BTreeSet;

#[derive(Debug, Clone, PartialEq)]
pub struct Event {
    pub now_unix_ms: i64,
    pub action: Action,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Action {
    CreateSpace {
        id: String,
        name: String,
        icon_glyph: String,
        accent_hex: String,
    },
    MoveSpace {
        space_id: String,
        target_index: usize,
    },
    SwitchSpace(String),
    DeleteSpace(String),
    OpenTab {
        id: String,
        url: String,
        space_id: Option<String>,
        parent_tab_id: Option<String>,
        activate: bool,
        pinned: bool,
    },
    ActivateTab(String),
    CloseTab(String),
    TogglePinTab(String),
    MoveTab {
        tab_id: String,
        target_space_id: String,
        new_parent_tab_id: Option<String>,
        target_index: usize,
    },
    UpdateTabNavigation {
        tab_id: String,
        navigation: Navigation,
    },
    SetTabMemoryTier {
        tab_id: String,
        tier: TabMemoryTier,
    },
    SaveTabHistorySnapshot {
        tab_id: String,
        snapshot: NavigationHistorySnapshot,
    },
    UpdateSetting {
        key: String,
        value: String,
    },
    AddBookmark {
        id: String,
        entry: NavigationHistoryEntry,
    },
    RecordVisit(NavigationHistoryEntry),
    RemoveBookmark(String),
    RemoveVisit(String),
    RegisterLocalProject(LocalProjectInfo),
    RegisterExtension {
        id: String,
        info: InstalledExtensionInfo,
    },
    SetExtensionEnabled {
        extension_id: String,
        enabled: bool,
    },
    RemoveExtension(String),
    UpdatePwaShortcutPath {
        id: String,
        path: String,
    },
    ToggleSiteAllowlist(String),
    RegisterPwa(PwaAppInfo),
    RecordBlockedRequest(String),
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct Navigation {
    pub url: String,
    pub title: String,
    pub favicon_url: Option<String>,
    pub is_loading: bool,
    pub can_go_back: bool,
    pub can_go_forward: bool,
    pub is_audible: bool,
}

fn focus(m: &mut Model, id: Option<String>, now: i64, changed: &mut BTreeSet<String>) {
    if let Some(old) = &m.active_tab_id
        && let Some(tab) = m.tabs.get_mut(old)
    {
        tab.last_active_unix_ms = now;
        changed.insert(old.clone());
    }
    if let Some(tab_id) = &id {
        let tab = m.tabs.get_mut(tab_id).unwrap();
        m.active_space_id = tab.space_id.clone();
        tab.memory_tier = TabMemoryTier::Active;
        tab.last_active_unix_ms = now;
        changed.insert(tab_id.clone());
    }
    m.active_tab_id = id;
}

pub(crate) fn candidate(m: &Model) -> Option<String> {
    m.tabs
        .values()
        .filter(|t| t.space_id == m.active_space_id)
        .max_by_key(|t| (t.last_active_unix_ms, &t.id))
        .map(|t| t.id.clone())
}

fn valid_parent(m: &Model, id: &str, space: &str, parent: Option<&str>, pinned: bool) -> bool {
    m.spaces.contains_key(space)
        && parent.is_none_or(|p| {
            !pinned
                && m.tabs
                    .get(p)
                    .is_some_and(|t| t.space_id == space && !t.is_pinned)
                && !would_create_cycle(id, Some(p), |key| m.tabs.get(key)?.parent_tab_id.as_deref())
        })
}

fn insert_key(
    m: &mut Model,
    id: &str,
    space: &str,
    parent: Option<&str>,
    pinned: bool,
    index: usize,
    changed: &mut BTreeSet<String>,
) -> String {
    let siblings: Vec<_> = m
        .tabs
        .values()
        .filter(|t| {
            t.id != id
                && t.space_id == space
                && t.is_pinned == pinned
                && t.parent_tab_id.as_deref() == parent
        })
        .map(|t| (t.order_key.clone(), t.id.clone()))
        .collect();
    order_key(siblings, index, |sibling, key| {
        m.tabs.get_mut(sibling).unwrap().order_key = key;
        changed.insert(sibling.into());
    })
}

fn order_key(
    mut siblings: Vec<(String, String)>,
    index: usize,
    mut rekey: impl FnMut(&str, String),
) -> String {
    siblings.sort();
    let i = index.min(siblings.len());
    let prev = i.checked_sub(1).map(|j| siblings[j].0.as_str());
    let next = siblings.get(i).map(|s| s.0.as_str());
    if let Some(key) = key_between(prev, next) {
        return key;
    }
    // Concurrent inserts may share a fraction. Split the tied run to the
    // right of the insertion point, preserving the UUID tie-break order.
    let end = i + siblings[i..]
        .iter()
        .take_while(|s| Some(s.0.as_str()) == next)
        .count();
    let mut upper = siblings.get(end).map(|s| s.0.clone());
    for (_, sibling) in siblings[i..end].iter().rev() {
        let key = key_between(prev, upper.as_deref()).unwrap();
        rekey(sibling, key.clone());
        upper = Some(key);
    }
    key_between(prev, upper.as_deref()).unwrap()
}

fn reparent_children(
    m: &mut Model,
    id: &str,
    parent: Option<String>,
    changed: &mut BTreeSet<String>,
) {
    for t in m
        .tabs
        .values_mut()
        .filter(|t| t.parent_tab_id.as_deref() == Some(id))
    {
        t.parent_tab_id = parent.clone();
        changed.insert(t.id.clone());
    }
}

fn set_origin(t: &mut TabNodeSnapshot) {
    t.local_origin = url::Url::parse(&t.url).ok().and_then(|u| {
        let host = u.host_str()?;
        if u.scheme() == "https"
            && (host.ends_with(".local.wedged.invalid")
                || host
                    .strip_suffix(".local.androidplatform.net")
                    .is_some_and(crate::sync::valid_folder_hash))
        {
            Some(u.origin().ascii_serialization())
        } else if crate::sync::is_project_url(&u) {
            Some(format!("wedged-project://{host}"))
        } else {
            None
        }
    });
    t.is_local_project = t.local_origin.is_some();
}

fn set_setting(m: &mut Model, key: String, value: String) -> Effect {
    m.settings.insert(key.clone(), value.clone());
    Effect::allocate(Entity::Setting { key, value })
}

fn normalize_committed_url(input: &str) -> Option<String> {
    let trimmed = input.trim();
    if let Some(file_url) = crate::sync::parse_file_url(trimmed) {
        return Some(file_url.into());
    }
    crate::sync::valid_navigable_url(trimmed).then(|| trimmed.to_owned())
}

pub fn update(m: &mut Model, event: Event) -> Vec<Effect> {
    use Action::*;
    let now = event.now_unix_ms;
    let mut out = Vec::new();
    let mut changed = BTreeSet::new();
    let previous = (m.active_space_id.clone(), m.active_tab_id.clone());
    let reject = |reason| vec![Effect::Rejected(reason)];
    match event.action {
        CreateSpace {
            id,
            name,
            icon_glyph,
            accent_hex,
        } => {
            if m.spaces.contains_key(&id) {
                return reject("duplicate space");
            }
            let last = m.spaces.values().map(|s| s.order_key.as_str()).max();
            let space = Space {
                id: id.clone(),
                name,
                icon_glyph,
                accent_hex,
                order_key: key_between(last, None).unwrap(),
            };
            out.push(Effect::put(&id, Entity::Space(space.clone())));
            m.spaces.insert(id.clone(), space);
            m.active_space_id = id;
            focus(m, None, now, &mut changed);
        }
        MoveSpace {
            space_id,
            target_index,
        } => {
            if !m.spaces.contains_key(&space_id) {
                return reject("unknown space");
            }
            let siblings = m
                .spaces
                .values()
                .filter(|s| s.id != space_id)
                .map(|s| (s.order_key.clone(), s.id.clone()))
                .collect();
            let mut rekey = |id: &str, key| {
                let s = m.spaces.get_mut(id).unwrap();
                s.order_key = key;
                out.push(Effect::put(id, Entity::Space(s.clone())));
            };
            let key = order_key(siblings, target_index, &mut rekey);
            rekey(&space_id, key);
        }
        SwitchSpace(id) => {
            if !m.spaces.contains_key(&id) {
                return reject("unknown space");
            }
            m.active_space_id = id;
            focus(m, candidate(m), now, &mut changed);
        }
        DeleteSpace(id) => {
            if m.spaces.len() <= 1 || m.spaces.remove(&id).is_none() {
                return reject("unknown or last space");
            }
            m.tabs.retain(|key, t| {
                if t.space_id != id {
                    return true;
                }
                for kind in [EntityType::Tab, EntityType::Navigation] {
                    out.push(Effect::Delete {
                        kind,
                        id: key.clone(),
                    });
                }
                false
            });
            out.push(Effect::Delete {
                kind: EntityType::Space,
                id: id.clone(),
            });
            if m.active_space_id == id {
                m.active_space_id = m.ordered_spaces()[0].id.clone();
                focus(m, candidate(m), now, &mut changed);
            }
        }
        OpenTab {
            id,
            url,
            space_id,
            parent_tab_id,
            activate,
            pinned,
        } => {
            let space = space_id.unwrap_or_else(|| m.active_space_id.clone());
            if m.tabs.contains_key(&id)
                || !valid_parent(m, &id, &space, parent_tab_id.as_deref(), pinned)
            {
                return reject("invalid tab, space or parent");
            }
            let order_key = insert_key(
                m,
                &id,
                &space,
                parent_tab_id.as_deref(),
                pinned,
                usize::MAX,
                &mut changed,
            );
            let url = normalize_url(m, &url);
            let mut tab = TabNodeSnapshot {
                id: id.clone(),
                space_id: space,
                parent_tab_id,
                order_key,
                title: url.clone(),
                url,
                is_pinned: pinned,
                last_active_unix_ms: now,
                ..Default::default()
            };
            set_origin(&mut tab);
            m.tabs.insert(id.clone(), tab);
            changed.insert(id.clone());
            if activate {
                focus(m, Some(id), now, &mut changed);
            }
        }
        ActivateTab(id) => {
            if !m.tabs.contains_key(&id) {
                return reject("unknown tab");
            }
            focus(m, Some(id), now, &mut changed);
        }
        CloseTab(id) => {
            let Some(t) = m.tabs.remove(&id) else {
                return reject("unknown tab");
            };
            reparent_children(m, &id, t.parent_tab_id, &mut changed);
            if m.active_tab_id.as_ref() == Some(&id) {
                focus(m, candidate(m), now, &mut changed);
            }
            for kind in [EntityType::Tab, EntityType::Navigation] {
                out.push(Effect::Delete {
                    kind,
                    id: id.clone(),
                });
            }
        }
        TogglePinTab(id) => {
            let Some(tab) = m.tabs.get(&id) else {
                return reject("unknown tab");
            };
            let pinned = !tab.is_pinned;
            let space = tab.space_id.clone();
            reparent_children(m, &id, tab.parent_tab_id.clone(), &mut changed);
            let key = insert_key(m, &id, &space, None, pinned, usize::MAX, &mut changed);
            let tab = m.tabs.get_mut(&id).unwrap();
            tab.is_pinned = pinned;
            tab.parent_tab_id = None;
            tab.order_key = key;
            changed.insert(id);
        }
        MoveTab {
            tab_id,
            target_space_id,
            new_parent_tab_id,
            target_index,
        } => {
            let Some(tab) = m.tabs.get(&tab_id) else {
                return reject("unknown tab");
            };
            let pinned = tab.is_pinned;
            if !valid_parent(
                m,
                &tab_id,
                &target_space_id,
                new_parent_tab_id.as_deref(),
                pinned,
            ) {
                return reject("invalid destination or cyclic move");
            }
            let key = insert_key(
                m,
                &tab_id,
                &target_space_id,
                new_parent_tab_id.as_deref(),
                pinned,
                target_index,
                &mut changed,
            );
            let tab = m.tabs.get_mut(&tab_id).unwrap();
            tab.parent_tab_id = new_parent_tab_id;
            tab.order_key = key;
            let mut stack = vec![tab_id];
            while let Some(id) = stack.pop() {
                let tab = m.tabs.get_mut(&id).unwrap();
                if tab.space_id != target_space_id {
                    tab.space_id = target_space_id.clone();
                    if m.active_tab_id.as_ref() == Some(&id) {
                        m.active_space_id = target_space_id.clone();
                    }
                    stack.extend(
                        m.tabs
                            .values()
                            .filter(|t| t.parent_tab_id.as_ref() == Some(&id))
                            .map(|t| t.id.clone()),
                    );
                }
                changed.insert(id);
            }
        }
        UpdateTabNavigation {
            tab_id,
            navigation: n,
        } => {
            let Some(t) = m.tabs.get_mut(&tab_id) else {
                return reject("unknown tab");
            };
            let visit;
            if crate::sync::is_blank_url(&n.url) {
                if crate::sync::is_blank_url(&t.url) {
                    t.url = "about:blank".into();
                    t.title = if n.title.trim().is_empty() {
                        t.url.clone()
                    } else {
                        n.title
                    };
                } else if t.title.trim().is_empty() {
                    t.title = t.url.clone();
                }
                visit = false;
            } else {
                let Some(next_url) = normalize_committed_url(&n.url) else {
                    return reject("invalid navigation URL");
                };
                visit = !n.is_loading && (t.url != next_url || t.is_loading || t.title == t.url);
                t.url = next_url;
                t.title = if n.title.trim().is_empty() {
                    t.url.clone()
                } else {
                    n.title
                };
            }
            t.favicon_url = n.favicon_url.or_else(|| t.favicon_url.take());
            t.is_loading = n.is_loading;
            t.is_audible = n.is_audible;
            t.can_go_back = n.can_go_back;
            t.can_go_forward = n.can_go_forward;
            if t.is_audible {
                t.memory_tier = TabMemoryTier::Active;
            }
            set_origin(t);
            if visit {
                out.push(Effect::allocate(Entity::History(NavigationHistoryEntry {
                    url: t.url.clone(),
                    title: t.title.clone(),
                })));
            }
            changed.insert(tab_id);
        }
        SetTabMemoryTier { tab_id, tier } => {
            let Some(t) = m.tabs.get_mut(&tab_id) else {
                return reject("unknown tab");
            };
            if tier != TabMemoryTier::Active
                && (t.is_audible || m.active_tab_id.as_ref() == Some(&tab_id))
            {
                return reject("protected tab");
            }
            t.memory_tier = tier;
            changed.insert(tab_id);
        }
        SaveTabHistorySnapshot {
            tab_id,
            mut snapshot,
        } => {
            let Some(tab) = m.tabs.get(&tab_id) else {
                return reject("unknown tab");
            };
            for entry in &mut snapshot.entries {
                let Some(url) = normalize_committed_url(&entry.url) else {
                    return reject("invalid navigation snapshot");
                };
                entry.url = url;
            }
            if !crate::sync::valid_navigation_snapshot(&snapshot) {
                return reject("invalid navigation snapshot");
            }
            let current_blank = usize::try_from(snapshot.current_index)
                .ok()
                .and_then(|i| snapshot.entries.get(i))
                .is_none_or(|entry| crate::sync::is_blank_url(&entry.url));
            if !crate::sync::is_blank_url(&tab.url) && current_blank {
                return reject("incomplete navigation snapshot");
            }
            out.push(Effect::put(&tab_id, Entity::Navigation(snapshot)));
        }
        UpdateSetting { key, value } => {
            if !schema::valid_setting(&key, &value) {
                return reject("invalid setting");
            }
            out.push(set_setting(m, key, value));
        }
        RecordVisit(mut entry) => {
            let Some(url) = normalize_committed_url(&entry.url) else {
                return reject("invalid visit URL");
            };
            entry.url = url;
            out.push(Effect::allocate(Entity::History(entry)));
        }
        AddBookmark { id, mut entry } => {
            let Some(url) = normalize_committed_url(&entry.url) else {
                return reject("invalid bookmark URL");
            };
            entry.url = url;
            out.push(Effect::put(&id, Entity::Bookmark(entry)));
        }
        RemoveBookmark(id) => out.push(Effect::Delete {
            kind: EntityType::Bookmark,
            id,
        }),
        RemoveVisit(id) => out.push(Effect::Delete {
            kind: EntityType::History,
            id,
        }),
        RegisterLocalProject(mut p) => {
            if let Some(existing) = m
                .projects
                .values()
                .find(|old| old.folder_hash == p.folder_hash && old.virtual_host == p.virtual_host)
            {
                if existing.folder_path != p.folder_path {
                    return reject("folder hash collision");
                }
                if p.virtual_host.is_empty() {
                    p.entry_url = p.entry_url.replacen(
                        &format!("wedged-project://{}/", p.id),
                        &format!("wedged-project://{}/", existing.id),
                        1,
                    );
                }
                p.id = existing.id.clone();
            }
            out.push(Effect::put(&p.id, Entity::LocalProject(p.clone())));
            m.projects.insert(p.id.clone(), p);
        }
        RegisterExtension { id, info } => {
            let id = m
                .extensions
                .iter()
                .find(|(_, ext)| ext.extension_id == info.extension_id)
                .map(|(key, _)| key.clone())
                .unwrap_or(id);
            out.push(Effect::put(&id, Entity::Extension(info.clone())));
            m.extensions.insert(id, info);
        }
        SetExtensionEnabled {
            extension_id,
            enabled,
        } => {
            let Some((id, info)) = m
                .extensions
                .iter_mut()
                .find(|(_, info)| info.extension_id == extension_id)
            else {
                return reject("unknown extension");
            };
            info.enabled = enabled;
            out.push(Effect::put(id, Entity::Extension(info.clone())));
        }
        RemoveExtension(extension_id) => {
            let Some(id) = m
                .extensions
                .iter()
                .find(|(_, info)| info.extension_id == extension_id)
                .map(|(id, _)| id.clone())
            else {
                return reject("unknown extension");
            };
            m.extensions.remove(&id);
            out.push(Effect::Delete {
                kind: EntityType::Extension,
                id,
            });
        }
        UpdatePwaShortcutPath { id, path } => {
            let Some(pwa) = m.pwas.get_mut(&id) else {
                return reject("unknown PWA");
            };
            pwa.shortcut_path = Some(path);
            out.push(Effect::put(&id, Entity::Pwa(pwa.clone())));
        }
        ToggleSiteAllowlist(host) => {
            let key = format!("adblock.allow.{}", host.trim().to_ascii_lowercase());
            let value = m.setting(&key) != Some("true");
            out.push(set_setting(m, key, value.to_string()));
        }
        RegisterPwa(p) => {
            out.push(Effect::put(&p.id, Entity::Pwa(p.clone())));
            m.pwas.insert(p.id.clone(), p);
        }
        RecordBlockedRequest(id) => {
            let Some(tab) = m.tabs.get_mut(&id) else {
                return reject("unknown tab");
            };
            tab.blocked_count = tab.blocked_count.saturating_add(1);
            changed.insert(id);
            let total = m
                .setting("adblock.total")
                .and_then(|v| v.parse::<i64>().ok())
                .unwrap_or(0);
            out.push(set_setting(
                m,
                "adblock.total".into(),
                total.saturating_add(1).to_string(),
            ));
        }
    }
    for id in changed {
        out.push(Effect::put(&id, Entity::Tab(m.tabs[&id].clone())));
    }
    if previous != (m.active_space_id.clone(), m.active_tab_id.clone()) {
        out.push(Effect::put(
            &m.device_node_id,
            Entity::Session {
                space_id: m.active_space_id.clone(),
                tab_id: m.active_tab_id.clone(),
            },
        ));
    }
    m.pending += out.len() as i64;
    out
}
