use super::*;
use TargetProfile::*;
use serde_json::json;
use std::io::{Cursor, Write};
use zip::{ZipWriter, write::SimpleFileOptions};

fn archive(files: &[(&str, &str)]) -> Vec<u8> {
    let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
    for (name, data) in files {
        zip.start_file(*name, SimpleFileOptions::default()).unwrap();
        zip.write_all(data.as_bytes()).unwrap();
    }
    zip.finish().unwrap().into_inner()
}

fn fixture(header: &[u8]) -> Vec<u8> {
    let mut crx = b"Cr24\x03\0\0\0".to_vec();
    crx.extend((header.len() as u32).to_le_bytes());
    crx.extend(header);
    crx.extend(archive(&[(
        "manifest.json",
        r#"{"name":"Sample","version":"1","manifest_version":3}"#,
    )]));
    crx
}

#[test]
fn crx3_selects_developer_proof_and_persists_chromium_key() {
    // Two RSA proofs followed by signed_header_data (field 10000).
    let mut header = b"\x12\x05\x0a\x03xyz\x12\x05\x0a\x03abc\x82\xf1\x04\x12\x0a\x10".to_vec();
    header.extend(&Sha256::digest(b"abc")[..16]);
    let bytes = fixture(&header);
    let parsed = parse_crx3(&bytes).unwrap();
    assert_eq!(parsed.extension_id, "lkhibglpipabmpokebebeanofnkocccd");
    assert!(parsed.zip.starts_with(b"PK"));
    let tmp = tempfile::tempdir().unwrap();
    let source = tmp.path().join("sample.crx");
    fs::write(&source, &bytes).unwrap();
    let info = install_extension_package(&source, tmp.path(), WinWebView2).unwrap();
    assert_eq!(info.extension_id, parsed.extension_id);
    assert_eq!(read(&info, "manifest.json")["key"], "YWJj");
    assert!(info.has_background);
    assert!(install_extension_package(source, tmp.path(), WinWebView2).is_err());
    *header.last_mut().unwrap() ^= 1;
    assert!(parse_crx3(&fixture(&header)).is_err());
}

#[test]
fn crx3_bounds_and_id_only() {
    let mut header = b"\x82\xf1\x04\x12\x0a\x10".to_vec();
    header.extend([0x0f; 16]);
    let bytes = fixture(&header);
    assert_eq!(parse_crx3(&bytes).unwrap().extension_id, "ap".repeat(16));
    for n in 0..12 + header.len() {
        assert!(parse_crx3(&bytes[..n]).is_err());
    }
    for i in [0, 4, 11, 12] {
        let mut bad = bytes.clone();
        bad[i] ^= 0xff;
        assert!(parse_crx3(&bad).is_err());
    }
}

#[test]
fn rejects_link_entries_even_when_their_names_are_safe() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("links.zip");
    let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
    zip.add_symlink("assets", "../outside", SimpleFileOptions::default())
        .unwrap();
    fs::write(&path, zip.finish().unwrap().into_inner()).unwrap();
    assert!(matches!(
        install_extension_package(path, tmp.path(), WinWebView2),
        Err(Error::Path(_))
    ));
}

#[test]
fn windows_background_page_and_classic_worker() {
    let tmp = tempfile::tempdir().unwrap();
    let dir = tmp.path();
    let src = folder(
        dir,
        json!({"name":"Example","version":"1","manifest_version":2,
        "background":{"page":"ui/popup.html"}}),
    );
    let info = install_extension_package(src, dir, WinWebView2).unwrap();
    let page = fs::read_to_string(Path::new(&info.unpacked_dir).join("ui/popup.html")).unwrap();
    assert!(page.find(sanitize::BG).unwrap() < page.find("app.js").unwrap());
    let src = folder(
        dir,
        json!({"name":"Example","version":"1","manifest_version":3,
        "background":{"service_worker":"bg.js"}}),
    );
    let info = install_extension_package(src, dir, WinWebView2).unwrap();
    let worker = fs::read_to_string(Path::new(&info.unpacked_dir).join("bg.js")).unwrap();
    assert_eq!(
        worker,
        "importScripts('/_wedged_wv2_shim_bg.js');\nstart();"
    );
}

#[test]
fn rejects_zip_slip_before_publishing() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("bad.zip");
    let root = tmp.path().join("root");
    for name in [
        "../escape",
        "sub/../../escape",
        r"sub\..\escape",
        "/escape",
        r"C:\escape",
        "Z:escape",
        r"\\server\share\escape",
        "safe:stream",
        "foo..js",
        "con.txt",
        "trailing./file",
    ] {
        fs::write(&path, archive(&[("ok", "abc"), (name, "bad")])).unwrap();
        assert!(
            matches!(
                install_extension_package(&path, &root, WinWebView2),
                Err(Error::Path(_))
            ),
            "{name}"
        );
        assert_eq!(fs::read_dir(&root).unwrap().count(), 0);
        assert!(!tmp.path().join("escape").exists());
    }
}

fn read(info: &InstalledExtensionInfo, file: &str) -> Value {
    serde_json::from_slice(&fs::read(Path::new(&info.unpacked_dir).join(file)).unwrap()).unwrap()
}

fn folder(tmp: &Path, manifest: Value) -> std::path::PathBuf {
    let source = tmp.join("src");
    fs::create_dir_all(source.join("ui")).unwrap();
    fs::write(source.join("manifest.json"), manifest.to_string()).unwrap();
    fs::write(
        source.join("ui/popup.html"),
        "<!DOCTYPE html><script src='app.js'></script>",
    )
    .unwrap();
    fs::write(source.join("bg.js"), "start();").unwrap();
    source
}

#[test]
fn windows_prelude_precedes_module_and_popup_without_data_plane_proxies() {
    let tmp = tempfile::tempdir().unwrap();
    let src = folder(
        tmp.path(),
        json!({"name":"Example","version":"1","manifest_version":3,
        "action":{"default_popup":"ui/popup.html"},"host_permissions":["https://example.com/*"],
        "background":{"service_worker":"bg.js","type":"module"}}),
    );
    let info = install_extension_package(&src, tmp.path(), WinWebView2).unwrap();
    let dir = Path::new(&info.unpacked_dir);
    assert_eq!(fs::read_to_string(src.join("bg.js")).unwrap(), "start();");
    assert_eq!(
        fs::read_to_string(dir.join("bg.js")).unwrap(),
        "import '/_wedged_wv2_shim_bg.js';\nstart();"
    );
    let popup = fs::read_to_string(dir.join(info.default_popup_path.as_ref().unwrap())).unwrap();
    assert!(popup.starts_with("<!DOCTYPE html><script src=\"/_wedged_wv2_shim_ui.js\""));
    for file in [sanitize::BG, sanitize::UI] {
        let js = fs::read_to_string(dir.join(file)).unwrap();
        for native in ["sendMessage", "tabs.connect", "executeScript", "scripting"] {
            assert!(!js.contains(native));
        }
        for keyword in [
            "postMessage",
            "popupTabIds",
            "tabs.query",
            "getLastFocused",
            "setBadgeText",
        ] {
            assert!(js.contains(keyword));
        }
    }
    let m = read(&info, "manifest.json");
    assert_eq!(m["manifest_version"], 3);
    assert_eq!(m["content_scripts"][0]["js"][0], "_wedged_wv2_probe.js");
    assert!(dir.join("_wedged_wv2_probe.js").is_file());
}

#[test]
fn mv2_scripts_and_apple_event_background() {
    let tmp = tempfile::tempdir().unwrap();
    let src = folder(
        tmp.path(),
        json!({"name":"Example","version":"1","manifest_version":2,
        "background":{"persistent":true,"scripts":["bg.js"]},"incognito":"split",
        "content_security_policy":"script-src 'self' 'wasm-unsafe-eval'; object-src 'none'",
        "permissions":["tabs","chrome://settings/*","edge://*/*"]}),
    );
    let win = install_extension_package(&src, tmp.path().join("win"), WinWebView2).unwrap();
    let m = read(&win, "manifest.json");
    assert_eq!(m["background"]["scripts"], json!([sanitize::BG, "bg.js"]));
    assert_eq!(m["background"]["persistent"], true);
    let apple = install_extension_package(&src, tmp.path().join("apple"), AppleWKExt).unwrap();
    let m = read(&apple, "manifest.json");
    assert_eq!(m["background"]["persistent"], false);
    assert_eq!(m["incognito"], "spanning");
    assert_eq!(m["permissions"], json!(["tabs"]));
    assert_eq!(
        m["content_security_policy"]
            .as_str()
            .unwrap()
            .matches("wasm-unsafe-eval")
            .count(),
        1
    );
}

#[test]
fn apple_offscreen_rewrites_service_worker_and_filters_matches() {
    let tmp = tempfile::tempdir().unwrap();
    let src = folder(
        tmp.path(),
        json!({"name":"Example","version":"1","manifest_version":3,
        "background":{"service_worker":"bg.js","type":"module"},"permissions":["offscreen","tabs"],
        "content_scripts":[{"matches":["edge://*/*","https://*/*"]},{"matches":["chrome://*/*"]}]}),
    );
    let apple = install_extension_package(src, tmp.path(), AppleWKExt).unwrap();
    let m = read(&apple, "manifest.json");
    assert_eq!(
        m["background"],
        json!({"page":"_wv_bg.html","persistent":false})
    );
    assert_eq!(m["permissions"], json!(["tabs"]));
    assert_eq!(m["content_scripts"], json!([{"matches":["https://*/*"]}]));
    assert!(
        m["content_security_policy"]["extension_pages"]
            .as_str()
            .unwrap()
            .contains("'wasm-unsafe-eval'")
    );
    let dir = Path::new(&apple.unpacked_dir);
    let page = fs::read_to_string(dir.join("_wv_bg.html")).unwrap();
    assert!(page.find("_wv_offscreen.js").unwrap() < page.find("/bg.js").unwrap());
    assert!(page.contains("type=\"module\""));
    assert!(
        fs::read_to_string(dir.join("_wv_offscreen.js"))
            .unwrap()
            .contains("iframe")
    );
}

#[test]
fn android_summary_and_stable_content_identity() {
    let tmp = tempfile::tempdir().unwrap();
    let raw = json!({"name":"Example","version":"1","manifest_version":3,
        "permissions":["storage"],"action":{"default_popup":"popup.html"},
        "content_scripts":[{"matches":["https://*/*"],"js":["content.js"]}]})
    .to_string();
    let files = [
        ("manifest.json", raw.as_str()),
        ("popup.html", "hi"),
        ("content.js", ""),
    ];
    let zip = tmp.path().join("example.zip");
    fs::write(&zip, archive(&files)).unwrap();
    let a = install_extension_package(zip, tmp.path(), AndroidIsolated).unwrap();
    let source = tmp.path().join("source");
    fs::create_dir(&source).unwrap();
    for (name, data) in files {
        fs::write(source.join(name), data).unwrap();
    }
    let b = install_extension_package(source, tmp.path().join("another"), AndroidIsolated).unwrap();
    assert_eq!(a.extension_id, b.extension_id);
    let summary = read(&a, "_wedged_android.json");
    assert_eq!(summary["action"]["default_popup"], "popup.html");
    assert_eq!(summary["permissions"], json!(["storage"]));
    assert_eq!(summary["content_scripts"][0]["js"][0], "content.js");
}

#[test]
fn apple_stays_shim_free_and_rejects_transformed_packages() {
    let tmp = tempfile::tempdir().unwrap();
    let src = folder(
        tmp.path(),
        json!({"name":"Example","version":"1","manifest_version":3,
        "permissions":["tabs","debugger","socket"],"optional_permissions":["sockets.tcp"],
        "action":{"default_popup":"ui/popup.html"},"background":{"service_worker":"bg.js"},
        "content_scripts":[{"matches":["https://*/*"],"js":["bg.js"]}]}),
    );
    let apple = install_extension_package(&src, tmp.path().join("apple"), AppleWKExt).unwrap();
    let dir = Path::new(&apple.unpacked_dir);
    for file in WalkDir::new(dir) {
        let file = file.unwrap();
        assert!(!file.file_name().to_string_lossy().contains("_wedged_wv2"));
        if file.file_type().is_file() {
            let text = fs::read_to_string(file.path()).unwrap();
            assert!(!text.contains("_wedged_wv2") && !text.contains("chrome.webview"));
        }
    }
    for file in ["bg.js", "ui/popup.html"] {
        assert_eq!(
            fs::read(dir.join(file)).unwrap(),
            fs::read(src.join(file)).unwrap()
        );
    }
    let m = read(&apple, "manifest.json");
    assert_eq!(m["permissions"], json!(["tabs"]));
    assert_eq!(m["optional_permissions"], json!([]));
    let win = install_extension_package(&src, tmp.path().join("win"), WinWebView2).unwrap();
    assert!(
        install_extension_package(win.unpacked_dir, tmp.path().join("reimport"), AppleWKExt)
            .is_err()
    );
}

#[test]
fn android_module_and_scoped_userscript_requests() {
    let tmp = tempfile::tempdir().unwrap();
    let src = folder(
        tmp.path(),
        json!({"name":"Example","version":"1","manifest_version":3,
        "background":{"service_worker":"bg.js","type":"module"},
        "content_scripts":[{"matches":["https://example.com/*"],"js":["ui/demo.user.js","bg.js"]}]}),
    );
    fs::write(src.join("ui/demo.user.js"),"// ==UserScript==\r\n// @name Demo\n// @match https://example.com/*\n// @grant GM_xmlhttpRequest\n// @grant GM_getValue\n// @connect api.example.com\n// @inject-into page\n// @run-at document-start\n// ==/UserScript==\n// @grant ignored").unwrap();
    let info =
        install_extension_package(&src, tmp.path().join("android"), AndroidIsolated).unwrap();
    let summary = read(&info, "_wedged_android.json");
    let module = fs::read_to_string(
        Path::new(&info.unpacked_dir).join(summary["background_module"].as_str().unwrap()),
    )
    .unwrap();
    assert!(
        module.contains(&info.extension_id)
            && module.contains("await import(")
            && module.contains("bg.js")
    );
    assert_eq!(summary["userscripts"].as_array().unwrap().len(), 1);
    let user = &summary["userscripts"][0];
    assert_eq!(user["world"], "MAIN");
    assert_eq!(
        user["metadata"]["grant"],
        json!(["GM_xmlhttpRequest", "GM_getValue"])
    );
    assert_eq!(user["metadata"]["run-at"][0], "document-start");
    assert_eq!(user["metadata"]["connect"][0], "api.example.com");
    fs::remove_file(src.join("bg.js")).unwrap();
    assert!(install_extension_package(&src, tmp.path().join("bad"), AndroidIsolated).is_err());
}

#[test]
fn missing_and_escaping_manifest_assets_are_rejected() {
    for path in ["../bad.html", "absent.html"] {
        let tmp = tempfile::tempdir().unwrap();
        let src = folder(
            tmp.path(),
            json!({"name":"Example","version":"1","manifest_version":3,"action":{"default_popup":path}}),
        );
        assert!(matches!(
            install_extension_package(src, tmp.path(), WinWebView2),
            Err(Error::Path(_))
        ));
    }
}
