use crate::{Error, Result, web_url};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use url::Url;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManifestIcon {
    pub src: String,
    pub sizes: Option<String>,
    #[serde(rename = "type")]
    pub mime_type: Option<String>,
    pub purpose: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WebAppManifest {
    pub name: String,
    pub short_name: Option<String>,
    pub start_url: String,
    pub scope: String,
    pub theme_color: Option<String>,
    pub icons: Vec<ManifestIcon>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PwaManifestCandidate {
    pub name: String,
    pub start_url: String,
    pub scope: String,
    pub theme_color: Option<String>,
    pub icon_url: Option<String>,
    #[serde(default, with = "png_bytes", alias = "iconBytes", alias = "icon_bytes")]
    pub icon_png_bytes: Option<Vec<u8>>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub icons: Vec<ManifestIcon>,
    #[serde(
        default,
        alias = "icon_urls",
        alias = "candidateUrls",
        skip_serializing_if = "Vec::is_empty"
    )]
    pub icon_urls: Vec<String>,
    #[serde(
        default,
        alias = "favicon_cache_dir",
        skip_serializing_if = "Option::is_none"
    )]
    pub favicon_cache_dir: Option<String>,
}

// System.Text.Json encodes byte[] as a base64 string.
mod png_bytes {
    use base64::{Engine, engine::general_purpose::STANDARD};
    use serde::{Deserialize, Deserializer, Serializer, de};

    pub fn serialize<S: Serializer>(
        bytes: &Option<Vec<u8>>,
        serializer: S,
    ) -> Result<S::Ok, S::Error> {
        match bytes {
            Some(bytes) => serializer.serialize_str(&STANDARD.encode(bytes)),
            None => serializer.serialize_none(),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(
        deserializer: D,
    ) -> Result<Option<Vec<u8>>, D::Error> {
        Option::<String>::deserialize(deserializer)?
            .map(|s| STANDARD.decode(s).map_err(de::Error::custom))
            .transpose()
    }
}

fn text(value: &Value) -> Option<String> {
    value
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
}

pub(super) fn scope_for(page: &Url, start: &Url, scope: Option<&str>) -> Result<String> {
    let mut url = scope
        .filter(|s| !s.is_empty())
        .and_then(|s| page.join(s).ok())
        .filter(|u| u.origin() == start.origin() && start.path().starts_with(u.path()))
        .unwrap_or(start.join(".").map_err(|_| Error::InvalidUrl)?);
    url.set_query(None);
    url.set_fragment(None);
    Ok(url.into())
}

pub fn parse_manifest(page_url: &str, manifest_json: &str) -> Result<WebAppManifest> {
    let page = web_url(page_url)?;
    let m: Value = serde_json::from_str(manifest_json.trim_start_matches('\u{feff}'))?;
    if !m.is_object() {
        return Err(Error::InvalidManifest);
    }
    let short_name = text(&m["short_name"]);
    let name = text(&m["name"])
        .or_else(|| short_name.clone())
        .unwrap_or_else(|| page.host_str().unwrap_or_default().into());
    let start = text(&m["start_url"])
        .and_then(|s| page.join(&s).ok())
        .filter(|u| u.origin() == page.origin())
        .unwrap_or_else(|| page.clone());
    let scope = scope_for(&page, &start, m["scope"].as_str())?;
    let icons = m["icons"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|icon| {
            let src = page.join(&text(&icon["src"])?).ok()?;
            matches!(src.scheme(), "http" | "https" | "data").then(|| ManifestIcon {
                src: src.into(),
                sizes: text(&icon["sizes"]),
                mime_type: text(&icon["type"]),
                purpose: text(&icon["purpose"]),
            })
        })
        .collect();
    Ok(WebAppManifest {
        name,
        short_name,
        start_url: start.into(),
        scope,
        theme_color: text(&m["theme_color"]),
        icons,
    })
}

impl ManifestIcon {
    fn rank(&self) -> (u32, bool) {
        let size = self
            .sizes
            .as_deref()
            .unwrap_or_default()
            .split_whitespace()
            .filter_map(|s| s.split_once(['x', 'X']))
            .filter_map(|(w, h)| Some(w.parse::<u32>().ok()?.min(h.parse().ok()?)))
            .max()
            .unwrap_or(0);
        (
            size,
            self.mime_type.as_deref() == Some("image/png") || self.src.ends_with(".png"),
        )
    }
}

impl PwaManifestCandidate {
    pub(super) fn sources(&self) -> impl Iterator<Item = &str> {
        let mut icons: Vec<_> = self.icons.iter().collect();
        icons.sort_by_key(|icon| std::cmp::Reverse(icon.rank()));
        icons
            .into_iter()
            .map(|icon| icon.src.as_str())
            .chain(self.icon_urls.iter().map(String::as_str))
            .chain(self.icon_url.as_deref())
    }
}

impl From<WebAppManifest> for PwaManifestCandidate {
    fn from(m: WebAppManifest) -> Self {
        let icon_url = m
            .icons
            .iter()
            .max_by_key(|icon| icon.rank())
            .map(|icon| icon.src.clone());
        Self {
            name: m.name,
            start_url: m.start_url,
            scope: m.scope,
            theme_color: m.theme_color,
            icon_url,
            icon_png_bytes: None,
            icons: m.icons,
            icon_urls: vec![],
            favicon_cache_dir: None,
        }
    }
}
