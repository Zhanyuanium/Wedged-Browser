use super::{Result, WedgedFfiError};
use std::{fs, io::Write, path::PathBuf};
use wedged_adblock::AdblockEngine;
use wedged_core::{BrowserViewModel, CoreRuntime, hlc::Hlc};

pub(crate) struct Profile {
    pub core: CoreRuntime,
    pub filter: AdblockEngine,
    cache: Option<PathBuf>,
}

// CoreRuntime generates an ID on first open. Seed only an empty clock table
// before the first operation, never rewrite an existing device's HLC or log.
fn open_core(path: &str, node: Option<String>) -> Result<CoreRuntime> {
    let Some(node) = node else {
        return Ok(CoreRuntime::open(path)?);
    };
    // The reducer also uses the node ID as the session entity's primary key.
    if !uuid::Uuid::parse_str(&node).is_ok_and(|id| {
        id.get_version_num() == 7
            && id.get_variant() == uuid::Variant::RFC4122
            && id.to_string() == node
    }) {
        return Err(WedgedFfiError::Invalid(
            "device node ID must be a canonical UUIDv7".into(),
        ));
    }
    // Keep the seeding connection alive until the runtime owns the same database.
    let shared;
    let path = if path == ":memory:" {
        shared = format!("file:{}?mode=memory&cache=shared", wedged_core::new_id());
        &shared
    } else {
        path
    };
    let db = rusqlite::Connection::open(path)?;
    db.execute_batch("CREATE TABLE IF NOT EXISTS device(clock TEXT NOT NULL)")?;
    db.execute(
        "INSERT INTO device(clock) SELECT ? WHERE NOT EXISTS (SELECT 1 FROM device)",
        [Hlc::new(&node).encode()],
    )?;
    let core = CoreRuntime::open(path)?;
    if core.get_view_model()?.device_node_id != node {
        return Err(WedgedFfiError::Invalid(
            "device node ID differs from existing profile".into(),
        ));
    }
    Ok(core)
}

pub(crate) fn host(site: &str) -> Result<String> {
    let site = site.trim();
    let url = if site.contains("://") {
        url::Url::parse(site)
    } else {
        url::Url::parse(&format!("https://{site}"))
    };
    url.ok()
        .filter(|url| matches!(url.scheme(), "http" | "https"))
        .and_then(|url| url.host_str().map(|s| s.trim_end_matches('.').to_owned()))
        .filter(|s| !s.is_empty())
        .ok_or_else(|| WedgedFfiError::Invalid("invalid site host".into()))
}

impl Profile {
    pub fn open(path: String, node: Option<String>) -> Result<Self> {
        let cache = (path != ":memory:").then(|| PathBuf::from(format!("{path}.adblock.bin")));
        let core = open_core(&path, node)?;
        let restored = cache
            .as_ref()
            .and_then(|p| fs::read(p).ok())
            .and_then(|bytes| AdblockEngine::deserialize(&bytes).ok());
        let mut rebuild = restored.is_none();
        let mut profile = Self {
            core,
            filter: restored.unwrap_or_default(),
            cache,
        };
        let enabled = profile.core.get_setting("adblock.enabled")?.as_deref() == Some("true");
        rebuild |= profile
            .filter
            .replace_custom_lists(profile.core.custom_filter_lists()?);
        rebuild |= profile
            .filter
            .replace_allowlist(profile.core.adblock_allowlist()?);
        if rebuild || profile.filter.enabled() != enabled {
            profile.filter.set_enabled(enabled);
            profile.save_cache();
        }
        Ok(profile)
    }

    // The cache is disposable. Never report a committed SQLite change as
    // failed because the optional cache could not be replaced.
    fn save_cache(&self) {
        let Some(path) = &self.cache else { return };
        let write = || -> std::io::Result<()> {
            let mut temp = tempfile::NamedTempFile::new_in(path.parent().unwrap())?;
            temp.write_all(&self.filter.serialize())?;
            temp.persist(path)?;
            Ok(())
        };
        if let Err(err) = write() {
            eprintln!("Wedged: could not save adblock cache: {err}");
        }
    }

    // Reconcile lazily so a stale or lost binary cache cannot change the
    // effective allowlist, including sites not currently open in a tab.
    pub fn sync_site(&mut self, site: &str) -> Result<()> {
        let Ok(host) = host(site) else { return Ok(()) };
        let allowed = self
            .core
            .get_setting(&format!("adblock.allow.{host}"))?
            .as_deref()
            == Some("true");
        if self.filter.is_site_allowlisted(&host) != allowed {
            self.filter.toggle_site_allowlist(&host);
            self.save_cache();
        }
        Ok(())
    }

    pub fn update_setting(&mut self, key: &str, value: &str) -> Result<BrowserViewModel> {
        if let Some(site) = key.strip_prefix("adblock.allow.") {
            let host = host(site)?;
            let vm = self
                .core
                .update_setting(&format!("adblock.allow.{host}"), value)?;
            self.sync_site(&host)?;
            return Ok(vm);
        }
        let vm = self.core.update_setting(key, value)?;
        if key == "adblock.enabled" && self.filter.enabled() != vm.adblock.enabled {
            self.filter.set_enabled(vm.adblock.enabled);
            self.save_cache();
        }
        Ok(vm)
    }

    pub fn import_custom_filter_list(
        &mut self,
        name: &str,
        rules: &str,
    ) -> Result<BrowserViewModel> {
        let name = name.trim();
        if name.is_empty() || rules.trim().is_empty() {
            return Err(WedgedFfiError::Invalid(
                "missing filter list name or rules".into(),
            ));
        }
        self.core.save_custom_filter_list(name, rules)?;
        self.filter.import_custom_filter_list(name, rules);
        self.save_cache();
        Ok(self.core.get_view_model()?)
    }
}
