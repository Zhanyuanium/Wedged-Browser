//! Synchronous UniFFI facade. JSON payloads are UTF-8, with numeric enums.
mod profile;

use profile::Profile;
use serde::Serialize;
use std::sync::{
    Arc, Condvar, Mutex,
    atomic::{AtomicBool, Ordering},
    mpsc,
};
use std::time::{Duration, Instant};
use wedged_core::{BrowserViewModel, Navigation, TabMemoryTier, new_id};

uniffi::setup_scaffolding!();

#[uniffi::export]
pub fn wedged_core_version() -> String {
    wedged_core::core_version().to_string()
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum WedgedFfiError {
    #[error(transparent)]
    Core(#[from] wedged_core::CoreError),
    #[error(transparent)]
    Database(#[from] rusqlite::Error),
    #[cfg(feature = "direct-dist")]
    #[error(transparent)]
    Extension(#[from] wedged_extensions::Error),
    #[error(transparent)]
    Pwa(#[from] wedged_pwa::Error),
    #[error(transparent)]
    Json(#[from] serde_json::Error),
    #[error(transparent)]
    Io(#[from] std::io::Error),
    #[error("{0}")]
    Invalid(String),
    #[error("profile worker stopped")]
    Stopped,
}

type Result<T> = std::result::Result<T, WedgedFfiError>;
type Job = Box<dyn FnOnce(&mut Profile) + Send>;

fn json(value: impl Serialize) -> Result<Vec<u8>> {
    Ok(serde_json::to_vec(&value)?)
}

// adblock-rust is thread-affine. Serialize requests and profile updates on
// its owning thread, including each commit and the corresponding projection.
#[derive(uniffi::Object)]
pub struct WedgedEngine {
    jobs: mpsc::Sender<Option<Job>>,
    shutdown: Arc<Shutdown>,
}

#[derive(Default)]
struct Shutdown {
    requested: AtomicBool,
    finished: Mutex<bool>,
    wake: Condvar,
}

impl Drop for WedgedEngine {
    fn drop(&mut self) {
        if !self.shutdown.requested.load(Ordering::Acquire) {
            self.close_with_timeout_ms(500);
        }
    }
}

impl WedgedEngine {
    fn ensure_open(&self) -> Result<()> {
        if self.shutdown.requested.load(Ordering::Acquire) {
            return Err(WedgedFfiError::Stopped);
        }
        Ok(())
    }

    fn call<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Profile) -> Result<T> + Send + 'static,
    ) -> Result<T> {
        self.ensure_open()?;
        let (tx, rx) = mpsc::sync_channel(1);
        self.jobs
            .send(Some(Box::new(move |profile| {
                let _ = tx.send(f(profile));
            })))
            .map_err(|_| WedgedFfiError::Stopped)?;
        rx.recv().map_err(|_| WedgedFfiError::Stopped)?
    }

    fn view(
        &self,
        f: impl FnOnce(&mut Profile) -> Result<BrowserViewModel> + Send + 'static,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            let mut vm = f(p)?;
            vm.adblock.rule_count = p.filter.rule_count().try_into().unwrap_or(i32::MAX);
            json(vm)
        })
    }
}

#[uniffi::export]
impl WedgedEngine {
    /// Supply a canonical UUIDv7 for a new profile, or omit it to reuse or generate the device ID.
    #[uniffi::constructor]
    pub fn open(db_path: String, device_node_id: Option<String>) -> Result<Arc<Self>> {
        let (jobs, rx) = mpsc::channel::<Option<Job>>();
        let (ready, init) = mpsc::sync_channel(1);
        let shutdown = Arc::new(Shutdown::default());
        let worker = shutdown.clone();
        std::thread::Builder::new()
            .name("wedged-profile".into())
            .spawn(move || {
                let mut profile = match Profile::open(db_path, device_node_id) {
                    Ok(profile) => profile,
                    Err(err) => {
                        let _ = ready.send(Err(err));
                        return;
                    }
                };
                let _ = ready.send(Ok(()));
                while let Ok(Some(job)) = rx.recv() {
                    if worker.requested.load(Ordering::Acquire) {
                        break;
                    }
                    job(&mut profile);
                }
                // Signal only after SQLite and thread-affine resources are
                // released. Never join a stalled thread from a host finalizer.
                drop(profile);
                drop(rx);
                *worker.finished.lock().unwrap() = true;
                worker.wake.notify_all();
            })?;
        init.recv().map_err(|_| WedgedFfiError::Stopped)??;
        Ok(Arc::new(Self { jobs, shutdown }))
    }

    /// Stops accepting calls immediately. False means an in-flight operation
    /// may still own the database. A later close may wait again.
    pub fn close_with_timeout_ms(&self, timeout_ms: u64) -> bool {
        let start = Instant::now();
        let state = &self.shutdown;
        if !state.requested.swap(true, Ordering::AcqRel) {
            let _ = self.jobs.send(None);
        }
        let done = state.finished.lock().unwrap();
        let budget = Duration::from_millis(timeout_ms).saturating_sub(start.elapsed());
        let (done, _) = state
            .wake
            .wait_timeout_while(done, budget, |done| !*done)
            .unwrap();
        *done
    }

    pub fn get_view_model(&self) -> Result<Vec<u8>> {
        self.view(|p| Ok(p.core.get_view_model()?))
    }

    pub fn set_locale(&self, locale: String) -> Result<String> {
        let locale = wedged_core::i18n::Locale::normalize(&locale);
        self.call(move |p| {
            p.core.set_locale(locale)?;
            Ok(locale.code().into())
        })
    }

    pub fn get_ui_strings(&self) -> Result<Vec<u8>> {
        self.call(|p| {
            let locale = p.core.locale()?;
            json(serde_json::json!({"locale":locale.code(),"strings":locale.strings()}))
        })
    }

    pub fn get_chrome_menus(&self, context_json: Vec<u8>) -> Result<Vec<u8>> {
        let mut context: wedged_core::menus::ChromeContext = serde_json::from_slice(&context_json)?;
        context.direct_dist &= cfg!(feature = "direct-dist");
        self.call(move |p| json(wedged_core::menus::chrome_menus(p.core.locale()?, context)))
    }

    pub fn create_space(
        &self,
        name: String,
        icon_glyph: String,
        accent_hex: String,
    ) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.create_space(&name, &icon_glyph, &accent_hex)?))
    }

    pub fn switch_space(&self, space_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.switch_space(&space_id)?))
    }

    pub fn delete_space(&self, space_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.delete_space(&space_id)?))
    }

    pub fn open_tab(
        &self,
        url: String,
        space_id: Option<String>,
        parent_tab_id: Option<String>,
        activate: bool,
        pinned: bool,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            json(p.core.open_tab(
                &url,
                space_id.as_deref(),
                parent_tab_id.as_deref(),
                activate,
                pinned,
            )?)
        })
    }

    pub fn activate_tab(&self, tab_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.activate_tab(&tab_id)?))
    }

    pub fn close_tab(&self, tab_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.close_tab(&tab_id)?))
    }

    pub fn toggle_pin_tab(&self, tab_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.toggle_pin_tab(&tab_id)?))
    }

    pub fn move_tab(
        &self,
        tab_id: String,
        target_space_id: String,
        new_parent_tab_id: Option<String>,
        target_index: i32,
    ) -> Result<Vec<u8>> {
        self.view(move |p| {
            Ok(p.core.move_tab(
                &tab_id,
                &target_space_id,
                new_parent_tab_id.as_deref(),
                target_index.max(0) as usize,
            )?)
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_tab_navigation(
        &self,
        tab_id: String,
        url: String,
        title: String,
        favicon_url: Option<String>,
        is_loading: bool,
        can_go_back: bool,
        can_go_forward: bool,
        is_audible: bool,
    ) -> Result<Vec<u8>> {
        self.view(move |p| {
            Ok(p.core.update_tab_navigation(
                &tab_id,
                Navigation {
                    url,
                    title,
                    favicon_url,
                    is_loading,
                    can_go_back,
                    can_go_forward,
                    is_audible,
                },
            )?)
        })
    }

    pub fn set_tab_memory_tier(&self, tab_id: String, tier: i32) -> Result<Vec<u8>> {
        let tier = TabMemoryTier::try_from(tier).map_err(|e| WedgedFfiError::Invalid(e.into()))?;
        self.view(move |p| Ok(p.core.set_tab_memory_tier(&tab_id, tier)?))
    }

    pub fn save_tab_history_snapshot(&self, tab_id: String, snapshot: Vec<u8>) -> Result<()> {
        self.call(move |p| {
            Ok(p.core
                .save_tab_history_snapshot(&tab_id, serde_json::from_slice(&snapshot)?)?)
        })
    }

    pub fn get_tab_history_snapshot(&self, tab_id: String) -> Result<Vec<u8>> {
        self.call(move |p| json(p.core.get_tab_history_snapshot(&tab_id)?))
    }

    pub fn save_tab_native_state(
        &self,
        tab_id: String,
        kind: String,
        payload: Vec<u8>,
    ) -> Result<()> {
        self.call(move |p| Ok(p.core.save_tab_native_state(&tab_id, &kind, &payload)?))
    }

    pub fn get_tab_native_state(&self, tab_id: String, kind: String) -> Result<Option<Vec<u8>>> {
        self.call(move |p| Ok(p.core.get_tab_native_state(&tab_id, &kind)?))
    }

    pub fn delete_tab_native_state(&self, tab_id: String, kind: String) -> Result<()> {
        self.call(move |p| Ok(p.core.delete_tab_native_state(&tab_id, &kind)?))
    }

    pub fn evaluate_memory_policy_tick(&self, now_unix_ms: i64) -> Result<Vec<u8>> {
        self.call(move |p| json(p.core.evaluate_memory_policy_tick(now_unix_ms)?))
    }

    pub fn query_omni_bar(&self, query: String, limit: i32) -> Result<Vec<u8>> {
        self.call(move |p| json(p.core.query_omni_bar(&query, limit.max(0) as usize)?))
    }

    pub fn get_settings(&self) -> Result<Vec<u8>> {
        self.call(|p| json(p.core.get_settings()?))
    }

    pub fn update_setting(&self, key: String, value: String) -> Result<Vec<u8>> {
        self.view(move |p| p.update_setting(&key, &value))
    }

    pub fn get_tab_context_menu(&self, tab_id: String) -> Result<Vec<u8>> {
        self.call(move |p| json(p.core.get_tab_context_menu(&tab_id)?))
    }

    pub fn check_adblock_url(
        &self,
        request_url: String,
        source_url: String,
        resource_type: String,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            p.sync_site(&source_url)?;
            json(
                p.filter
                    .check_network_urls(&request_url, &source_url, &resource_type),
            )
        })
    }

    pub fn get_cosmetic_filters(&self, page_url: String) -> Result<Vec<u8>> {
        self.call(move |p| {
            p.sync_site(&page_url)?;
            json(p.filter.cosmetic_resources_for_url(&page_url))
        })
    }

    // Core accounts by tab, even if the page has since navigated.
    pub fn record_blocked_request(&self, tab_id: String, _page_url: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.record_blocked_request(&tab_id)?))
    }

    pub fn toggle_site_allowlist(&self, host: String) -> Result<Vec<u8>> {
        self.view(move |p| {
            let host = profile::host(&host)?;
            let vm = p.core.toggle_site_allowlist(&host)?;
            p.sync_site(&host)?;
            Ok(vm)
        })
    }

    pub fn set_adblock_enabled(&self, enabled: bool) -> Result<Vec<u8>> {
        self.update_setting("adblock.enabled".into(), enabled.to_string())
    }

    pub fn export_safari_content_blocker_batches(
        &self,
        max_rules_per_batch: u32,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            json(
                p.filter
                    .export_safari_content_blocker_batches(max_rules_per_batch)
                    .map_err(|e| WedgedFfiError::Invalid(e.into()))?,
            )
        })
    }

    pub fn import_custom_filter_list(&self, name: String, raw_rules: String) -> Result<Vec<u8>> {
        self.view(move |p| p.import_custom_filter_list(&name, &raw_rules))
    }

    pub fn set_extension_enabled(&self, extension_id: String, enabled: bool) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.set_extension_enabled(&extension_id, enabled)?))
    }

    pub fn remove_extension(&self, extension_id: String) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.remove_extension(&extension_id)?))
    }

    pub fn register_local_project(
        &self,
        folder_path: String,
        entry_relative_path: String,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            let project = wedged_pwa::compute_local_project(folder_path, &entry_relative_path)?;
            // Preserve the encoded URL, including literal '#' and '%' in filenames.
            let entry = url::Url::parse(&project.entry_url)
                .map_err(|_| wedged_pwa::Error::InvalidProject)?;
            json(p.core.register_local_project(
                &project.folder_path,
                &project.folder_hash,
                entry.path(),
            )?)
        })
    }

    pub fn register_local_project_with_identity(
        &self,
        folder_identity: String,
        display_name: String,
        entry_relative_path: String,
        host_kind: String,
    ) -> Result<Vec<u8>> {
        self.call(move |p| {
            json(p.core.register_local_project_with_identity(
                &folder_identity,
                &display_name,
                &entry_relative_path,
                &host_kind,
            )?)
        })
    }

    /// Run network and image work on the caller's worker, outside the profile queue.
    pub fn resolve_site_favicon(
        &self,
        page_url: String,
        candidate_urls_json: Vec<u8>,
        cache_root_dir: String,
    ) -> Result<Vec<u8>> {
        self.ensure_open()?;
        let urls: Vec<String> = serde_json::from_slice(&candidate_urls_json)?;
        json(wedged_pwa::favicon::resolve(
            &page_url,
            &urls,
            cache_root_dir.as_ref(),
        )?)
    }

    pub fn get_cached_favicon(&self, page_url: String, cache_root_dir: String) -> Result<Vec<u8>> {
        self.ensure_open()?;
        json(wedged_pwa::favicon::get_cached(
            &page_url,
            cache_root_dir.as_ref(),
        )?)
    }

    pub fn cache_favicon_bytes(
        &self,
        page_url: String,
        image_bytes: Vec<u8>,
        source_url: Option<String>,
        cache_root_dir: String,
    ) -> Result<Vec<u8>> {
        self.ensure_open()?;
        json(wedged_pwa::favicon::cache_bytes(
            &page_url,
            &image_bytes,
            source_url,
            cache_root_dir.as_ref(),
        )?)
    }

    pub fn parse_pwa_manifest(&self, manifest_json: String, page_url: String) -> Result<Vec<u8>> {
        self.call(move |_| json(wedged_pwa::parse_manifest(&page_url, &manifest_json)?))
    }

    pub fn prepare_pwa_install(
        &self,
        candidate: Vec<u8>,
        icons_root_dir: String,
    ) -> Result<Vec<u8>> {
        self.prepare_pwa_install_for_platform(candidate, icons_root_dir, "windows".into())
    }

    pub fn prepare_pwa_install_for_platform(
        &self,
        candidate_json: Vec<u8>,
        icons_root_dir: String,
        platform: String,
    ) -> Result<Vec<u8>> {
        use wedged_pwa::Platform;
        let platform = match platform.as_str() {
            "windows" => Platform::Windows,
            "android" => Platform::Android,
            "macos" => Platform::MacOs,
            "ios" => Platform::Ios,
            _ => return Err(WedgedFfiError::Invalid("unknown PWA platform".into())),
        };
        self.ensure_open()?;
        let app = wedged_pwa::prepare_pwa_install_for_platform(
            &serde_json::from_slice(&candidate_json)?,
            icons_root_dir,
            platform,
        )?;
        self.call(move |p| {
            // Windows artifact names use the start URL hash. The OpLog requires
            // a UUIDv7 record key, stable across installs of the same app.
            let existing = p
                .core
                .list_pwa_apps()?
                .into_iter()
                .find(|old| old.start_url == app.start_url);
            let id = existing
                .as_ref()
                .map(|old| old.id.clone())
                .unwrap_or_else(new_id);
            let record = wedged_core::PwaAppInfo {
                aumid: if platform == Platform::Windows {
                    app.aumid
                } else {
                    wedged_pwa::aumid(&id)
                },
                id,
                shortcut_path: existing.and_then(|old| old.shortcut_path),
                name: app.name,
                start_url: app.start_url,
                scope: app.scope,
                theme_color: app.theme_color,
                icon_path: app.icon_path,
            };
            let bytes = json(&record)?;
            p.core.register_pwa(record)?;
            Ok(bytes)
        })
    }

    pub fn update_pwa_shortcut_path(
        &self,
        pwa_id: String,
        shortcut_path: String,
    ) -> Result<Vec<u8>> {
        self.view(move |p| Ok(p.core.update_pwa_shortcut_path(&pwa_id, &shortcut_path)?))
    }

    pub fn list_pwa_apps(&self) -> Result<Vec<u8>> {
        self.call(|p| json(p.core.list_pwa_apps()?))
    }

    pub fn get_sync_status_json(&self) -> Result<String> {
        self.call(|p| Ok(p.core.get_sync_status_json()?))
    }
}

#[cfg(feature = "direct-dist")]
#[uniffi::export]
impl WedgedEngine {
    pub fn install_extension_package(
        &self,
        source_path: String,
        extensions_root_dir: String,
    ) -> Result<Vec<u8>> {
        self.install_extension_package_for_target(
            source_path,
            extensions_root_dir,
            "win_webview2".into(),
        )
    }

    pub fn install_extension_package_for_target(
        &self,
        source_path: String,
        extensions_root_dir: String,
        target_profile: String,
    ) -> Result<Vec<u8>> {
        use wedged_extensions::TargetProfile;
        let target = match target_profile.as_str() {
            "win_webview2" => TargetProfile::WinWebView2,
            "apple_wkext" => TargetProfile::AppleWKExt,
            "android_isolated" => TargetProfile::AndroidIsolated,
            _ => return Err(WedgedFfiError::Invalid("unknown extension target".into())),
        };
        self.call(move |p| {
            let extension = wedged_extensions::install_extension_package(
                source_path,
                extensions_root_dir,
                target,
            )?;
            let bytes = json(extension)?;
            p.core.register_extension(serde_json::from_slice(&bytes)?)?;
            Ok(bytes)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timeout_detaches_stalled_worker_and_eventually_releases_wal() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("profile.db");
        let engine = WedgedEngine::open(path.to_string_lossy().into(), None).unwrap();
        let (entered, started) = mpsc::channel();
        let (release, stall) = mpsc::channel();
        engine
            .jobs
            .send(Some(Box::new(move |_| {
                entered.send(()).unwrap();
                let _ = stall.recv_timeout(Duration::from_secs(5));
            })))
            .unwrap();
        started.recv().unwrap();
        let db = rusqlite::Connection::open(path).unwrap();
        db.busy_timeout(Duration::ZERO).unwrap();
        let switch_journal = || {
            db.query_row("PRAGMA journal_mode=DELETE", [], |row| {
                row.get::<_, String>(0)
            })
        };
        assert!(switch_journal().is_err());
        let before = Instant::now();
        assert!(!engine.close_with_timeout_ms(15));
        assert!(matches!(
            engine.get_view_model(),
            Err(WedgedFfiError::Stopped)
        ));
        drop(engine);
        assert!(before.elapsed() < Duration::from_millis(400));
        release.send(()).unwrap();
        let start = Instant::now();
        while switch_journal().as_deref() != Ok("delete") {
            assert!(start.elapsed() < Duration::from_secs(5));
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}
