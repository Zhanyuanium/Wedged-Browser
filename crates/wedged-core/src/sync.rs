//! Clients can seal each operation before relay transport. Watermarks are local
//! bookkeeping and never participate in conflict resolution.
use crate::{hlc::Hlc, model::Space, schema::*};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum EntityType {
    Space,
    Tab,
    Bookmark,
    History,
    Setting,
    Extension,
    Pwa,
    LocalProject,
    Navigation,
    Session,
}

impl EntityType {
    pub(crate) const ALL: [Self; 10] = [
        Self::Space,
        Self::Tab,
        Self::Bookmark,
        Self::History,
        Self::Setting,
        Self::Extension,
        Self::Pwa,
        Self::LocalProject,
        Self::Navigation,
        Self::Session,
    ];
    pub(crate) fn table(self) -> &'static str {
        match self {
            Self::Space => "spaces",
            Self::Tab => "tabs",
            Self::Bookmark => "bookmarks",
            Self::History => "history",
            Self::Setting => "settings",
            Self::Extension => "extensions",
            Self::Pwa => "pwas",
            Self::LocalProject => "local_projects",
            Self::Navigation => "navigation_snapshots",
            Self::Session => "sessions",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Entity {
    Space(Space),
    Tab(TabNodeSnapshot),
    Bookmark(NavigationHistoryEntry),
    History(NavigationHistoryEntry),
    Setting {
        key: String,
        value: String,
    },
    Extension(InstalledExtensionInfo),
    Pwa(PwaAppInfo),
    LocalProject(LocalProjectInfo),
    Navigation(NavigationHistorySnapshot),
    Session {
        space_id: String,
        tab_id: Option<String>,
    },
}

impl Entity {
    pub fn kind(&self) -> EntityType {
        match self {
            Self::Space(_) => EntityType::Space,
            Self::Tab(_) => EntityType::Tab,
            Self::Bookmark(_) => EntityType::Bookmark,
            Self::History(_) => EntityType::History,
            Self::Setting { .. } => EntityType::Setting,
            Self::Extension(_) => EntityType::Extension,
            Self::Pwa(_) => EntityType::Pwa,
            Self::LocalProject(_) => EntityType::LocalProject,
            Self::Navigation(_) => EntityType::Navigation,
            Self::Session { .. } => EntityType::Session,
        }
    }
    pub(crate) fn valid(&self, id: &str) -> bool {
        use crate::frac_index::valid_key;
        match self {
            Self::Space(s) => s.id == id && valid_key(&s.order_key),
            Self::Tab(t) => {
                t.id == id
                    && valid_key(&t.order_key)
                    && valid_id(&t.space_id)
                    && t.parent_tab_id.as_deref().is_none_or(valid_id)
                    && valid_navigable_url(&t.url)
            }
            Self::Pwa(p) => {
                p.id == id
                    && (p.start_url.is_empty()
                        || (!p
                            .start_url
                            .chars()
                            .any(|c| c.is_whitespace() || c.is_control())
                            && url::Url::parse(&p.start_url).is_ok_and(|u| is_web_url(&u))))
            }
            Self::LocalProject(p) => {
                p.id == id
                    && !p.folder_hash.is_empty()
                    && p.folder_hash.bytes().all(|c| c.is_ascii_hexdigit())
                    && if p.virtual_host == format!("{}.local.wedged.invalid", p.folder_hash) {
                        p.entry_url
                            .starts_with(&format!("https://{}/", p.virtual_host))
                    } else {
                        p.folder_path.is_empty()
                            && valid_folder_hash(&p.folder_hash)
                            && valid_project_entry(p)
                    }
            }
            Self::Setting { key, value } => crate::schema::valid_setting(key, value),
            Self::Navigation(s) => valid_navigation_snapshot(s),
            Self::History(entry) | Self::Bookmark(entry) => valid_navigable_url(&entry.url),
            Self::Session { space_id, tab_id } => {
                valid_id(space_id) && tab_id.as_deref().is_none_or(valid_id)
            }
            Self::Extension(_) => true,
        }
    }
}

pub(crate) fn valid_folder_hash(hash: &str) -> bool {
    hash.len() == 32 && hash.bytes().all(|b| b.is_ascii_hexdigit())
}

pub(crate) fn is_project_url(url: &url::Url) -> bool {
    url.scheme() == "wedged-project"
        && url.host_str().is_some_and(valid_id)
        && url.port().is_none()
        && url.username().is_empty()
        && url.password().is_none()
}

fn valid_project_entry(project: &LocalProjectInfo) -> bool {
    let prefix = if project.virtual_host.is_empty() {
        format!("wedged-project://{}/", project.id)
    } else if project.virtual_host == format!("{}.local.androidplatform.net", project.folder_hash) {
        format!("https://{}/", project.virtual_host)
    } else {
        return false;
    };
    let Some(path) = project.entry_url.strip_prefix(&prefix) else {
        return false;
    };
    // A host decodes each segment once. A separator in that decoded name
    // could turn an apparently safe imported entry into a traversal.
    let lower = path.to_ascii_lowercase();
    !path.contains(['?', '#', '\\', ':'])
        && !["%2f", "%5c", "%00"]
            .iter()
            .any(|encoded| lower.contains(encoded))
        && path.split('/').all(|s| !matches!(s, "" | "." | ".."))
        && url::Url::parse(&project.entry_url).is_ok_and(|url| url.as_str() == project.entry_url)
}

pub(crate) fn is_blank_url(input: &str) -> bool {
    let trimmed = input.trim();
    trimmed.is_empty() || trimmed.eq_ignore_ascii_case("about:blank")
}

pub(crate) fn parse_file_url(input: &str) -> Option<url::Url> {
    if !input
        .as_bytes()
        .get(..7)
        .is_some_and(|prefix| prefix.eq_ignore_ascii_case(b"file://"))
        || input.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return None;
    }
    let rest = &input[7..];
    if rest.is_empty() || rest.starts_with(['?', '#']) {
        return None;
    }
    let url = url::Url::parse(input).ok()?;
    (url.scheme() == "file"
        && url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none()
        && !url
            .path()
            .as_bytes()
            .windows(3)
            .any(|w| w.eq_ignore_ascii_case(b"%00"))
        && url.path().split('/').any(|segment| !segment.is_empty()))
    .then_some(url)
}

pub(crate) fn is_web_url(url: &url::Url) -> bool {
    matches!(url.scheme(), "http" | "https")
        && url.host_str().is_some()
        && url.username().is_empty()
        && url.password().is_none()
}

pub(crate) fn valid_navigable_url(input: &str) -> bool {
    if input.is_empty() || input.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return false;
    }
    if input.eq_ignore_ascii_case("about:blank") || parse_file_url(input).is_some() {
        return true;
    }
    url::Url::parse(input).is_ok_and(|url| is_project_url(&url) || is_web_url(&url))
}

pub(crate) fn valid_navigation_snapshot(s: &NavigationHistorySnapshot) -> bool {
    s.scroll_x.is_finite()
        && s.scroll_y.is_finite()
        && if s.entries.is_empty() {
            matches!(s.current_index, -1 | 0)
        } else {
            usize::try_from(s.current_index).is_ok_and(|i| i < s.entries.len())
                && s.entries
                    .iter()
                    .all(|entry| valid_navigable_url(&entry.url))
        }
}

pub(crate) fn valid_id(id: &str) -> bool {
    Uuid::parse_str(id).is_ok_and(|u| {
        u.get_version_num() == 7 && u.get_variant() == uuid::Variant::RFC4122 && u.to_string() == id
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum OpKind {
    Put,
    Delete,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SyncOp {
    pub op_id: String,
    pub hlc: Hlc,
    pub entity_type: EntityType,
    pub entity_id: String,
    pub op_kind: OpKind,
    pub payload: Option<Entity>,
    pub synced_watermark: Option<i64>,
}

impl SyncOp {
    pub(crate) fn valid(&self) -> bool {
        valid_id(&self.op_id)
            && valid_id(&self.entity_id)
            && !self.hlc.device_node_id.is_empty()
            && self.hlc.physical_unix_ms < i64::MAX
            && match (&self.payload, self.op_kind) {
                (None, OpKind::Delete) => true,
                (Some(record), OpKind::Put) => {
                    record.kind() == self.entity_type && record.valid(&self.entity_id)
                }
                _ => false,
            }
    }
}
