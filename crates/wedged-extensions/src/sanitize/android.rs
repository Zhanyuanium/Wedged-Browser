use super::{Error, Path, Result, Value, asset, generate, json};
use std::{collections::BTreeMap, fs};

fn assets(dir: &Path, object: &Value, key: &'static str) -> Result<Vec<String>> {
    let Some(value) = object.get(key) else {
        return Ok(Vec::new());
    };
    value
        .as_array()
        .ok_or(Error::Manifest(key))?
        .iter()
        .map(|s| asset(dir, s.as_str().ok_or(Error::Manifest(key))?))
        .collect()
}

/// The host loads the module in the extension's world and calls start()
/// after installing its permission-scoped APIs. Keep the original module
/// base for relative imports. Never interpolate file names as JS source.
pub(super) fn background_module(dir: &Path, m: &Value, id: &str) -> Result<Option<&'static str>> {
    let background = &m["background"];
    let scripts = if let Some(worker) = background.get("service_worker") {
        vec![asset(
            dir,
            worker.as_str().ok_or(Error::Manifest("service_worker"))?,
        )?]
    } else {
        assets(dir, background, "scripts")?
    };
    if scripts.is_empty() {
        return Ok(None);
    }
    let module = format!(
        r#"export const extensionId = {};
const scripts = {};
export async function start() {{
    for (const path of scripts) {{
        const relative = path.split("/").map(encodeURIComponent).join("/");
        await import("./" + relative);
    }}
}}
"#,
        serde_json::to_string(id)?,
        serde_json::to_string(&scripts)?
    );
    const MODULE: &str = "_wedged_android_bg.mjs";
    generate(dir, MODULE, &module)?;
    Ok(Some(MODULE))
}

fn metadata(source: &str) -> Option<BTreeMap<String, Vec<String>>> {
    let mut lines = source
        .trim_start_matches('\u{feff}')
        .lines()
        .map(|line| line.trim().strip_prefix("//").map(str::trim));
    lines.find(|line| *line == Some("==UserScript=="))?;
    let mut fields: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for line in lines.flatten() {
        if line == "==/UserScript==" {
            return Some(fields);
        }
        if let Some(field) = line.strip_prefix('@') {
            let (key, value) = field.split_once(char::is_whitespace).unwrap_or((field, ""));
            fields
                .entry(key.to_ascii_lowercase())
                .or_default()
                .push(value.trim().into());
        }
    }
    None
}

/// Only declared content scripts are candidates. Metadata is a request,
/// never a grant. The host must also apply the indexed manifest constraints.
pub(super) fn userscripts(dir: &Path, m: &Value) -> Result<Vec<Value>> {
    let mut scripts = Vec::new();
    let Some(content) = m.get("content_scripts") else {
        return Ok(scripts);
    };
    for (index, entry) in content
        .as_array()
        .ok_or(Error::Manifest("content_scripts"))?
        .iter()
        .enumerate()
    {
        assets(dir, entry, "css")?;
        for path in assets(dir, entry, "js")? {
            let Some(fields) = metadata(&fs::read_to_string(dir.join(&path))?) else {
                continue;
            };
            let main = fields
                .get("inject-into")
                .and_then(|v| v.first())
                .map_or(entry["world"] == "MAIN", |s| {
                    s.eq_ignore_ascii_case("main") || s.eq_ignore_ascii_case("page")
                });
            scripts.push(json!({
                "path":path, "content_script_index":index,
                "world":if main {"MAIN"} else {"ISOLATED"},
                "metadata":fields
            }));
        }
    }
    Ok(scripts)
}
