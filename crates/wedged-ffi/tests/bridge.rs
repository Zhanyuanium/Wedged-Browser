use serde::{Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    fs,
    io::{Cursor, Write},
    path::Path,
};
use wedged_adblock::{AdblockCheckResult, AdblockEngine, CosmeticFilterResult};
use wedged_core::*;
use wedged_ffi::WedgedEngine;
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
    assert!(!vm.extensions[0].enabled);
    engine.remove_extension(ext.extension_id).unwrap();
    assert!(
        decode::<BrowserViewModel>(engine.get_view_model().unwrap())
            .extensions
            .is_empty()
    );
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
