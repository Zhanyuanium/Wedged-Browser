//! Local project mapping and platform PWA installation metadata.
mod icon;
mod manifest;
pub use icon::synthesize_ico;
pub use manifest::{ManifestIcon, PwaManifestCandidate, WebAppManifest, parse_manifest};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{fs, io, path::Path};
use url::Url;

pub fn pwa_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("expected an HTTP(S) page or start URL")]
    InvalidUrl,
    #[error("expected a project directory and a relative entry inside it")]
    InvalidProject,
    #[error("invalid manifest object")]
    InvalidManifest,
    #[error(transparent)]
    Json(#[from] serde_json::Error),
    #[error(transparent)]
    Io(#[from] io::Error),
    #[error(transparent)]
    Image(#[from] image::ImageError),
}
pub type Result<T> = std::result::Result<T, Error>;

fn hash12(s: &str) -> String {
    format!("{:x}", Sha256::digest(s.as_bytes()))[..12].to_string()
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalProjectInfo {
    pub id: String,
    pub folder_path: String,
    pub folder_hash: String,
    pub virtual_host: String,
    pub entry_url: String,
    pub display_name: String,
}

pub fn compute_local_project(
    folder_path: impl AsRef<Path>,
    entry_relative_path: &str,
) -> Result<LocalProjectInfo> {
    // Avoid the Windows extended path prefix when a normal Win32 path works.
    let root = dunce::canonicalize(folder_path)?;
    if !root.is_dir() {
        return Err(Error::InvalidProject);
    }
    let folder_path = root.to_str().ok_or(Error::InvalidProject)?.to_owned();
    let folder_hash = hash12(&folder_path.to_lowercase());
    let virtual_host = format!("{folder_hash}.local.wedged.invalid");
    let mut entry =
        Url::parse(&format!("https://{virtual_host}/")).map_err(|_| Error::InvalidUrl)?;
    let mut path = root.clone();
    {
        let mut segments = entry
            .path_segments_mut()
            .map_err(|_| Error::InvalidProject)?;
        for part in entry_relative_path.split(['/', '\\']) {
            if part == "." {
                continue;
            }
            if part.is_empty() || part.ends_with([' ', '.']) || part.contains([':', '\0']) {
                return Err(Error::InvalidProject);
            }
            path.push(part);
            if path.try_exists()? && !dunce::canonicalize(&path)?.starts_with(&root) {
                return Err(Error::InvalidProject);
            }
            segments.push(part);
        }
    }
    if path.is_dir() {
        return Err(Error::InvalidProject);
    }
    Ok(LocalProjectInfo {
        id: folder_hash.clone(),
        folder_path,
        folder_hash,
        virtual_host,
        entry_url: entry.into(),
        display_name: root
            .file_name()
            .unwrap_or(root.as_os_str())
            .to_string_lossy()
            .into_owned(),
    })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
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

fn web_url(s: &str) -> Result<Url> {
    Url::parse(s)
        .ok()
        .filter(|u| matches!(u.scheme(), "http" | "https"))
        .ok_or(Error::InvalidUrl)
}

/// Match WinUI's start-URL identity after URL normalization.
pub fn pwa_id(start_url: &str) -> Result<String> {
    Ok(hash12(web_url(start_url)?.as_str()))
}

pub fn aumid(id: &str) -> String {
    format!("app.doubao.wedged.pwa.{id}")
}

pub fn prepare_pwa_install(
    candidate: &PwaManifestCandidate,
    icons_root_dir: impl AsRef<Path>,
) -> Result<PwaAppInfo> {
    prepare_pwa_install_for_platform(candidate, icons_root_dir, Platform::Windows)
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Platform {
    Windows,
    Android,
    MacOs,
    Ios,
}

pub fn prepare_pwa_install_for_platform(
    candidate: &PwaManifestCandidate,
    icons_root_dir: impl AsRef<Path>,
    platform: Platform,
) -> Result<PwaAppInfo> {
    let start = web_url(&candidate.start_url)?;
    let id = pwa_id(start.as_str())?;
    let scope = manifest::scope_for(&start, &start, Some(&candidate.scope))?;
    let input = candidate.icon_png_bytes.as_deref();
    let theme = candidate.theme_color.as_deref();
    let (suffix, bytes) = match platform {
        Platform::Windows => ("ico", synthesize_ico(input, &candidate.name, theme)?),
        Platform::MacOs => {
            let source = icon::source_image(input, &candidate.name, theme)?;
            ("icns", icon::icns(&source)?)
        }
        Platform::Android | Platform::Ios => {
            let source = icon::source_image(input, &candidate.name, theme)?;
            if platform == Platform::Android {
                ("android.png", icon::png(&source, 512)?)
            } else {
                ("ios.png", icon::png(&source, 1024)?)
            }
        }
    };
    let root = icons_root_dir.as_ref();
    fs::create_dir_all(root)?;
    let path = root.join(format!("{id}.{suffix}"));
    fs::write(&path, bytes)?;
    Ok(PwaAppInfo {
        aumid: aumid(&id),
        id,
        name: candidate.name.clone(),
        start_url: start.into(),
        scope,
        theme_color: candidate.theme_color.clone(),
        icon_path: path.to_string_lossy().into_owned(),
        shortcut_path: None,
    })
}

#[cfg(test)]
mod tests;
