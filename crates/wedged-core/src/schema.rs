//! Wire models matching the native shell's camelCase records and numeric enums.
use crate::{i18n::Locale, model::Model};
use serde::{Deserialize, Serialize};

macro_rules! numeric_enum {
    ($name:ident { $first:ident = $zero:literal, $($variant:ident = $value:literal),* }) => {
        #[derive(Debug,Clone,Copy,Default,Serialize,Deserialize,PartialEq,Eq)]
        #[serde(try_from = "i32", into = "i32")]
        #[repr(i32)]
        pub enum $name { #[default] $first = $zero, $($variant = $value),* }
        impl From<$name> for i32 {
            fn from(v:$name)->Self {v as i32}
        }
        impl TryFrom<i32> for $name {
            type Error = &'static str;
            fn try_from(value:i32)->Result<Self,Self::Error>{
                match value { $zero=>Ok(Self::$first), $($value=>Ok(Self::$variant),)* _=>Err("invalid enum discriminant") }
            }
        }
    }
}
numeric_enum!(TabMemoryTier {
    Active = 0,
    Suspended = 1,
    Disposed = 2
});
numeric_enum!(OmniBarSuggestionKind {
    NavigateUrl = 0,
    WebSearch = 1,
    OpenTab = 2,
    History = 3,
    Bookmark = 4,
    Command = 5,
    LocalProject = 6
});
numeric_enum!(SettingItemKind {
    Section = 0,
    Toggle = 1,
    Choice = 2,
    Text = 3,
    Action = 4
});

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct NavigationHistoryEntry {
    pub url: String,
    pub title: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct NavigationHistorySnapshot {
    pub current_index: i32,
    pub entries: Vec<NavigationHistoryEntry>,
    pub scroll_x: f64,
    pub scroll_y: f64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TabNodeSnapshot {
    pub id: String,
    pub space_id: String,
    pub parent_tab_id: Option<String>,
    pub order_key: String,
    pub title: String,
    pub url: String,
    pub favicon_url: Option<String>,
    pub is_pinned: bool,
    pub is_active: bool,
    pub is_loading: bool,
    pub can_go_back: bool,
    pub can_go_forward: bool,
    pub is_muted: bool,
    pub is_audible: bool,
    pub memory_tier: TabMemoryTier,
    pub blocked_count: i32,
    pub is_local_project: bool,
    pub local_origin: Option<String>,
    pub last_active_unix_ms: i64,
    pub depth: i32,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SpaceSnapshot {
    pub id: String,
    pub name: String,
    pub icon_glyph: String,
    pub accent_hex: String,
    pub order_key: String,
    pub pinned_tabs: Vec<TabNodeSnapshot>,
    pub tree_tabs: Vec<TabNodeSnapshot>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct OmniBarSuggestion {
    pub id: String,
    pub kind: OmniBarSuggestionKind,
    pub title: String,
    pub subtitle: String,
    pub url_or_action: String,
    pub score: i32,
    pub tab_id: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SettingDescriptor {
    pub key: String,
    pub section: String,
    pub title: String,
    pub description: String,
    pub kind: SettingItemKind,
    pub bool_value: bool,
    pub string_value: String,
    pub choices: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub choice_labels: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub platforms: Vec<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ContextMenuItem {
    pub action_id: String,
    pub label: String,
    pub accelerator: Option<String>,
    pub icon_glyph: Option<String>,
    pub is_enabled: bool,
    pub is_checked: bool,
    pub is_separator: bool,
    pub children: Vec<ContextMenuItem>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionInfo {
    pub extension_id: String,
    pub name: String,
    pub version: String,
    pub description: String,
    pub enabled: bool,
    pub unpacked_dir: String,
    pub default_popup_path: Option<String>,
    pub icon_path: Option<String>,
    pub has_background: bool,
    pub target_profile: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PwaAppInfo {
    pub id: String,
    pub name: String,
    pub start_url: String,
    pub scope: String,
    pub theme_color: Option<String>,
    pub icon_path: String,
    pub shortcut_path: Option<String>,
    pub aumid: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct LocalProjectInfo {
    pub id: String,
    pub folder_path: String,
    pub folder_hash: String,
    pub virtual_host: String,
    pub entry_url: String,
    pub display_name: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct AdblockSummary {
    pub enabled: bool,
    pub total_blocked_count: i64,
    pub rule_count: i32,
    pub current_site_allowlisted: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct BrowserViewModel {
    pub active_space_id: String,
    pub active_tab_id: Option<String>,
    pub spaces: Vec<SpaceSnapshot>,
    pub adblock: AdblockSummary,
    pub extensions: Vec<InstalledExtensionInfo>,
    pub pwa_apps: Vec<PwaAppInfo>,
    pub local_projects: Vec<LocalProjectInfo>,
    pub sync_pending_op_count: i64,
    pub device_node_id: String,
}

pub const SUSPEND: &str = "memory.suspendAfterSeconds";
pub const DISPOSE: &str = "memory.disposeAfterSeconds";
pub const SEARCH: &str = "ux.searchEngine";
pub const ADDRESS_BAR_STYLE: &str = "address_bar.style";
pub const ADDRESS_BAR_POSITION: &str = "address_bar.position";
pub const ANDROID_SKIN: &str = "ux.androidSkin";

pub(crate) fn defaults() -> std::collections::BTreeMap<String, String> {
    [
        ("adblock.enabled", "true"),
        (SUSPEND, "300"),
        (DISPOSE, "1800"),
        ("ux.sidebarCollapsible", "true"),
        (ADDRESS_BAR_STYLE, "independent"),
        (ADDRESS_BAR_POSITION, "bottom"),
        (ANDROID_SKIN, "m3_expressive"),
        (SEARCH, "https://www.bing.com/search?q={query}"),
        ("sync.enabled", "false"),
    ]
    .into_iter()
    .map(|(k, v)| (k.into(), v.into()))
    .collect()
}

pub(crate) fn valid_setting(key: &str, value: &str) -> bool {
    match key {
        SUSPEND | DISPOSE => value.parse::<u64>().is_ok_and(|s| s > 0),
        SEARCH => {
            value.contains("{query}")
                && url::Url::parse(value).is_ok_and(|u| matches!(u.scheme(), "http" | "https"))
        }
        "adblock.enabled" | "ux.sidebarCollapsible" | "sync.enabled" => {
            matches!(value, "true" | "false")
        }
        ADDRESS_BAR_STYLE => matches!(value, "independent" | "integrated"),
        ADDRESS_BAR_POSITION => matches!(value, "bottom" | "top"),
        ANDROID_SKIN => {
            let id = value.strip_prefix("custom:").unwrap_or(value);
            id.starts_with(|c: char| c.is_ascii_alphanumeric())
                && id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
                && !id.ends_with('.')
                && !id.contains("..")
        }
        _ => !key.trim().is_empty(),
    }
}

pub fn settings(model: &Model) -> Vec<SettingDescriptor> {
    localized_settings(model, Locale::En)
}

pub(crate) fn localized_settings(model: &Model, locale: Locale) -> Vec<SettingDescriptor> {
    use SettingItemKind::*;
    let descriptor = |key: &str, section: &str, kind, choices: &[&str]| {
        let value = model.settings[key].clone();
        SettingDescriptor {
            key: key.into(),
            section: locale.text(section).into(),
            title: locale.text(&format!("{key}.title")).into(),
            description: locale.text(&format!("{key}.description")).into(),
            choice_labels: choices
                .iter()
                .map(|v| locale.text(&format!("choice.{v}")).into())
                .collect(),
            platforms: if key == ANDROID_SKIN {
                vec!["android".into()]
            } else {
                vec![]
            },
            kind,
            bool_value: value == "true",
            string_value: value,
            choices: choices.iter().map(|s| s.to_string()).collect(),
        }
    };
    vec![
        descriptor("adblock.enabled", "settings.privacy", Toggle, &[]),
        descriptor(
            SUSPEND,
            "settings.memory",
            Choice,
            &["60", "300", "900", "1800"],
        ),
        descriptor(
            DISPOSE,
            "settings.memory",
            Choice,
            &["900", "1800", "3600", "7200"],
        ),
        descriptor("ux.sidebarCollapsible", "settings.interface", Toggle, &[]),
        descriptor(
            ADDRESS_BAR_STYLE,
            "settings.addressBar",
            Choice,
            &["independent", "integrated"],
        ),
        descriptor(
            ADDRESS_BAR_POSITION,
            "settings.addressBar",
            Choice,
            &["bottom", "top"],
        ),
        descriptor(SEARCH, "settings.search", Text, &[]),
        descriptor("sync.enabled", "settings.sync", Toggle, &[]),
        descriptor(
            ANDROID_SKIN,
            "settings.interface",
            Choice,
            &["m3_expressive", "hyper_style"],
        ),
    ]
}

pub fn tab_context_menu(model: &Model, tab_id: &str) -> Vec<ContextMenuItem> {
    localized_tab_menu(model, tab_id, Locale::En, "")
}

pub(crate) fn localized_tab_menu(
    model: &Model,
    tab_id: &str,
    locale: Locale,
    initial_space: &str,
) -> Vec<ContextMenuItem> {
    let Some(tab) = model.tabs.get(tab_id) else {
        return vec![];
    };
    let item = |action: &str, label: &str, shortcut: Option<&str>| ContextMenuItem {
        action_id: action.into(),
        label: label.into(),
        accelerator: shortcut.map(String::from),
        is_enabled: true,
        ..Default::default()
    };
    let mut pin = item(
        "tab.pin",
        if tab.is_pinned {
            locale.text("tab.unpin")
        } else {
            locale.text("tab.pin")
        },
        Some("Ctrl+Shift+P"),
    );
    pin.is_checked = tab.is_pinned;
    let mut suspend = item("tab.suspend", locale.text("tab.suspend"), None);
    suspend.is_enabled = !tab.is_audible
        && model.active_tab_id.as_deref() != Some(tab_id)
        && tab.memory_tier == TabMemoryTier::Active;
    let mut dest = item("tab.move", locale.text("tab.move"), None);
    dest.children = model
        .ordered_spaces()
        .into_iter()
        .filter(|s| s.id != tab.space_id)
        .map(|s| {
            item(
                &format!("tab.move:{}", s.id),
                locale.space_name(&s.id, &s.name, initial_space),
                None,
            )
        })
        .collect();
    dest.is_enabled = !dest.children.is_empty();
    vec![
        pin,
        item("tab.duplicate", locale.text("tab.duplicate"), None),
        suspend,
        dest,
        ContextMenuItem {
            action_id: "sep1".into(),
            is_separator: true,
            ..Default::default()
        },
        item("tab.devtools", locale.text("tab.devtools"), Some("F12")),
        item("tab.close", locale.text("tab.close"), Some("Ctrl+W")),
    ]
}
