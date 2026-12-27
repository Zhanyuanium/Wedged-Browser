use crate::{Error, Result, crx};
use std::{
    fs::{self, File},
    io::{self, Cursor, Read},
    path::{Path, PathBuf},
};
use walkdir::WalkDir;
use zip::ZipArchive;

const MAX_ENTRIES: usize = 20_000;
const MAX_BYTES: u64 = 256 * 1024 * 1024;

/// Use the same portable path grammar for archives, folder imports, and
/// manifest references. This also excludes Windows device names and ADS.
pub(crate) fn relative(name: &str) -> Result<PathBuf> {
    let path = name.replace('\\', "/");
    if path.contains("..")
        || path.split('/').any(|part| {
            let stem = part
                .split('.')
                .next()
                .unwrap_or_default()
                .trim_end()
                .to_ascii_uppercase();
            part.is_empty()
                || part.ends_with([' ', '.'])
                || part
                    .chars()
                    .any(|c| c.is_control() || r#"<>:"|?*"#.contains(c))
                || matches!(
                    stem.as_str(),
                    "NUL" | "CON" | "AUX" | "PRN" | "CONIN$" | "CONOUT$"
                )
                || (stem.starts_with("COM") || stem.starts_with("LPT"))
                    && stem[3..].chars().count() == 1
                    && stem.ends_with(|c: char| c.is_ascii_digit() || "¹²³".contains(c))
        })
    {
        return Err(Error::Path(name.into()));
    }
    Ok(path.into())
}

fn copy_entry(
    root: &Path,
    name: &str,
    directory: bool,
    input: impl Read,
    remaining: &mut u64,
) -> Result<()> {
    let target = root.join(relative(name)?);
    if directory {
        fs::create_dir_all(target)?;
    } else {
        fs::create_dir_all(target.parent().unwrap())?;
        let mut file = File::create_new(target)?;
        let n = io::copy(&mut input.take(*remaining + 1), &mut file)?;
        *remaining = remaining.checked_sub(n).ok_or(Error::Limit)?;
    }
    Ok(())
}

pub(crate) fn unpack(source: &Path, stage: &Path) -> Result<Option<(String, Option<Vec<u8>>)>> {
    let mut remaining = MAX_BYTES;
    if source.is_dir() {
        if stage.canonicalize()?.starts_with(source.canonicalize()?) {
            return Err(Error::Path("destination inside source".into()));
        }
        for (index, entry) in WalkDir::new(source).min_depth(1).into_iter().enumerate() {
            if index >= MAX_ENTRIES {
                return Err(Error::Limit);
            }
            let entry = entry.map_err(io::Error::from)?;
            let path = entry.path();
            let name = path
                .strip_prefix(source)
                .unwrap()
                .to_str()
                .ok_or(Error::Path("non-UTF8 path".into()))?;
            let ty = entry.file_type();
            #[cfg(windows)]
            {
                use std::os::windows::fs::MetadataExt;
                if fs::symlink_metadata(path)?.file_attributes() & 0x400 != 0 {
                    return Err(Error::Path(name.into()));
                }
            }
            if ty.is_dir() {
                copy_entry(stage, name, true, io::empty(), &mut remaining)?;
            } else if ty.is_file() {
                copy_entry(stage, name, false, File::open(path)?, &mut remaining)?;
            } else {
                return Err(Error::Path(name.into()));
            }
        }
        return Ok(None);
    }

    let mut bytes = Vec::new();
    File::open(source)?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_BYTES {
        return Err(Error::Limit);
    }
    let (payload, identity) = if bytes.starts_with(b"Cr24")
        || source
            .extension()
            .is_some_and(|e| e.eq_ignore_ascii_case("crx"))
    {
        let parsed = crx::parse_crx3(&bytes)?;
        (parsed.zip, Some((parsed.extension_id, parsed.public_key)))
    } else if bytes.starts_with(b"PK\x03\x04") {
        (bytes.as_slice(), None)
    } else {
        return Err(Error::Crx);
    };
    let mut zip = ZipArchive::new(Cursor::new(payload))?;
    if zip.len() > MAX_ENTRIES || zip.has_overlapping_files()? {
        return Err(Error::Limit);
    }
    for index in 0..zip.len() {
        let entry = zip.by_index(index)?;
        let name = entry.name().to_owned();
        if entry.is_symlink() {
            return Err(Error::Path(name));
        }
        let directory = entry.is_dir();
        let name = if directory {
            name.strip_suffix(['/', '\\']).unwrap_or(&name)
        } else {
            &name
        };
        copy_entry(stage, name, directory, entry, &mut remaining)?;
    }
    Ok(identity)
}
