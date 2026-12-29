//! Offline network and cosmetic filtering. Keep the engine on its owning
//! thread (the workspace uses adblock-rust's default single-thread feature).
use adblock::{Engine, FilterSet, request::Request};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeSet, fs, io, path::Path};
use url::Url;
mod safari;
pub use safari::{SafariBatch, SafariDiagnostics, SafariExport};

pub fn adblock_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

pub const DEFAULT_FILTER_LIST: &str = include_str!("defaults.txt");

#[derive(Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdblockCheckResult {
    pub blocked: bool,
    pub matched_rule: Option<String>,
    pub redirect_asset: Option<String>,
}

#[derive(Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CosmeticFilterResult {
    pub hide_selectors: Vec<String>,
    pub injected_script: String,
}

#[derive(Default, Serialize, Deserialize)]
struct Settings {
    enabled: bool,
    allowlist: BTreeSet<String>,
    // Retain sources for incremental updates, including cross-list exceptions.
    lists: Vec<String>,
    #[serde(default)]
    custom: std::collections::BTreeMap<String, String>,
    resources: Vec<adblock::resources::Resource>,
}

pub struct AdblockEngine {
    engine: Engine,
    settings: Settings,
    generic: Vec<String>,
    rule_count: usize,
}

fn host(value: &str) -> Option<String> {
    let value = value.trim();
    let url = if value.contains("://") {
        Url::parse(value)
    } else {
        Url::parse(&format!("https://{value}"))
    }
    .ok()?;
    Some(url.host_str()?.trim_end_matches('.').to_owned())
}

impl Default for AdblockEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl AdblockEngine {
    pub fn new() -> Self {
        let settings = Settings {
            enabled: true,
            allowlist: BTreeSet::new(),
            lists: vec![DEFAULT_FILTER_LIST.into()],
            custom: Default::default(),
            resources: Vec::new(),
        };
        Self::from_parts(Self::compile(&settings), settings)
    }

    fn filters(settings: &Settings) -> FilterSet {
        let mut filters = FilterSet::new(true);
        for list in settings.lists.iter().chain(settings.custom.values()) {
            filters.add_filter_list(list.clone(), Default::default());
        }
        filters
    }

    fn compile(settings: &Settings) -> Engine {
        Engine::new_with_filter_set(Self::filters(settings))
    }

    fn from_parts(mut engine: Engine, settings: Settings) -> Self {
        // The host requests a single document-start script before DOM classes
        // are known. Resolve the generic class/id index once per list change.
        let mut classes = Vec::new();
        let mut ids = Vec::new();
        for selector in settings
            .lists
            .iter()
            .chain(settings.custom.values())
            .flat_map(|s| s.lines())
            .filter_map(|s| s.trim().strip_prefix("##"))
        {
            let token = |s: &str| {
                s.find(|c: char| !(c.is_alphanumeric() || c == '-' || c == '_'))
                    .unwrap_or(s.len())
            };
            if let Some(s) = selector.strip_prefix('.') {
                classes.push(&s[..token(s)]);
            } else if let Some(s) = selector.strip_prefix('#') {
                ids.push(&s[..token(s)]);
            }
        }
        let mut generic = engine.hidden_class_id_selectors(classes, ids, &Default::default());
        generic.sort_unstable();
        generic.dedup();
        let rule_count = engine
            .get_debug_info()
            .source_info
            .iter()
            .map(|s| (s.network_filter_count + s.cosmetic_filter_count) as usize)
            .sum();
        engine.use_resources(settings.resources.clone());
        Self {
            engine,
            settings,
            generic,
            rule_count,
        }
    }

    pub fn rule_count(&self) -> usize {
        self.rule_count
    }
    pub fn enabled(&self) -> bool {
        self.settings.enabled
    }
    pub fn set_enabled(&mut self, enabled: bool) {
        self.settings.enabled = enabled;
    }

    /// Supply trusted scriptlets and redirects separately from filter text.
    pub fn use_resources(&mut self, resources: Vec<adblock::resources::Resource>) {
        self.engine.use_resources(resources.clone());
        self.settings.resources = resources;
    }

    pub fn load_filter_list(&mut self, text: &str) {
        self.settings.lists.push(text.into());
        let settings = std::mem::take(&mut self.settings);
        *self = Self::from_parts(Self::compile(&settings), settings);
    }

    pub fn replace_custom_lists(
        &mut self,
        lists: std::collections::BTreeMap<String, String>,
    ) -> bool {
        if self.settings.custom == lists {
            return false;
        }
        self.settings.custom = lists;
        let settings = std::mem::take(&mut self.settings);
        *self = Self::from_parts(Self::compile(&settings), settings);
        true
    }

    pub fn import_custom_filter_list(&mut self, name: &str, raw_rules: &str) {
        let mut lists = self.settings.custom.clone();
        lists.insert(name.into(), raw_rules.into());
        self.replace_custom_lists(lists);
    }

    pub fn replace_allowlist(&mut self, sites: BTreeSet<String>) -> bool {
        let hosts = sites
            .iter()
            .filter_map(|s| host(s))
            .filter(|s| !s.contains('*'))
            .collect();
        if self.settings.allowlist == hosts {
            return false;
        }
        self.settings.allowlist = hosts;
        true
    }

    pub fn load_filter_file(&mut self, path: impl AsRef<Path>) -> io::Result<()> {
        self.load_filter_list(&fs::read_to_string(path)?);
        Ok(())
    }

    /// Returns the new exact-host allowlist state.
    pub fn toggle_site_allowlist(&mut self, site: &str) -> bool {
        let Some(key) = host(site) else { return false };
        !self.settings.allowlist.remove(&key) && self.settings.allowlist.insert(key)
    }

    pub fn is_site_allowlisted(&self, site: &str) -> bool {
        !self.settings.allowlist.is_empty()
            && host(site).is_some_and(|s| self.settings.allowlist.contains(&s))
    }

    pub fn check_network_urls(
        &self,
        url: &str,
        source_url: &str,
        request_type: &str,
    ) -> AdblockCheckResult {
        if !self.enabled()
            || self.is_site_allowlisted(source_url)
            || Url::parse(url).is_ok_and(|u| u.scheme() == "file")
        {
            return Default::default();
        }
        let kind = request_type.to_ascii_lowercase();
        let kind = match kind.as_str() {
            "fetch" => "xhr",
            "cspviolationreport" => "csp_report",
            other => other,
        };
        let effective_source = if Url::parse(source_url).is_ok_and(|u| u.scheme() == "file") {
            ""
        } else {
            source_url
        };
        let Ok(request) = Request::new(url, effective_source, kind, "") else {
            return Default::default();
        };
        let result = self.engine.check_network_request(&request);
        if !result.should_block() {
            return Default::default();
        }
        AdblockCheckResult {
            blocked: true,
            matched_rule: result.filter.and_then(|f| f.raw_line),
            redirect_asset: result.redirect,
        }
    }

    pub fn cosmetic_resources_for_url(&self, url: &str) -> CosmeticFilterResult {
        if !self.enabled()
            || self.is_site_allowlisted(url)
            || !Url::parse(url).is_ok_and(|u| matches!(u.scheme(), "http" | "https"))
        {
            return Default::default();
        }
        let mut resources = self.engine.url_cosmetic_resources(url);
        if !resources.generichide {
            resources.hide_selectors.extend(
                self.generic
                    .iter()
                    .filter(|s| !resources.exceptions.contains(*s))
                    .cloned(),
            );
        }
        let mut hide_selectors: Vec<_> = resources.hide_selectors.into_iter().collect();
        hide_selectors.sort_unstable();
        let mut injected_script = resources.injected_script;
        if !hide_selectors.is_empty() {
            let css = hide_selectors
                .iter()
                .map(|s| format!("{s}{{display:none!important}}\n"))
                .collect::<String>();
            let literal = serde_json::to_string(&css)
                .expect("CSS is UTF-8")
                .replace('<', "\\u003c");
            injected_script.push_str(&format!(
                r#"
;(() => {{
  const install = () => {{
    const style = document.createElement("style");
    style.textContent = {literal};
    (document.head || document.documentElement).appendChild(style);
  }};
  if (document.documentElement) install();
  else document.addEventListener("readystatechange", install, {{once:true}});
}})();"#
            ));
        }
        CosmeticFilterResult {
            hide_selectors,
            injected_script,
        }
    }

    /// Versioned settings followed by the native binary rule cache.
    pub fn serialize(&self) -> Vec<u8> {
        let header = serde_json::to_vec(&self.settings).expect("serializable settings");
        let mut bytes = b"WAB1".to_vec();
        bytes.extend((header.len() as u64).to_le_bytes());
        bytes.extend(header);
        bytes.extend(self.engine.serialize());
        bytes
    }

    /// Only load trusted local caches produced by serialize().
    pub fn deserialize(bytes: &[u8]) -> io::Result<Self> {
        let invalid = || io::Error::new(io::ErrorKind::InvalidData, "invalid adblock snapshot");
        let (length, data) = bytes
            .strip_prefix(b"WAB1")
            .and_then(|b| b.split_first_chunk::<8>())
            .ok_or_else(invalid)?;
        let size = usize::try_from(u64::from_le_bytes(*length)).map_err(|_| invalid())?;
        let (settings, cache) = data.split_at_checked(size).ok_or_else(invalid)?;
        let settings = serde_json::from_slice(settings)?;
        let mut engine = Engine::default();
        engine.deserialize(cache).map_err(|_| invalid())?;
        Ok(Self::from_parts(engine, settings))
    }
}

#[cfg(test)]
mod tests;
