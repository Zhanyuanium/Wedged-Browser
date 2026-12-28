use crate::{Error, Result, TargetProfile, package::relative};
use serde_json::{Value, json};
use std::{fs, io::Write, path::Path};
mod android;

pub const BG: &str = "_wedged_wv2_shim_bg.js";
pub const UI: &str = "_wedged_wv2_shim_ui.js";
const PROBE: &str = "_wedged_wv2_probe.js";

pub fn asset(dir: &Path, name: &str) -> Result<String> {
    let name = name.strip_prefix('/').unwrap_or(name);
    let path = relative(name)?;
    if !dir.join(path).is_file() {
        return Err(Error::Path(name.into()));
    }
    Ok(name.replace('\\', "/"))
}

fn generate(dir: &Path, file: &str, contents: &str) -> Result<()> {
    fs::File::create_new(dir.join(file))?.write_all(contents.as_bytes())?;
    Ok(())
}

fn inject_html(dir: &Path, page: &str, shim: &str) -> Result<()> {
    let path = dir.join(page);
    let mut html = fs::read_to_string(&path)?;
    // Keep standards mode and run before any package script, even if the
    // document omits its optional head tag.
    let trimmed = html.trim_start_matches('\u{feff}').trim_start();
    let mut pos = html.len() - trimmed.len();
    if trimmed
        .get(..9)
        .is_some_and(|s| s.eq_ignore_ascii_case("<!doctype"))
    {
        pos += trimmed
            .find('>')
            .ok_or(Error::Manifest("invalid HTML doctype"))?
            + 1;
    }
    html.insert_str(pos, &format!(r#"<script src="/{shim}"></script>"#));
    fs::write(path, html)?;
    Ok(())
}

fn windows(dir: &Path, m: &mut Value, popup: Option<&str>) -> Result<()> {
    generate(dir, BG, include_str!("wv2.js"))?;
    generate(dir, UI, include_str!("wv2.js"))?;
    generate(dir, PROBE, include_str!("probe.js"))?;
    if let Some(page) = popup {
        inject_html(dir, page, UI)?;
    }
    if m["background"].is_null() {
        m["background"] = json!({});
    }
    if !m["background"].is_object() {
        return Err(Error::Manifest("background"));
    }
    if m["manifest_version"] == 3 {
        if let Some(worker) = m["background"].get("service_worker") {
            let name = asset(
                dir,
                worker.as_str().ok_or(Error::Manifest("service_worker"))?,
            )?;
            // Keep the worker URL and its relative import base unchanged.
            let path = dir.join(name);
            let script = fs::read_to_string(&path)?;
            let prelude = if m["background"]["type"] == "module" {
                format!("import '/{BG}';")
            } else {
                format!("importScripts('/{BG}');")
            };
            fs::write(path, format!("{prelude}\n{script}"))?;
        } else {
            m["background"]["service_worker"] = BG.into();
        }
    } else if let Some(page) = m["background"]["page"].as_str() {
        inject_html(dir, &asset(dir, page)?, BG)?;
    } else {
        if m["background"]["scripts"].is_null() {
            m["background"]["scripts"] = json!([]);
            m["background"]["persistent"] = false.into();
        }
        let scripts = m["background"]["scripts"]
            .as_array_mut()
            .ok_or(Error::Manifest("background.scripts"))?;
        for script in scripts.iter() {
            asset(
                dir,
                script
                    .as_str()
                    .ok_or(Error::Manifest("background.scripts"))?,
            )?;
        }
        scripts.insert(0, BG.into());
    }

    // Never expand the extension's granted host patterns just to probe IDs.
    let mut matches = std::collections::BTreeSet::new();
    for key in ["permissions", "host_permissions"] {
        for pattern in m[key]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
        {
            if pattern == "<all_urls>"
                || ["https://", "http://", "*://"]
                    .iter()
                    .any(|p| pattern.starts_with(p))
            {
                matches.insert(pattern.to_owned());
            }
        }
    }
    if matches.is_empty() && m["content_scripts"].is_null() {
        return Ok(());
    }
    if m["content_scripts"].is_null() {
        m["content_scripts"] = json!([]);
    }
    let scripts = m["content_scripts"]
        .as_array_mut()
        .ok_or(Error::Manifest("content_scripts"))?;
    // Reuse each declaration's include/exclude constraints.
    for script in scripts.iter_mut() {
        if !script.is_object() {
            return Err(Error::Manifest("content_scripts"));
        }
        if script.get("world").and_then(Value::as_str) != Some("MAIN")
            && let Some(js) = script.get_mut("js").and_then(Value::as_array_mut)
        {
            js.insert(0, PROBE.into());
        }
    }
    if !matches.is_empty() {
        scripts.insert(
            0,
            json!({"matches":matches,"js":[PROBE],"run_at":"document_start"}),
        );
    }
    Ok(())
}

fn strip_internal(value: &mut Value) {
    match value {
        Value::Array(items) => {
            items.retain(|v| {
                !v.as_str().is_some_and(|s| {
                    let s = s.trim().to_ascii_lowercase();
                    s.starts_with("chrome://") || s.starts_with("edge://")
                })
            });
            items.iter_mut().for_each(strip_internal);
        }
        Value::Object(map) => map.values_mut().for_each(strip_internal),
        _ => {}
    }
}

fn extension_csp(original: Option<&str>) -> String {
    let mut rules: Vec<_> = original
        .unwrap_or("script-src 'self'; object-src 'self'")
        .split(';')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect();
    if let Some(script) = rules.iter_mut().find(|s| {
        s.split_whitespace()
            .next()
            .is_some_and(|k| k.eq_ignore_ascii_case("script-src"))
    }) {
        if !script.split_whitespace().any(|v| v == "'wasm-unsafe-eval'") {
            script.push_str(" 'wasm-unsafe-eval'");
        }
    } else {
        rules.push("script-src 'self' 'wasm-unsafe-eval'".into());
    }
    rules.join("; ")
}

fn apple(dir: &Path, m: &mut Value) -> Result<()> {
    // A previously transformed WebView2 directory cannot be safely
    // converted back: its worker and popup may already reference shims.
    for file in [BG, UI, PROBE] {
        if dir.join(file).try_exists()? {
            return Err(Error::Manifest("WebView2 artifacts in Apple package"));
        }
    }
    for key in ["permissions", "optional_permissions"] {
        if let Some(items) = m.get_mut(key).and_then(Value::as_array_mut) {
            items.retain(|p| {
                !matches!(
                    p.as_str(),
                    Some(
                        "debugger"
                            | "socket"
                            | "sockets"
                            | "sockets.tcp"
                            | "sockets.tcpServer"
                            | "sockets.udp"
                    )
                )
            });
        }
    }
    m.as_object_mut().unwrap().remove("sockets");
    strip_internal(m);
    if let Some(scripts) = m["content_scripts"].as_array_mut() {
        scripts.retain(|s| s["matches"].as_array().is_some_and(|a| !a.is_empty()));
    }
    m["incognito"] = "spanning".into();
    let mv2 = m["manifest_version"] == 2;
    if mv2 {
        if m["background"].is_object() {
            m["background"]["persistent"] = false.into();
        }
        m["content_security_policy"] = extension_csp(m["content_security_policy"].as_str()).into();
    } else {
        let csp = &mut m["content_security_policy"];
        if !csp.is_null() && !csp.is_object() {
            return Err(Error::Manifest("content_security_policy"));
        }
        csp["extension_pages"] = extension_csp(csp["extension_pages"].as_str()).into();
    }
    let mut offscreen = false;
    if let Some(items) = m["permissions"].as_array_mut() {
        offscreen = items.iter().any(|p| p == "offscreen");
        items.retain(|p| p != "offscreen");
    }
    if offscreen {
        let mut page =
            String::from("<!doctype html><body><script src=\"_wv_offscreen.js\"></script>");
        let module = if m["background"]["type"] == "module" {
            " type=\"module\""
        } else {
            ""
        };
        let scripts = m["background"]["service_worker"]
            .as_str()
            .into_iter()
            .chain(
                m["background"]["scripts"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str),
            );
        for script in scripts {
            let name = asset(dir, script)?.replace('&', "&amp;");
            page.push_str(&format!("<script{module} src=\"/{name}\"></script>"));
        }
        generate(dir, "_wv_offscreen.js", include_str!("offscreen.js"))?;
        generate(dir, "_wv_bg.html", &page)?;
        m["background"] = json!({"page":"_wv_bg.html","persistent":false});
    }
    Ok(())
}

pub fn apply(
    dir: &Path,
    m: &mut Value,
    target: TargetProfile,
    id: &str,
    popup: Option<&str>,
) -> Result<()> {
    match target {
        TargetProfile::WinWebView2 => windows(dir, m, popup),
        TargetProfile::AppleWKExt => apple(dir, m),
        TargetProfile::AndroidIsolated => {
            let background_module = android::background_module(dir, m, id)?;
            let userscripts = android::userscripts(dir, m)?;
            let summary = json!({
                "extension_id":id, "origin":format!("https://{id}.ext.wedged.local/"),
                "manifest_version":m["manifest_version"],"name":m["name"],"version":m["version"],
                "description":m["description"], "background":m["background"],
                "background_module":background_module, "userscripts":userscripts,
                "content_scripts":m.get("content_scripts").cloned().unwrap_or(json!([])),
                "permissions":m.get("permissions").cloned().unwrap_or(json!([])),
                "host_permissions":m.get("host_permissions").cloned().unwrap_or(json!([])),
                "action":{"default_popup":popup}
            });
            generate(
                dir,
                "_wedged_android.json",
                &serde_json::to_string_pretty(&summary)?,
            )
        }
    }
}
