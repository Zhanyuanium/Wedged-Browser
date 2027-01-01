//! Bounded, synchronous icon acquisition. Call from a shell worker thread.
use crate::{PwaManifestCandidate, Result, icon, web_url};
use base64::{
    Engine,
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
};
use image::{ImageFormat, RgbaImage, imageops};
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs,
    io::Read,
    path::{Path, PathBuf},
    sync::LazyLock,
    time::{Duration, Instant},
};
use url::Url;

const MAX_BYTES: usize = 2 << 20;
const REQUEST: Duration = Duration::from_secs(4);
const BUDGET: Duration = Duration::from_secs(8);
const RETRY_AFTER: Duration = Duration::from_secs(60);

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Favicon {
    pub ok: bool,
    pub path: Option<PathBuf>,
    pub source_url: Option<String>,
    pub width: u32,
    pub height: u32,
}

static HTTP: LazyLock<ureq::Agent> = LazyLock::new(|| {
    #[allow(
        deprecated,
        reason = "ring avoids an AWS-LC toolchain on mobile targets; it lacks post-quantum key exchange"
    )]
    let provider = rustls::crypto::ring::default_provider();
    let tls = ureq::tls::TlsConfig::builder()
        .unversioned_rustls_crypto_provider(provider.into())
        .build();
    ureq::Agent::config_builder()
        .tls_config(tls)
        .max_redirects(3)
        .build()
        .into()
});

fn data_uri(url: &Url) -> Option<Vec<u8>> {
    let (meta, data) = url.path().split_once(',')?;
    let decoded = percent_encoding::percent_decode_str(data).collect::<Vec<_>>();
    if meta.rsplit(';').next()?.eq_ignore_ascii_case("base64") {
        STANDARD
            .decode(&decoded)
            .or_else(|_| STANDARD_NO_PAD.decode(&decoded))
            .ok()
    } else {
        Some(decoded)
    }
}

fn fetch(url: &Url, deadline: Instant) -> Option<RgbaImage> {
    let remaining = deadline.checked_duration_since(Instant::now())?;
    let bytes = match url.scheme() {
        "data" => data_uri(url)?,
        "http" | "https" if url.username().is_empty() && url.password().is_none() => {
            let mut response = HTTP
                .get(url.as_str())
                .config()
                .timeout_global(Some(REQUEST.min(remaining)))
                .build()
                .call()
                .ok()?;
            if !response.status().is_success() {
                return None;
            }
            response
                .body_mut()
                .with_config()
                .limit(MAX_BYTES as u64)
                .read_to_vec()
                .ok()?
        }
        _ => return None,
    };
    decode(&bytes)
}

fn decode(bytes: &[u8]) -> Option<RgbaImage> {
    if bytes.len() > MAX_BYTES {
        return None;
    }
    icon::decode(bytes).ok()
}

fn first<'a>(
    page: &Url,
    sources: impl Iterator<Item = &'a str>,
    deadline: Instant,
) -> Option<(RgbaImage, String)> {
    let mut seen = HashSet::new();
    for src in sources {
        if Instant::now() >= deadline {
            break;
        }
        if src.trim().is_empty() || src.len() > MAX_BYTES * 3 + 256 {
            continue;
        }
        let Ok(mut url) = page.join(src) else {
            continue;
        };
        url.set_fragment(None);
        if !seen.insert(url.clone()) {
            continue;
        }
        if let Some(image) = fetch(&url, deadline) {
            return Some((image, url.into()));
        }
    }
    None
}

fn cache_path(page: &Url, root: &Path) -> PathBuf {
    let origin = page.origin().ascii_serialization();
    root.join(format!("{:x}.png", Sha256::digest(origin.as_bytes())))
}

fn recent_miss(path: &Path) -> bool {
    fs::metadata(path.with_extension("miss"))
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.elapsed().ok())
        .is_some_and(|age| age < RETRY_AFTER)
}

// Only read the fixed PNG signature and IHDR prefix. Writers publish atomically.
fn lookup(path: &Path) -> Option<Favicon> {
    let mut header = [0; 24];
    fs::File::open(path).ok()?.read_exact(&mut header).ok()?;
    if &header[..16] != b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR" {
        return None;
    }
    let width = u32::from_be_bytes(header[16..20].try_into().ok()?);
    let height = u32::from_be_bytes(header[20..24].try_into().ok()?);
    if !(1..=256).contains(&width) || !(1..=256).contains(&height) {
        return None;
    }
    Some(Favicon {
        ok: true,
        path: Some(path.into()),
        source_url: None,
        width,
        height,
    })
}

fn store(path: PathBuf, image: RgbaImage, source_url: Option<String>) -> Result<Favicon> {
    let side = image.width().max(image.height());
    let image = if side > 256 {
        let scale = |n: u32| ((n * 256 + side / 2) / side).max(1);
        imageops::resize(
            &image,
            scale(image.width()),
            scale(image.height()),
            imageops::FilterType::Lanczos3,
        )
    } else {
        image
    };
    let dir = path.parent().unwrap();
    fs::create_dir_all(dir)?;
    let mut file = tempfile::NamedTempFile::new_in(dir)?;
    image.write_to(file.as_file_mut(), ImageFormat::Png)?;
    file.persist(&path).map_err(|e| e.error)?;
    let _ = fs::remove_file(path.with_extension("miss"));
    Ok(Favicon {
        ok: true,
        path: Some(path),
        source_url,
        width: image.width(),
        height: image.height(),
    })
}

pub fn get_cached(page_url: &str, root: &Path) -> Result<Favicon> {
    Ok(lookup(&cache_path(&web_url(page_url)?, root)).unwrap_or_default())
}

pub fn cache_bytes(
    page_url: &str,
    bytes: &[u8],
    source: Option<String>,
    root: &Path,
) -> Result<Favicon> {
    let page = web_url(page_url)?;
    let Some(image) = decode(bytes) else {
        return Ok(Favicon::default());
    };
    store(cache_path(&page, root), image, source)
}

pub fn resolve(page_url: &str, sources: &[String], root: &Path) -> Result<Favicon> {
    let page = web_url(page_url)?;
    let path = cache_path(&page, root);
    if let Some(hit) = lookup(&path) {
        return Ok(hit);
    }
    if recent_miss(&path) {
        return Ok(Favicon::default());
    }
    let fallback = format!("{}/favicon.ico", page.origin().ascii_serialization());
    let urls = sources
        .iter()
        .map(String::as_str)
        .chain([fallback.as_str()]);
    if let Some((image, source)) = first(&page, urls, Instant::now() + BUDGET) {
        return store(path, image, Some(source));
    }
    fs::create_dir_all(root)?;
    fs::write(path.with_extension("miss"), [])?;
    Ok(Favicon::default())
}

pub(super) fn for_install(candidate: &PwaManifestCandidate, page: &Url) -> Option<RgbaImage> {
    if let Some(image) = candidate.icon_png_bytes.as_deref().and_then(decode) {
        return Some(image);
    }
    let deadline = Instant::now() + BUDGET;
    if let Some((image, _)) = first(page, candidate.sources(), deadline) {
        return Some(image);
    }
    if let Some(root) = &candidate.favicon_cache_dir {
        let path = cache_path(page, Path::new(root));
        if let Some(image) = fs::read(&path).ok().and_then(|bytes| decode(&bytes)) {
            return Some(image);
        }
        if recent_miss(&path) {
            return None;
        }
    }
    let url = Url::parse(&format!(
        "{}/favicon.ico",
        page.origin().ascii_serialization()
    ))
    .ok()?;
    fetch(&url, deadline)
}
