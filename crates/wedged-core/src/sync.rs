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
                    && !is_file(&t.url)
            }
            Self::Pwa(p) => p.id == id && !is_file(&p.start_url),
            Self::LocalProject(p) => {
                p.id == id
                    && !p.folder_hash.is_empty()
                    && p.folder_hash.bytes().all(|c| c.is_ascii_hexdigit())
                    && p.virtual_host == format!("{}.local.wedged.invalid", p.folder_hash)
                    && p.entry_url
                        .starts_with(&format!("https://{}/", p.virtual_host))
            }
            Self::Setting { key, value } => crate::schema::valid_setting(key, value),
            Self::Navigation(s) => {
                s.scroll_x.is_finite()
                    && s.scroll_y.is_finite()
                    && (if s.entries.is_empty() {
                        matches!(s.current_index, -1 | 0)
                    } else {
                        (s.current_index as usize) < s.entries.len()
                    })
                    && s.entries.iter().all(|entry| !is_file(&entry.url))
            }
            Self::History(entry) | Self::Bookmark(entry) => !is_file(&entry.url),
            Self::Session { space_id, tab_id } => {
                valid_id(space_id) && tab_id.as_deref().is_none_or(valid_id)
            }
            Self::Extension(_) => true,
        }
    }
}

fn is_file(input: &str) -> bool {
    url::Url::parse(input).is_ok_and(|u| u.scheme() == "file")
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
