//! Import explicitly selected packages into a private extensions root.
//! CRX identity extraction does not authenticate the publisher.
//!
//! WebView2 hosts associate each `wedged.probe` message's `tabId` with its
//! sending WebView and role. Resolve `wedged.route` requests (`requestId`,
//! `extensionId`, `method`, `args`, optional `popupTabId`) against the active
//! content tab in that registry. Reply to the originating WebView with
//! `{kind:"wedged.reply", requestId, result, popupTabIds, error?}`.
//! Validate sender, permissions, and method at the host boundary.
mod crx;
mod package;
mod sanitize;

use base64::{Engine, engine::general_purpose::STANDARD};
pub use crx::{Crx3, extension_id_from_public_key, parse_crx3};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{fs, io, path::Path};
use walkdir::WalkDir;

pub fn extensions_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("invalid CRX3 header or inconsistent identity")]
    Crx,
    #[error("unsafe extension path: {0}")]
    Path(String),
    #[error("invalid extension manifest: {0}")]
    Manifest(&'static str),
    #[error("package exceeds import limits or contains overlapping entries")]
    Limit,
    #[error(transparent)]
    Io(#[from] io::Error),
    #[error(transparent)]
    Zip(#[from] zip::result::ZipError),
    #[error(transparent)]
    Json(#[from] serde_json::Error),
}
pub type Result<T> = std::result::Result<T, Error>;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum TargetProfile {
    WinWebView2,
    AppleWKExt,
    AndroidIsolated,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledExtensionInfo {
    pub extension_id: String,
    pub name: String,
    pub version: String,
    pub description: String,
    pub enabled: bool,
    pub unpacked_dir: String,
    /// Relative to the unpacked extension, suitable for an extension URL.
    pub default_popup_path: Option<String>,
    pub icon_path: Option<String>,
    pub has_background: bool,
    pub target_profile: TargetProfile,
}

// Hash the same ordered, length-framed contents for folder and ZIP imports.
// Do this before target-specific transformations.
fn content_id(root: &Path) -> Result<String> {
    let mut digest = Sha256::new();
    for entry in WalkDir::new(root).sort_by_file_name() {
        let entry = entry.map_err(io::Error::from)?;
        if !entry.file_type().is_file() {
            continue;
        }
        let name = entry
            .path()
            .strip_prefix(root)
            .unwrap()
            .to_string_lossy()
            .replace('\\', "/");
        digest.update((name.len() as u64).to_le_bytes());
        digest.update(name.as_bytes());
        digest.update(fs::metadata(entry.path())?.len().to_le_bytes());
        io::copy(&mut fs::File::open(entry.path())?, &mut digest)?;
    }
    Ok(crx::encode_id(&digest.finalize()))
}

fn required(m: &Value, field: &'static str) -> Result<String> {
    m[field]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .map(str::to_owned)
        .ok_or(Error::Manifest(field))
}

/// Publish a sanitized copy under a new ID directory. Existing installations
/// are never replaced. For keyless imports, map the stable content ID to the
/// runtime ID returned by WebView2 when loading the unpacked directory.
pub fn install_extension_package(
    source_path: impl AsRef<Path>,
    extensions_root_dir: impl AsRef<Path>,
    target_profile: TargetProfile,
) -> Result<InstalledExtensionInfo> {
    let root = extensions_root_dir.as_ref();
    fs::create_dir_all(root)?;
    let stage = tempfile::tempdir_in(root)?;
    let dir = stage.path();
    let identity = package::unpack(source_path.as_ref(), dir)?;
    let manifest = dir.join("manifest.json");
    let raw = fs::read_to_string(&manifest)?;
    let mut m: Value = serde_json::from_str(raw.trim_start_matches('\u{feff}'))?;
    if !matches!(m["manifest_version"].as_u64(), Some(2 | 3)) {
        return Err(Error::Manifest("manifest_version"));
    }
    let name = required(&m, "name")?;
    let version = required(&m, "version")?;
    let key_id = m
        .get("key")
        .map(|key| {
            let bytes = STANDARD
                .decode(
                    key.as_str()
                        .ok_or(Error::Crx)?
                        .split_whitespace()
                        .collect::<String>(),
                )
                .map_err(|_| Error::Crx)?;
            if bytes.is_empty() {
                return Err(Error::Crx);
            }
            Ok(extension_id_from_public_key(&bytes))
        })
        .transpose()?;
    let extension_id = match identity {
        Some((id, key)) => {
            if key_id.is_some_and(|other| other != id) {
                return Err(Error::Crx);
            }
            // Chromium reads the developer key when loading an unpacked CRX.
            if let Some(key) = key {
                m["key"] = STANDARD.encode(key).into();
            }
            id
        }
        None => match key_id {
            Some(id) => id,
            None => content_id(dir)?,
        },
    };
    let destination = root.join(&extension_id);
    if destination.try_exists()? {
        return Err(
            io::Error::new(io::ErrorKind::AlreadyExists, "extension already installed").into(),
        );
    }
    let popup = ["action", "browser_action", "page_action"]
        .iter()
        .find_map(|&key| m[key]["default_popup"].as_str())
        .filter(|s| !s.is_empty());
    let popup = popup.map(|s| sanitize::asset(dir, s)).transpose()?;
    let icon = m["icons"]
        .as_object()
        .and_then(|icons| {
            icons
                .iter()
                .max_by_key(|(size, _)| size.parse::<u32>().unwrap_or_default())
        })
        .and_then(|(_, s)| s.as_str())
        .map(|s| sanitize::asset(dir, s))
        .transpose()?;

    sanitize::apply(dir, &mut m, target_profile, &extension_id, popup.as_deref())?;
    fs::write(manifest, serde_json::to_vec_pretty(&m)?)?;
    fs::rename(dir, &destination)?;
    Ok(InstalledExtensionInfo {
        extension_id,
        name,
        version,
        enabled: true,
        description: m["description"].as_str().unwrap_or_default().into(),
        unpacked_dir: destination.to_string_lossy().into_owned(),
        default_popup_path: popup,
        icon_path: icon,
        has_background: m["background"].is_object(),
        target_profile,
    })
}

#[cfg(test)]
mod tests;
