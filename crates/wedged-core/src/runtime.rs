use crate::{storage::Store, sync::SyncOp, *};
use rusqlite::OptionalExtension;
use std::collections::{BTreeMap, BTreeSet};
use std::{
    path::Path,
    sync::{Mutex, MutexGuard},
    time::{SystemTime, UNIX_EPOCH},
};

struct State {
    model: Model,
    store: Store,
    locale: i18n::Locale,
    initial_space: String,
}

impl State {
    fn snapshot(&self) -> BrowserViewModel {
        let mut vm = view(&self.model);
        for space in &mut vm.spaces {
            if space.id == self.initial_space {
                space.name = self
                    .locale
                    .space_name(&space.id, &space.name, &self.initial_space)
                    .into();
            }
            for tab in space.pinned_tabs.iter_mut().chain(&mut space.tree_tabs) {
                if sync::is_blank_url(&tab.url) && sync::is_blank_url(&tab.title) {
                    tab.title = self.locale.text("tab.new").into();
                }
            }
        }
        vm
    }
}

/// Share one runtime per profile via Arc. Commands are serialized, including
/// projection publication, so readers never observe a partially committed event.
pub struct CoreRuntime(Mutex<State>);

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

impl CoreRuntime {
    pub fn open(path: impl AsRef<Path>) -> Result<Self> {
        let (store, model) = Store::open(path.as_ref())?;
        let empty = model.spaces.is_empty();
        // The bootstrap space is the first row, including tombstones. Reordering
        // spaces or creating another "Personal" must not change its identity.
        let initial_space = store
            .conn
            .query_row("SELECT id FROM spaces ORDER BY rowid LIMIT 1", [], |r| {
                r.get(0)
            })
            .optional()?
            .unwrap_or_default();
        let locale = i18n::Locale::En;
        let runtime = Self(Mutex::new(State {
            model,
            store,
            locale,
            initial_space,
        }));
        if empty {
            let vm = runtime.create_space(locale.text("space.personal"), "\u{e774}", "#4CC2FF")?;
            runtime.lock()?.initial_space = vm.active_space_id;
        }
        Ok(runtime)
    }
    pub fn in_memory() -> Result<Self> {
        Self::open(":memory:")
    }
    fn lock(&self) -> Result<MutexGuard<'_, State>> {
        self.0.lock().map_err(|_| CoreError::Poisoned)
    }

    pub fn set_locale(&self, locale: i18n::Locale) -> Result<()> {
        self.lock()?.locale = locale;
        Ok(())
    }

    pub fn locale(&self) -> Result<i18n::Locale> {
        Ok(self.lock()?.locale)
    }

    pub fn get_view_model(&self) -> Result<BrowserViewModel> {
        Ok(self.lock()?.snapshot())
    }
    pub fn dispatch(&self, action: Action) -> Result<BrowserViewModel> {
        self.dispatch_event(Event {
            action,
            now_unix_ms: now(),
        })
    }
    pub fn dispatch_event(&self, event: Event) -> Result<BrowserViewModel> {
        let mut state = self.lock()?;
        let mut next = state.model.clone();
        let effects = update(&mut next, event);
        state.store.commit(effects, now())?;
        state.model = next;
        Ok(state.snapshot())
    }

    pub fn create_space(
        &self,
        name: &str,
        icon_glyph: &str,
        accent_hex: &str,
    ) -> Result<BrowserViewModel> {
        self.dispatch(Action::CreateSpace {
            id: new_id(),
            name: name.into(),
            icon_glyph: icon_glyph.into(),
            accent_hex: accent_hex.into(),
        })
    }
    pub fn move_space(&self, space_id: &str, target_index: usize) -> Result<BrowserViewModel> {
        self.dispatch(Action::MoveSpace {
            space_id: space_id.into(),
            target_index,
        })
    }
    pub fn switch_space(&self, id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::SwitchSpace(id.into()))
    }
    pub fn delete_space(&self, id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::DeleteSpace(id.into()))
    }

    pub fn open_tab(
        &self,
        url: &str,
        space_id: Option<&str>,
        parent_tab_id: Option<&str>,
        activate: bool,
        pinned: bool,
    ) -> Result<TabNodeSnapshot> {
        let id = new_id();
        let vm = self.dispatch(Action::OpenTab {
            id: id.clone(),
            url: url.into(),
            space_id: space_id.map(String::from),
            parent_tab_id: parent_tab_id.map(String::from),
            activate,
            pinned,
        })?;
        vm.spaces
            .into_iter()
            .flat_map(|s| s.pinned_tabs.into_iter().chain(s.tree_tabs))
            .find(|t| t.id == id)
            .ok_or(CoreError::Invalid("missing new tab"))
    }
    pub fn activate_tab(&self, id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::ActivateTab(id.into()))
    }
    pub fn close_tab(&self, id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::CloseTab(id.into()))
    }
    pub fn toggle_pin_tab(&self, id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::TogglePinTab(id.into()))
    }
    pub fn move_tab(
        &self,
        id: &str,
        space: &str,
        parent: Option<&str>,
        index: usize,
    ) -> Result<BrowserViewModel> {
        self.dispatch(Action::MoveTab {
            tab_id: id.into(),
            target_space_id: space.into(),
            new_parent_tab_id: parent.map(String::from),
            target_index: index,
        })
    }
    pub fn update_tab_navigation(
        &self,
        id: &str,
        navigation: Navigation,
    ) -> Result<BrowserViewModel> {
        self.dispatch(Action::UpdateTabNavigation {
            tab_id: id.into(),
            navigation,
        })
    }
    pub fn set_tab_memory_tier(&self, id: &str, tier: TabMemoryTier) -> Result<BrowserViewModel> {
        self.dispatch(Action::SetTabMemoryTier {
            tab_id: id.into(),
            tier,
        })
    }
    pub fn evaluate_memory_policy_tick(
        &self,
        now_unix_ms: i64,
    ) -> Result<Vec<(String, TabMemoryTier)>> {
        Ok(evaluate_memory_policy_tick(
            &self.lock()?.model,
            now_unix_ms,
        ))
    }
    pub fn save_tab_history_snapshot(
        &self,
        id: &str,
        snapshot: NavigationHistorySnapshot,
    ) -> Result<()> {
        self.dispatch(Action::SaveTabHistorySnapshot {
            tab_id: id.into(),
            snapshot,
        })?;
        Ok(())
    }
    pub fn get_tab_history_snapshot(&self, id: &str) -> Result<Option<NavigationHistorySnapshot>> {
        let state = self.lock()?;
        if !state.model.tabs.contains_key(id) {
            return Ok(None);
        }
        state.store.snapshot(id)
    }

    /// The platform owns payload versioning. Neither checkpoints nor local
    /// list sources participate in reducer events, the HLC or the outbox.
    pub fn save_tab_native_state(&self, id: &str, kind: &str, payload: &[u8]) -> Result<()> {
        if kind.trim().is_empty() || (kind == "android_webview_state" && payload.len() > 512 * 1024)
        {
            return Err(CoreError::Invalid("invalid native checkpoint"));
        }
        let changed = self.lock()?.store.conn.execute(
            "INSERT INTO tab_native_state(tab_id,kind,payload)
             SELECT id,?,? FROM tabs WHERE id=? AND deleted_at_hlc IS NULL
             ON CONFLICT(tab_id,kind) DO UPDATE SET payload=excluded.payload",
            (kind, payload, id),
        )?;
        if changed == 0 {
            return Err(CoreError::Invalid("unknown or closed tab"));
        }
        Ok(())
    }
    pub fn get_tab_native_state(&self, id: &str, kind: &str) -> Result<Option<Vec<u8>>> {
        Ok(self
            .lock()?
            .store
            .conn
            .query_row(
                "SELECT payload FROM tab_native_state WHERE tab_id=? AND kind=?",
                (id, kind),
                |row| row.get(0),
            )
            .optional()?)
    }
    pub fn delete_tab_native_state(&self, id: &str, kind: &str) -> Result<()> {
        self.lock()?.store.conn.execute(
            "DELETE FROM tab_native_state WHERE tab_id=? AND kind=?",
            (id, kind),
        )?;
        Ok(())
    }

    pub fn save_custom_filter_list(&self, name: &str, rules: &str) -> Result<()> {
        self.lock()?.store.conn.execute(
            "INSERT INTO custom_filter_lists(name,raw_rules) VALUES (?,?)
             ON CONFLICT(name) DO UPDATE SET raw_rules=excluded.raw_rules",
            (name, rules),
        )?;
        Ok(())
    }
    pub fn custom_filter_lists(&self) -> Result<BTreeMap<String, String>> {
        let state = self.lock()?;
        let mut stmt = state
            .store
            .conn
            .prepare("SELECT name,raw_rules FROM custom_filter_lists")?;
        Ok(stmt
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?)
    }
    pub fn adblock_allowlist(&self) -> Result<BTreeSet<String>> {
        Ok(self
            .lock()?
            .model
            .settings
            .iter()
            .filter(|(_, v)| *v == "true")
            .filter_map(|(key, _)| key.strip_prefix("adblock.allow.").map(String::from))
            .collect())
    }

    pub fn get_settings(&self) -> Result<Vec<SettingDescriptor>> {
        let state = self.lock()?;
        Ok(localized_settings(&state.model, state.locale))
    }
    pub fn get_setting(&self, key: &str) -> Result<Option<String>> {
        Ok(self.lock()?.model.setting(key).map(String::from))
    }
    pub fn update_setting(&self, key: &str, value: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::UpdateSetting {
            key: key.into(),
            value: value.into(),
        })
    }
    pub fn get_tab_context_menu(&self, id: &str) -> Result<Vec<ContextMenuItem>> {
        let state = self.lock()?;
        Ok(localized_tab_menu(
            &state.model,
            id,
            state.locale,
            &state.initial_space,
        ))
    }
    pub fn query_omni_bar(&self, query: &str, limit: usize) -> Result<Vec<OmniBarSuggestion>> {
        let state = self.lock()?;
        omnibar::query(&state.store.conn, &state.model, query, limit, state.locale)
    }
    pub fn add_bookmark(&self, title: &str, url: &str) -> Result<String> {
        let id = new_id();
        self.dispatch(Action::AddBookmark {
            id: id.clone(),
            entry: NavigationHistoryEntry {
                title: title.into(),
                url: url.into(),
            },
        })?;
        Ok(id)
    }

    /// The host supplies a hash of its authorized, canonical folder path.
    /// Registration itself never accesses the filesystem.
    pub fn register_local_project(
        &self,
        folder_path: &str,
        folder_hash: &str,
        entry_relative_path: &str,
    ) -> Result<LocalProjectInfo> {
        let virtual_host = format!("{folder_hash}.local.wedged.invalid");
        let base = url::Url::parse(&format!("https://{virtual_host}/"))
            .map_err(|_| CoreError::Invalid("invalid folder hash"))?;
        let entry = base
            .join(entry_relative_path)
            .map_err(|_| CoreError::Invalid("invalid project path"))?;
        if entry.origin() != base.origin() {
            return Err(CoreError::Invalid("invalid project origin"));
        }
        let info = LocalProjectInfo {
            id: new_id(),
            folder_path: folder_path.into(),
            folder_hash: folder_hash.into(),
            virtual_host,
            entry_url: entry.into(),
            display_name: folder_path
                .trim_end_matches(['/', '\\'])
                .rsplit(['/', '\\'])
                .next()
                .unwrap_or_default()
                .into(),
        };
        self.dispatch(Action::RegisterLocalProject(info))?
            .local_projects
            .into_iter()
            .find(|p| p.folder_hash == folder_hash)
            .ok_or(CoreError::Invalid("missing project"))
    }

    /// The opaque grant/bookmark never leaves the caller's device. Apple
    /// shells translate the logical URL to a leased listener at load time.
    pub fn register_local_project_with_identity(
        &self,
        folder_identity: &str,
        display_name: &str,
        entry_relative_path: &str,
        host_kind: &str,
    ) -> Result<LocalProjectInfo> {
        use sha2::{Digest, Sha256};
        if folder_identity.trim().is_empty() || display_name.trim().is_empty() {
            return Err(CoreError::Invalid("missing project identity or name"));
        }
        let hash = format!("{:x}", Sha256::digest(folder_identity.as_bytes()))[..32].to_owned();
        let id = new_id();
        let (virtual_host, base) = match host_kind {
            "android_saf" => {
                let host = format!("{hash}.local.androidplatform.net");
                let base = format!("https://{host}/");
                (host, base)
            }
            "apple_loopback" => (String::new(), format!("wedged-project://{id}/")),
            _ => return Err(CoreError::Invalid("unknown project host kind")),
        };
        let invalid = || CoreError::Invalid("invalid project path");
        let mut entry = url::Url::parse(&base).map_err(|_| invalid())?;
        {
            let mut segments = entry.path_segments_mut().map_err(|_| invalid())?;
            for part in entry_relative_path.split('/') {
                if matches!(part, "" | "." | "..")
                    || part.contains(['\\', ':'])
                    || part.chars().any(char::is_control)
                {
                    return Err(invalid());
                }
                segments.push(part);
            }
        }
        let info = LocalProjectInfo {
            id,
            folder_path: String::new(),
            folder_hash: hash.clone(),
            virtual_host: virtual_host.clone(),
            entry_url: entry.into(),
            display_name: display_name.into(),
        };
        self.dispatch(Action::RegisterLocalProject(info))?
            .local_projects
            .into_iter()
            .find(|p| p.folder_hash == hash && p.virtual_host == virtual_host)
            .ok_or(CoreError::Invalid("missing project"))
    }

    /// The package identifier remains distinct from the UUIDv7 storage key.
    pub fn register_extension(&self, info: InstalledExtensionInfo) -> Result<BrowserViewModel> {
        self.dispatch(Action::RegisterExtension { id: new_id(), info })
    }
    pub fn set_extension_enabled(
        &self,
        extension_id: &str,
        enabled: bool,
    ) -> Result<BrowserViewModel> {
        self.dispatch(Action::SetExtensionEnabled {
            extension_id: extension_id.into(),
            enabled,
        })
    }
    pub fn remove_extension(&self, extension_id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::RemoveExtension(extension_id.into()))
    }
    /// Allocate the UUID with new_id before preparing native PWA artifacts.
    pub fn register_pwa(&self, info: PwaAppInfo) -> Result<BrowserViewModel> {
        self.dispatch(Action::RegisterPwa(info))
    }
    pub fn update_pwa_shortcut_path(&self, id: &str, path: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::UpdatePwaShortcutPath {
            id: id.into(),
            path: path.into(),
        })
    }
    pub fn list_pwa_apps(&self) -> Result<Vec<PwaAppInfo>> {
        Ok(self.lock()?.model.pwas.values().cloned().collect())
    }
    pub fn record_blocked_request(&self, tab_id: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::RecordBlockedRequest(tab_id.into()))
    }
    pub fn toggle_site_allowlist(&self, host: &str) -> Result<BrowserViewModel> {
        self.dispatch(Action::ToggleSiteAllowlist(host.into()))
    }
    pub fn set_adblock_enabled(&self, enabled: bool) -> Result<BrowserViewModel> {
        self.update_setting("adblock.enabled", &enabled.to_string())
    }

    pub fn pending_ops(&self, limit: usize) -> Result<Vec<SyncOp>> {
        self.lock()?.store.pending(limit)
    }
    pub fn acknowledge(&self, op_id: &str, watermark: i64) -> Result<bool> {
        let mut state = self.lock()?;
        let changed = state.store.conn.execute(
            "UPDATE sync_oplog SET synced_watermark=? WHERE op_id=? AND synced_watermark IS NULL",
            (watermark, op_id),
        )?;
        state.model.pending -= changed as i64;
        Ok(changed != 0)
    }
    /// Returns whether this operation won its register. Stale operations are
    /// still logged once, and advance the local HLC on first receipt.
    pub fn apply_remote_op(&self, op: SyncOp) -> Result<bool> {
        let mut state = self.lock()?;
        if let Some(model) = state.store.apply_remote_op(op, now())? {
            state.model = model;
            Ok(true)
        } else {
            Ok(false)
        }
    }
    pub fn get_sync_status_json(&self) -> Result<String> {
        let state = self.lock()?;
        Ok(serde_json::json!({"deviceNodeId":state.model.device_node_id,"pendingOps":state.model.pending,"hlc":state.store.clock.encode()}).to_string())
    }
}
