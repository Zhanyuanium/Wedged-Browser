use serde::{Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
#[cfg(feature = "direct-dist")]
use std::io::{Cursor, Write};
use std::{fs, path::Path};
use wedged_adblock::{AdblockCheckResult, AdblockEngine, CosmeticFilterResult};
use wedged_core::*;
use wedged_ffi::WedgedEngine;
#[cfg(feature = "direct-dist")]
use zip::{ZipWriter, write::SimpleFileOptions};

fn decode<T: DeserializeOwned + Serialize>(bytes: Vec<u8>) -> T {
    let value: T = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(
        serde_json::to_value(&value).unwrap(),
        serde_json::from_slice::<Value>(&bytes).unwrap()
    );
    value
}

fn fields(value: impl Serialize, expected: &str) {
    let value = serde_json::to_value(value).unwrap();
    let object = value.as_object().unwrap();
    assert_eq!(object.len(), expected.split_whitespace().count(), "{value}");
    for key in expected.split_whitespace() {
        assert!(object.contains_key(key), "missing {key} in {value}");
    }
}

#[test]
fn core_models_match_winui_record_keys_and_numeric_enums() {
    fields(
        BrowserViewModel::default(),
        "activeSpaceId activeTabId spaces adblock extensions pwaApps localProjects syncPendingOpCount deviceNodeId",
    );
    fields(
        SpaceSnapshot::default(),
        "id name iconGlyph accentHex orderKey pinnedTabs treeTabs",
    );
    fields(
        TabNodeSnapshot::default(),
        "id spaceId parentTabId orderKey title url faviconUrl isPinned isActive isLoading canGoBack canGoForward isMuted isAudible memoryTier blockedCount isLocalProject localOrigin lastActiveUnixMs depth",
    );
    fields(
        NavigationHistorySnapshot::default(),
        "currentIndex entries scrollX scrollY",
    );
    fields(NavigationHistoryEntry::default(), "url title");
    fields(
        OmniBarSuggestion::default(),
        "id kind title subtitle urlOrAction score tabId",
    );
    fields(
        SettingDescriptor::default(),
        "key section title description kind boolValue stringValue choices",
    );
    fields(
        ContextMenuItem::default(),
        "actionId label accelerator iconGlyph isEnabled isChecked isSeparator children",
    );
    fields(
        InstalledExtensionInfo::default(),
        "extensionId name version description enabled unpackedDir defaultPopupPath iconPath hasBackground targetProfile",
    );
    fields(
        LocalProjectInfo::default(),
        "id folderPath folderHash virtualHost entryUrl displayName",
    );
    fields(
        PwaAppInfo::default(),
        "id name startUrl scope themeColor iconPath shortcutPath aumid",
    );
    fields(
        AdblockSummary::default(),
        "enabled totalBlockedCount ruleCount currentSiteAllowlisted",
    );
    fields(
        AdblockCheckResult::default(),
        "blocked matchedRule redirectAsset",
    );
    fields(
        CosmeticFilterResult::default(),
        "hideSelectors injectedScript",
    );
    let candidate: wedged_pwa::PwaManifestCandidate = decode(candidate());
    assert!(
        candidate
            .icon_png_bytes
            .as_ref()
            .unwrap()
            .starts_with(b"\x89PNG")
    );
    fields(
        candidate,
        "name startUrl scope themeColor iconUrl iconPngBytes",
    );
    use OmniBarSuggestionKind::*;
    use SettingItemKind::*;
    use TabMemoryTier::*;
    assert_eq!(json!([Active, Suspended, Disposed]), json!([0, 1, 2]));
    assert_eq!(
        json!([
            NavigateUrl,
            WebSearch,
            OpenTab,
            History,
            Bookmark,
            Command,
            LocalProject
        ]),
        json!([0, 1, 2, 3, 4, 5, 6])
    );
    assert_eq!(
        json!([Section, Toggle, Choice, Text, Action]),
        json!([0, 1, 2, 3, 4])
    );
}

fn path(p: &Path) -> String {
    p.to_str().unwrap().into()
}

fn candidate() -> Vec<u8> {
    json!({"name":"测试", "startUrl":"https://example.org/app/", "scope":"/app/",
        "themeColor":"#112233", "iconUrl":null,
        "iconPngBytes":"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="})
    .to_string()
    .into_bytes()
}

#[cfg(feature = "direct-dist")]
fn synthetic_crx(file: &Path) {
    // CRX3 signed_header_data containing a synthetic 16-byte crx_id.
    let mut header = b"\x82\xf1\x04\x12\x0a\x10".to_vec();
    header.extend([0x0f; 16]);
    let mut crx = b"Cr24\x03\0\0\0".to_vec();
    crx.extend((header.len() as u32).to_le_bytes());
    crx.extend(header);
    let mut zip = ZipWriter::new(Cursor::new(Vec::new()));
    zip.start_file("manifest.json", SimpleFileOptions::default())
        .unwrap();
    zip.write_all(br#"{"manifest_version":3,"name":"Demo","version":"1"}"#)
        .unwrap();
    crx.extend(zip.finish().unwrap().into_inner());
    fs::write(file, crx).unwrap();
}

#[test]
fn persists_tabs_snapshots_search_and_sync_clock() {
    let tmp = tempfile::tempdir().unwrap();
    let db = path(&tmp.path().join("profile.db"));
    assert!(WedgedEngine::open(db.clone(), Some("invalid".into())).is_err());
    let node = new_id();
    let engine = WedgedEngine::open(db.clone(), Some(node.clone())).unwrap();
    let space: BrowserViewModel = decode(
        engine
            .create_space("开发".into(), "⭐".into(), "#123456".into())
            .unwrap(),
    );
    assert_eq!(space.spaces.len(), 2);
    let tab: TabNodeSnapshot = decode(
        engine
            .open_tab("https://example.org".into(), None, None, true, false)
            .unwrap(),
    );
    assert_eq!(tab.space_id, space.active_space_id);
    assert_eq!(
        engine.get_tab_history_snapshot(tab.id.clone()).unwrap(),
        b"null"
    );
    let snapshot = json!({"currentIndex":0,"entries":[{"url":tab.url,"title":"中文"}],"scrollX":1.5,"scrollY":23.75});
    engine
        .save_tab_history_snapshot(tab.id.clone(), snapshot.to_string().into_bytes())
        .unwrap();
    let settings: Vec<SettingDescriptor> = decode(engine.get_settings().unwrap());
    assert!(
        settings
            .iter()
            .any(|s| s.key == "adblock.enabled" && s.bool_value)
    );
    let menu: Vec<ContextMenuItem> = decode(engine.get_tab_context_menu(tab.id.clone()).unwrap());
    assert!(menu.iter().any(|item| !item.children.is_empty()));
    let suggestions: Vec<OmniBarSuggestion> =
        decode(engine.query_omni_bar("example".into(), 10).unwrap());
    assert!(
        suggestions
            .iter()
            .any(|s| s.tab_id.as_ref() == Some(&tab.id))
    );
    engine
        .open_tab("example.net".into(), None, None, true, false)
        .unwrap();
    assert!(engine.set_tab_memory_tier(tab.id.clone(), 3).is_err());
    for tier in [1, 2] {
        let changes: Vec<(String, TabMemoryTier)> =
            decode(engine.evaluate_memory_policy_tick(i64::MAX).unwrap());
        assert_eq!(json!(changes), json!([[tab.id, tier]]));
        engine.set_tab_memory_tier(tab.id.clone(), tier).unwrap();
    }
    let status: Value = serde_json::from_str(&engine.get_sync_status_json().unwrap()).unwrap();
    assert_eq!(status["deviceNodeId"], node);
    assert!(status["hlc"].as_str().unwrap().ends_with(&node));
    drop(engine);
    let engine = WedgedEngine::open(db, None).unwrap();
    let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
    assert_eq!(vm.device_node_id, node);
    assert!(vm.sync_pending_op_count > 0);
    assert_eq!(status["pendingOps"], vm.sync_pending_op_count);
    let restored: NavigationHistorySnapshot =
        decode(engine.get_tab_history_snapshot(tab.id).unwrap());
    assert_eq!(json!(restored), snapshot);
}

fn blocked(engine: &WedgedEngine, source: &str) -> bool {
    decode::<AdblockCheckResult>(
        engine
            .check_adblock_url(
                "https://doubleclick.net/ad.js".into(),
                source.into(),
                "script".into(),
            )
            .unwrap(),
    )
    .blocked
}

#[test]
fn filter_cache_restores_rules_and_reconciles_sqlite_preferences() {
    let tmp = tempfile::tempdir().unwrap();
    let db = path(&tmp.path().join("profile.db"));
    let cache = format!("{db}.adblock.bin");
    let source = "https://example.org/";
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let tab: TabNodeSnapshot = decode(
        engine
            .open_tab(source.into(), None, None, true, false)
            .unwrap(),
    );
    assert!(blocked(&engine, source));
    let cosmetic: CosmeticFilterResult =
        decode(engine.get_cosmetic_filters(source.into()).unwrap());
    assert!(cosmetic.hide_selectors.contains(&".ad-banner".into()));
    let vm: BrowserViewModel = decode(
        engine
            .record_blocked_request(tab.id, source.into())
            .unwrap(),
    );
    assert!(vm.adblock.rule_count > 0);
    assert_eq!(vm.adblock.total_blocked_count, 1);
    let vm: BrowserViewModel = decode(engine.toggle_site_allowlist("EXAMPLE.ORG".into()).unwrap());
    assert!(vm.adblock.current_site_allowlisted);
    assert!(!blocked(&engine, source));
    assert!(blocked(&engine, "https://other.org"));
    engine
        .update_setting("adblock.enabled".into(), "false".into())
        .unwrap();
    assert!(!blocked(&engine, "https://other.org"));
    drop(engine);
    let mut saved = AdblockEngine::deserialize(&fs::read(&cache).unwrap()).unwrap();
    assert!(!saved.enabled() && saved.is_site_allowlisted(source));
    saved.load_filter_list("||snapshot.example^");
    fs::write(&cache, saved.serialize()).unwrap();
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    engine.set_adblock_enabled(true).unwrap();
    let matched: AdblockCheckResult = decode(
        engine
            .check_adblock_url(
                "https://snapshot.example/ad".into(),
                "https://other.org".into(),
                "image".into(),
            )
            .unwrap(),
    );
    assert!(matched.blocked);
    drop(engine);
    fs::write(&cache, b"truncated").unwrap();
    let engine = WedgedEngine::open(db, None).unwrap();
    assert!(!blocked(&engine, source));
    engine.toggle_site_allowlist("example.org".into()).unwrap();
    assert!(blocked(&engine, source));
}

#[test]
fn installs_crx_local_origin_and_pwa_with_persistent_shortcut() {
    let tmp = tempfile::tempdir().unwrap();
    let root = tmp.path();
    let db = path(&root.join("profile.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    #[cfg(feature = "direct-dist")]
    let ext: InstalledExtensionInfo = {
        let source = root.join("demo.crx");
        synthetic_crx(&source);
        let ext: InstalledExtensionInfo = decode(
            engine
                .install_extension_package(path(&source), path(&root.join("extensions")))
                .unwrap(),
        );
        assert_eq!(ext.target_profile, "WinWebView2");
        assert_eq!(ext.extension_id, "ap".repeat(16));
        assert!(Path::new(&ext.unpacked_dir).join("manifest.json").exists());
        engine
            .set_extension_enabled(ext.extension_id.clone(), false)
            .unwrap();
        ext
    };
    #[cfg(not(feature = "direct-dist"))]
    {
        assert!(
            engine
                .set_extension_enabled("missing-ext".into(), false)
                .is_err()
        );
        assert!(engine.remove_extension("missing-ext".into()).is_err());
    }
    let project: LocalProjectInfo = decode(
        engine
            .register_local_project(path(root), "site #1.html".into())
            .unwrap(),
    );
    assert_eq!(
        project.entry_url,
        format!("https://{}/site%20%231.html", project.virtual_host)
    );
    assert!(
        engine
            .register_local_project(path(root), "../escape".into())
            .is_err()
    );
    let icons = path(&root.join("icons"));
    let pwa: PwaAppInfo = decode(
        engine
            .prepare_pwa_install(candidate(), icons.clone())
            .unwrap(),
    );
    assert!(fs::read(&pwa.icon_path).unwrap().starts_with(b"\0\0\x01\0"));
    assert!(pwa.icon_path.ends_with(".ico"));
    engine
        .update_pwa_shortcut_path(pwa.id.clone(), "app.lnk".into())
        .unwrap();
    let installed: PwaAppInfo = decode(engine.prepare_pwa_install(candidate(), icons).unwrap());
    assert_eq!(installed.id, pwa.id);
    assert_eq!(installed.shortcut_path.as_deref(), Some("app.lnk"));
    drop(engine);
    let engine = WedgedEngine::open(db, None).unwrap();
    let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
    assert_eq!(vm.local_projects, [project]);
    assert_eq!(vm.pwa_apps, [installed]);
    assert_eq!(
        decode::<Vec<PwaAppInfo>>(engine.list_pwa_apps().unwrap()),
        vm.pwa_apps
    );
    #[cfg(feature = "direct-dist")]
    {
        assert!(!vm.extensions[0].enabled);
        engine.remove_extension(ext.extension_id).unwrap();
        assert!(
            decode::<BrowserViewModel>(engine.get_view_model().unwrap())
                .extensions
                .is_empty()
        );
    }
}

#[cfg(feature = "direct-dist")]
#[test]
fn target_aware_install_registers_sanitized_packages() {
    let tmp = tempfile::tempdir().unwrap();
    let source = tmp.path().join("demo.crx");
    synthetic_crx(&source);
    for (key, profile) in [
        ("win_webview2", "WinWebView2"),
        ("android_isolated", "AndroidIsolated"),
        ("apple_wkext", "AppleWKExt"),
    ] {
        let engine = WedgedEngine::open(":memory:".into(), None).unwrap();
        let info: InstalledExtensionInfo = decode(
            engine
                .install_extension_package_for_target(
                    path(&source),
                    path(&tmp.path().join(key)),
                    key.into(),
                )
                .unwrap(),
        );
        assert_eq!(info.target_profile, profile);
        assert_eq!(
            Path::new(&info.unpacked_dir)
                .join("_wedged_wv2_shim_bg.js")
                .exists(),
            key == "win_webview2"
        );
        let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
        assert_eq!(vm.extensions, [info]);
        assert!(
            engine
                .install_extension_package_for_target(
                    path(&source),
                    path(tmp.path()),
                    "other".into()
                )
                .is_err()
        );
    }
}

#[test]
fn opaque_project_ids_restore_and_search_without_leaking_grants() {
    let dir = tempfile::tempdir().unwrap();
    let db = path(&dir.path().join("browser.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let identity = "content://provider/tree/primary%3ASites%2FNoSuchFolder";
    let register = |host: &str, entry: &str| {
        engine.register_local_project_with_identity(
            identity.into(),
            "Design".into(),
            entry.into(),
            host.into(),
        )
    };
    for bad in ["../a", "/a", "a//b", "C:/fake", "a\\..\\b", "./b", ""] {
        assert!(register("android_saf", bad).is_err());
    }
    assert!(register("unknown", "a").is_err());
    let mut projects = vec![];
    for host in ["android_saf", "apple_loopback"] {
        let original: LocalProjectInfo = decode(register(host, "index.html").unwrap());
        let project: LocalProjectInfo = decode(register(host, "src/A #1%?.html").unwrap());
        assert_eq!(project.id, original.id);
        assert!(project.folder_path.is_empty());
        let origin = if host == "android_saf" {
            assert_eq!(
                project.virtual_host,
                format!("{}.local.androidplatform.net", project.folder_hash)
            );
            format!("https://{}", project.virtual_host)
        } else {
            assert!(project.virtual_host.is_empty());
            format!("wedged-project://{}", project.id)
        };
        assert_eq!(
            project.entry_url,
            format!("{origin}/src/A%20%231%25%3F.html")
        );
        let tab: TabNodeSnapshot = decode(
            engine
                .open_tab(project.entry_url.clone(), None, None, true, false)
                .unwrap(),
        );
        assert_eq!(tab.url, project.entry_url);
        assert!(tab.is_local_project);
        assert_eq!(tab.local_origin, Some(origin));
        projects.push(project);
    }
    drop(engine);
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
    assert_eq!(vm.local_projects.len(), 2);
    let suggestions: Vec<OmniBarSuggestion> =
        decode(engine.query_omni_bar("Design".into(), 20).unwrap());
    for p in projects {
        assert!(vm.local_projects.contains(&p));
        assert!(suggestions.iter().any(
            |s| s.kind == OmniBarSuggestionKind::LocalProject && s.url_or_action == p.entry_url
        ));
    }
    let core = CoreRuntime::open(db).unwrap();
    let replica = CoreRuntime::in_memory().unwrap();
    for op in core.pending_ops(100).unwrap() {
        assert!(!json!(op).to_string().contains(identity));
        replica.apply_remote_op(op).unwrap();
    }
    assert_eq!(
        replica.get_view_model().unwrap().local_projects,
        vm.local_projects
    );
}

#[test]
fn platform_manifest_icons_and_uuid_reinstall() {
    let dir = tempfile::tempdir().unwrap();
    let engine = WedgedEngine::open(":memory:".into(), None).unwrap();
    let parsed = engine
        .parse_pwa_manifest(
            r#"{"name":"Demo","start_url":"./app/","icons":[{"src":"icon.png"}]}"#.into(),
            "https://EXAMPLE.org:443/".into(),
        )
        .unwrap();
    let manifest: Value = decode(parsed);
    assert_eq!(manifest["icons"][0]["src"], "https://example.org/icon.png");
    assert_eq!(manifest["startUrl"], "https://example.org/app/");
    assert!(
        engine
            .parse_pwa_manifest("[]".into(), "https://example.org".into())
            .is_err()
    );
    let install = |data, platform: &str| {
        engine.prepare_pwa_install_for_platform(data, path(dir.path()), platform.into())
    };
    let mut offline = manifest;
    offline["icons"][0]["src"] = json!(format!(
        "data:image/png;base64,{}",
        decode::<Value>(candidate())["iconPngBytes"]
            .as_str()
            .unwrap()
    ));
    let original: PwaAppInfo =
        decode(install(offline.to_string().into_bytes(), "windows").unwrap());
    assert_eq!(
        uuid::Uuid::parse_str(&original.id)
            .unwrap()
            .get_version_num(),
        7
    );
    assert_eq!(
        original.aumid,
        wedged_pwa::aumid(&wedged_pwa::pwa_id(&original.start_url).unwrap())
    );
    assert!(install(candidate(), "other").is_err());
    for platform in ["android", "ios", "macos"] {
        let mut input: Value = decode(candidate());
        input["startUrl"] = json!("https://EXAMPLE.ORG:443/x/../app/");
        let app: PwaAppInfo = decode(install(input.to_string().into_bytes(), platform).unwrap());
        assert_eq!(app.id, original.id);
        assert_eq!(app.aumid, format!("app.doubao.wedged.pwa.{}", app.id));
        let bytes = fs::read(&app.icon_path).unwrap();
        if platform == "macos" {
            assert!(app.icon_path.ends_with(".icns"));
            assert_eq!(&bytes[..4], b"icns");
            assert_eq!(
                u32::from_be_bytes(bytes[4..8].try_into().unwrap()) as usize,
                bytes.len()
            );
            let mut offset = 8;
            for size in [16, 32, 64, 128, 256, 512, 1024] {
                let len =
                    u32::from_be_bytes(bytes[offset + 4..offset + 8].try_into().unwrap()) as usize;
                check_png(&bytes[offset + 8..offset + len], size);
                offset += len;
            }
            assert_eq!(offset, bytes.len());
        } else {
            assert!(app.icon_path.ends_with(".png"));
            check_png(&bytes, if platform == "ios" { 1024 } else { 512 });
        }
    }
    assert_eq!(
        decode::<Vec<PwaAppInfo>>(engine.list_pwa_apps().unwrap()).len(),
        1
    );
}

fn check_png(bytes: &[u8], side: u32) {
    assert!(bytes.starts_with(b"\x89PNG\r\n\x1a\n"));
    assert_eq!(bytes[16..20], side.to_be_bytes());
    assert_eq!(bytes[20..24], side.to_be_bytes());
}

#[test]
fn native_checkpoints_stay_local_survive_restart_and_cascade_on_close() {
    let dir = tempfile::tempdir().unwrap();
    let db = path(&dir.path().join("tabs.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let tab: TabNodeSnapshot = decode(
        engine
            .open_tab("https://site.test".into(), None, None, true, false)
            .unwrap(),
    );
    let status = engine.get_sync_status_json().unwrap();
    let kinds = [
        "webkit_interaction_state",
        "viewport_snapshot",
        "android_webview_state",
    ];
    for kind in kinds {
        engine
            .save_tab_native_state(tab.id.clone(), kind.into(), vec![0, 255, 0, 4])
            .unwrap();
    }
    assert!(
        engine
            .save_tab_native_state(tab.id.clone(), kinds[2].into(), vec![0; 524289])
            .is_err()
    );
    engine
        .save_tab_native_state(tab.id.clone(), kinds[0].into(), vec![9])
        .unwrap();
    engine
        .delete_tab_native_state(tab.id.clone(), kinds[1].into())
        .unwrap();
    assert_eq!(engine.get_sync_status_json().unwrap(), status);
    assert!(engine.close_with_timeout_ms(500));
    assert!(engine.close_with_timeout_ms(0));
    assert!(engine.get_view_model().is_err());
    let sql = rusqlite::Connection::open(&db).unwrap();
    sql.busy_timeout(std::time::Duration::ZERO).unwrap();
    assert_eq!(
        sql.query_row("PRAGMA journal_mode=DELETE", [], |r| r.get::<_, String>(0))
            .unwrap(),
        "delete"
    );
    drop(sql);
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let read = |kind: &str| {
        engine
            .get_tab_native_state(tab.id.clone(), kind.into())
            .unwrap()
    };
    assert_eq!(read(kinds[0]), Some(vec![9]));
    assert_eq!(read(kinds[1]), None);
    assert_eq!(read(kinds[2]), Some(vec![0, 255, 0, 4]));
    engine.close_tab(tab.id.clone()).unwrap();
    assert_eq!(read(kinds[0]), None);
    assert!(
        engine
            .save_tab_native_state(tab.id.clone(), kinds[2].into(), vec![1])
            .is_err()
    );
    let sql = rusqlite::Connection::open(db).unwrap();
    assert_eq!(
        sql.query_row("SELECT count(*) FROM tab_native_state", [], |row| row
            .get::<_, i64>(0))
            .unwrap(),
        0
    );
}

#[test]
fn local_rules_and_site_policy_survive_disposable_cache_loss() {
    let dir = tempfile::tempdir().unwrap();
    let db = path(&dir.path().join("profile.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();
    let status = engine.get_sync_status_json().unwrap();
    engine
        .import_custom_filter_list("My list".into(), "||old.example^".into())
        .unwrap();
    engine
        .import_custom_filter_list("My list".into(), "||private.example^\n##.local-ad".into())
        .unwrap();
    assert_eq!(status, engine.get_sync_status_json().unwrap());
    engine.toggle_site_allowlist("EXAMPLE.ORG".into()).unwrap();
    let first = engine.export_safari_content_blocker_batches(10).unwrap();
    drop(engine);
    fs::remove_file(format!("{db}.adblock.bin")).unwrap();
    let engine = WedgedEngine::open(db, None).unwrap();
    let export = engine.export_safari_content_blocker_batches(10).unwrap();
    assert_eq!(first, export);
    let result: Value = decode(export);
    assert_eq!(result["allowlist"], json!(["example.org"]));
    assert!(result["batches"].to_string().contains("private"));
    let check = |host: &str, source: &str| {
        decode::<AdblockCheckResult>(
            engine
                .check_adblock_url(
                    format!("https://{host}/image"),
                    source.into(),
                    "image".into(),
                )
                .unwrap(),
        )
        .blocked
    };
    assert!(!check("old.example", "https://other.org"));
    assert!(!check("private.example", "https://example.org"));
    assert!(check("private.example", "https://sub.example.org"));
    engine.set_adblock_enabled(false).unwrap();
    let disabled: Value = decode(engine.export_safari_content_blocker_batches(10).unwrap());
    assert_eq!(disabled["enabled"], false);
    assert_eq!(disabled["batches"], json!([]));
}

#[test]
fn concurrent_callers_share_one_profile() {
    let node = new_id();
    let engine = WedgedEngine::open(":memory:".into(), Some(node.clone())).unwrap();
    let tab: TabNodeSnapshot = decode(
        engine
            .open_tab("example.org".into(), None, None, true, false)
            .unwrap(),
    );
    std::thread::scope(|s| {
        for _ in 0..8 {
            s.spawn(|| {
                assert!(blocked(&engine, &tab.url));
                engine
                    .record_blocked_request(tab.id.clone(), tab.url.clone())
                    .unwrap();
            });
        }
    });
    let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
    assert_eq!(vm.adblock.total_blocked_count, 8);
    assert_eq!(vm.device_node_id, node);
}

#[test]
fn direct_file_uris_roundtrip_across_omnibar_navigation_and_sqlite_restart() {
    let dir = tempfile::tempdir().unwrap();
    let db = path(&dir.path().join("local_files.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();

    let win_url = "file:///C:/Users/doubao/Desktop/demo.html";
    let mac_url = "file:///Users/doubao/Documents/report.html";
    let android_url = "file:///storage/emulated/0/Download/preview.html";
    let unc_url = "file://nas-server/public/index.html";

    for uri in [win_url, mac_url, android_url, unc_url] {
        let suggestions: Vec<OmniBarSuggestion> =
            decode(engine.query_omni_bar(uri.into(), 5).unwrap());
        assert_eq!(suggestions[0].kind, OmniBarSuggestionKind::NavigateUrl);
        assert_eq!(suggestions[0].url_or_action, uri);
    }

    let win_tab: TabNodeSnapshot = decode(
        engine
            .open_tab(win_url.into(), None, None, true, false)
            .unwrap(),
    );
    assert_eq!(win_tab.url, win_url);
    assert!(!win_tab.is_local_project);
    assert_eq!(win_tab.local_origin, None);

    let mac_tab: TabNodeSnapshot = decode(
        engine
            .open_tab(mac_url.into(), None, None, true, false)
            .unwrap(),
    );
    assert_eq!(mac_tab.url, mac_url);

    let _unc_tab: TabNodeSnapshot = decode(
        engine
            .open_tab(unc_url.into(), None, None, false, false)
            .unwrap(),
    );

    engine
        .update_tab_navigation(
            win_tab.id.clone(),
            android_url.into(),
            "Android Local File".into(),
            None,
            false,
            true,
            false,
            false,
        )
        .unwrap();

    // Empty string and about:blank must never overwrite a valid file:// tab URL.
    for blank in ["", "about:blank"] {
        let vm: BrowserViewModel = decode(
            engine
                .update_tab_navigation(
                    win_tab.id.clone(),
                    blank.into(),
                    blank.into(),
                    None,
                    false,
                    true,
                    false,
                    false,
                )
                .unwrap(),
        );
        let persisted = vm.spaces[0]
            .tree_tabs
            .iter()
            .find(|t| t.id == win_tab.id)
            .unwrap();
        assert_eq!(persisted.url, android_url);
        assert_eq!(persisted.title, "Android Local File");
    }

    for dangerous in [
        "javascript:alert(1)",
        "data:text/html,<script>alert(1)</script>",
    ] {
        assert!(
            engine
                .update_tab_navigation(
                    win_tab.id.clone(),
                    dangerous.into(),
                    "Spoof".into(),
                    None,
                    false,
                    false,
                    false,
                    false,
                )
                .is_err()
        );
    }

    let snapshot = json!({
        "currentIndex": 1,
        "entries": [
            {"url": win_url, "title": "Win Demo"},
            {"url": android_url, "title": "Android Local File"}
        ],
        "scrollX": 0.0,
        "scrollY": 128.5
    });
    engine
        .save_tab_history_snapshot(win_tab.id.clone(), snapshot.to_string().into_bytes())
        .unwrap();

    let cosmetic: CosmeticFilterResult =
        decode(engine.get_cosmetic_filters(win_url.into()).unwrap());
    assert!(cosmetic.hide_selectors.is_empty());
    assert!(cosmetic.injected_script.is_empty());

    let local_subresource: AdblockCheckResult = decode(
        engine
            .check_adblock_url(
                "file:///C:/Users/doubao/Desktop/doubleclick.js".into(),
                win_url.into(),
                "script".into(),
            )
            .unwrap(),
    );
    assert!(!local_subresource.blocked);
    assert!(blocked(&engine, win_url));

    assert!(engine.close_with_timeout_ms(500));

    let reopened = WedgedEngine::open(db, None).unwrap();
    let vm: BrowserViewModel = decode(reopened.get_view_model().unwrap());
    let urls: Vec<_> = vm.spaces[0]
        .tree_tabs
        .iter()
        .map(|t| t.url.as_str())
        .collect();
    assert_eq!(urls, [android_url, mac_url, unc_url]);

    let restored_snapshot: NavigationHistorySnapshot = decode(
        reopened
            .get_tab_history_snapshot(win_tab.id.clone())
            .unwrap(),
    );
    assert_eq!(json!(restored_snapshot), snapshot);

    let hits: Vec<OmniBarSuggestion> =
        decode(reopened.query_omni_bar("Android Local".into(), 10).unwrap());
    assert!(hits.iter().any(|s| {
        s.kind == OmniBarSuggestionKind::OpenTab
            && s.tab_id.as_deref() == Some(win_tab.id.as_str())
            && s.url_or_action == android_url
    }));
    assert!(
        hits.iter().any(|s| {
            s.kind == OmniBarSuggestionKind::History && s.url_or_action == android_url
        })
    );
}

#[test]
fn address_bar_settings_roundtrip_over_ffi_wire() {
    let dir = tempfile::tempdir().unwrap();
    let db = path(&dir.path().join("settings.db"));
    let engine = WedgedEngine::open(db.clone(), None).unwrap();

    let initial: Vec<SettingDescriptor> = decode(engine.get_settings().unwrap());
    let style = initial
        .iter()
        .find(|s| s.key == "address_bar.style")
        .unwrap();
    assert_eq!(style.kind, SettingItemKind::Choice);
    assert_eq!(style.string_value, "independent");
    assert_eq!(style.choices, ["independent", "integrated"]);

    let position = initial
        .iter()
        .find(|s| s.key == "address_bar.position")
        .unwrap();
    assert_eq!(position.kind, SettingItemKind::Choice);
    assert_eq!(position.string_value, "bottom");
    assert_eq!(position.choices, ["bottom", "top"]);

    assert!(
        engine
            .update_setting("address_bar.style".into(), "floating".into())
            .is_err()
    );
    assert!(
        engine
            .update_setting("address_bar.position".into(), "left".into())
            .is_err()
    );

    engine
        .update_setting("address_bar.style".into(), "integrated".into())
        .unwrap();
    engine
        .update_setting("address_bar.position".into(), "top".into())
        .unwrap();
    assert!(engine.close_with_timeout_ms(500));

    let reopened = WedgedEngine::open(db, None).unwrap();
    let persisted: Vec<SettingDescriptor> = decode(reopened.get_settings().unwrap());
    assert_eq!(
        persisted
            .iter()
            .find(|s| s.key == "address_bar.style")
            .unwrap()
            .string_value,
        "integrated"
    );
    assert_eq!(
        persisted
            .iter()
            .find(|s| s.key == "address_bar.position")
            .unwrap()
            .string_value,
        "top"
    );
}

#[test]
fn session_locale_settings_and_chrome_menus() {
    let engine = WedgedEngine::open(":memory:".into(), None).unwrap();
    let en: Value = decode(engine.get_ui_strings().unwrap());
    assert_eq!(en["locale"], "en");
    let before: Vec<SettingDescriptor> = decode(engine.get_settings().unwrap());
    let other: BrowserViewModel = decode(
        engine
            .create_space("Personal".into(), "W".into(), "#123456".into())
            .unwrap(),
    );
    assert_eq!(engine.set_locale("zh_Hans".into()).unwrap(), "zh-CN");
    let zh: Value = decode(engine.get_ui_strings().unwrap());
    assert_eq!(zh["strings"]["tab.new"], "新建标签页");
    let vm: BrowserViewModel = decode(engine.get_view_model().unwrap());
    assert_eq!(vm.spaces[0].name, "个人");
    assert_eq!(vm.spaces[1].name, "Personal");
    assert_eq!(vm.sync_pending_op_count, other.sync_pending_op_count);
    let tab: TabNodeSnapshot = decode(
        engine
            .open_tab("about:blank".into(), None, None, true, true)
            .unwrap(),
    );
    assert_eq!(tab.title, "新建标签页");
    let menu: Vec<ContextMenuItem> = decode(engine.get_tab_context_menu(tab.id).unwrap());
    assert_eq!(menu[0].action_id, "tab.pin");
    assert_eq!(menu[0].label, "取消固定标签页");
    assert_eq!(menu[3].children[0].label, "个人");
    let settings: Vec<SettingDescriptor> = decode(engine.get_settings().unwrap());
    assert_eq!(before.len(), settings.len());
    for (a, b) in before.iter().zip(&settings) {
        assert_eq!(a.key, b.key);
        assert_eq!(a.string_value, b.string_value);
        assert_eq!(a.choices, b.choices);
        assert_eq!(b.choices.len(), b.choice_labels.len());
        assert_ne!(a.section, b.section);
        assert_ne!(a.title, b.title);
        assert_ne!(a.description, b.description);
    }
    let skin = settings.iter().find(|s| s.key == ANDROID_SKIN).unwrap();
    assert_eq!(skin.platforms, ["android"]);
    assert_eq!(skin.choices, ["m3_expressive", "hyper_style"]);
    assert_eq!(skin.string_value, "m3_expressive");
    assert_eq!(skin.choice_labels[1], "Hyper 风格");
    let context = json!({"platform":"windows","wide":true,"liftedOpen":true,"directDist":true});
    let menus: Value = decode(
        engine
            .get_chrome_menus(context.to_string().into_bytes())
            .unwrap(),
    );
    assert_eq!(menus["moreMenu"][0]["children"], menus["pageMenu"]);
    assert_eq!(menus["moreMenu"][6]["label"], "打开侧边栏");
    assert_eq!(
        menus["pageMenu"][6]["visible"],
        cfg!(feature = "direct-dist")
    );
    assert_eq!(engine.set_locale("fr".into()).unwrap(), "en");
    assert_eq!(decode::<Value>(engine.get_ui_strings().unwrap()), en);
}

#[test]
fn android_skin_accepts_only_profile_ids() {
    let core = CoreRuntime::in_memory().unwrap();
    for id in [
        "hyper_style",
        "m3_expressive",
        "forest-1",
        "custom:night_v2",
        "custom:my.skin",
    ] {
        core.update_setting(ANDROID_SKIN, id).unwrap();
        assert_eq!(core.get_setting(ANDROID_SKIN).unwrap().as_deref(), Some(id));
    }
    for id in [
        "",
        " ",
        "custom:",
        "custom:..",
        "../x",
        "custom:a/b",
        r"custom:a\b",
        "a b",
        "https://site",
        "a:b",
        ".env",
        "custom:foo..bar",
    ] {
        assert!(core.update_setting(ANDROID_SKIN, id).is_err(), "{id}");
    }
    assert_eq!(
        core.get_setting(ANDROID_SKIN).unwrap().unwrap(),
        "custom:my.skin"
    );
}

#[test]
fn favicon_wire_roundtrip() {
    let engine = WedgedEngine::open(":memory:".into(), None).unwrap();
    let tmp = tempfile::tempdir().unwrap();
    let root = path(tmp.path());
    let page = "https://example.org/app".to_string();
    let cached = || {
        decode::<Value>(
            engine
                .get_cached_favicon(page.clone(), root.clone())
                .unwrap(),
        )
    };
    assert_eq!(cached()["ok"], false);
    let icon = format!(
        "data:image/png;base64,{}",
        decode::<Value>(candidate())["iconPngBytes"]
            .as_str()
            .unwrap()
    );
    let result: Value = decode(
        engine
            .resolve_site_favicon(
                page.clone(),
                json!([icon]).to_string().into_bytes(),
                root.clone(),
            )
            .unwrap(),
    );
    assert_eq!(result["ok"], true);
    assert_eq!(result["sourceUrl"], icon);
    assert_eq!(result["width"], 1);
    assert_eq!(result["height"], 1);
    assert_eq!(cached()["path"], result["path"]);
    let bytes = fs::read(result["path"].as_str().unwrap()).unwrap();
    let result: Value = decode(
        engine
            .cache_favicon_bytes(page, bytes, Some("/private.png".into()), root)
            .unwrap(),
    );
    assert_eq!(result["sourceUrl"], "/private.png");
    assert!(
        engine
            .get_cached_favicon("file:///test".into(), path(tmp.path()))
            .is_err()
    );
}
