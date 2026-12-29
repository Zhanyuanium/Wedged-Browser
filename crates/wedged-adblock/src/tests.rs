use super::*;
const PAGE: &str = "https://news.example/article";
const AD: &str = "https://ad.doubleclick.net/ddm/trackimp/";

#[test]
fn safari_batches_repeat_exceptions_and_preserve_exact_hosts() {
    let mut engine = AdblockEngine::new();
    engine.import_custom_filter_list(
        "local",
        "||ads.example^$script,image\n@@||ads.example/allowed.js\nexample.org##+js(noop)",
    );
    engine.toggle_site_allowlist("NEWS.example.");
    let export = engine.export_safari_content_blocker_batches(7).unwrap();
    assert!(export.batches.len() > 1);
    assert!(export.diagnostics.unsupported_rules >= 1);
    assert_eq!(export.allowlist, ["news.example"]);
    assert_eq!(export.diagnostics.exceptions_per_batch, 3);
    let json = serde_json::to_value(&export).unwrap();
    for batch in json["batches"].as_array().unwrap() {
        let batch = batch.as_array().unwrap();
        assert!(batch.len() <= 7);
        let (head, tail) = batch.split_at(batch.len() - 3);
        assert!(!head.is_empty());
        assert!(
            head.iter()
                .all(|r| r["action"]["type"] != "ignore-previous-rules")
        );
        assert!(
            tail.iter()
                .all(|r| r["action"]["type"] == "ignore-previous-rules")
        );
        assert!(
            tail[0]["trigger"]["url-filter"]
                .as_str()
                .unwrap()
                .contains("allowed")
        );
        assert_eq!(
            tail[2]["trigger"]["if-domain"],
            serde_json::json!(["news.example"])
        );
    }
    assert_eq!(
        serde_json::to_vec(&export).unwrap(),
        serde_json::to_vec(&engine.export_safari_content_blocker_batches(7).unwrap()).unwrap()
    );
    assert!(engine.export_safari_content_blocker_batches(3).is_err());
    assert!(engine.export_safari_content_blocker_batches(0).is_err());
    engine.set_enabled(false);
    let off = engine.export_safari_content_blocker_batches(7).unwrap();
    assert!(!off.enabled && off.batches.is_empty());
    assert_ne!(off.revision, export.revision);
}

#[test]
fn trusted_scriptlet_survives_recompile_and_snapshot() {
    use adblock::resources::{MimeType, Resource, ResourceType};
    let mut engine = AdblockEngine::new();
    engine.use_resources(vec![Resource {
        name: "test.js".into(),
        aliases: vec![],
        kind: ResourceType::Mime(MimeType::ApplicationJavascript),
        content: "d2luZG93LndlZGdlZFRlc3Q9dHJ1ZTs=".into(), // window.wedgedTest=true;
        dependencies: vec![],
        permission: Default::default(),
    }]);
    engine.load_filter_list("news.example##+js(test)");
    let restored = AdblockEngine::deserialize(&engine.serialize()).unwrap();
    let script = restored.cosmetic_resources_for_url(PAGE).injected_script;
    assert!(script.contains("window.wedgedTest=true;"));
    assert!(script.contains("display:none!important"));
    assert!(
        !restored
            .cosmetic_resources_for_url("https://example.org")
            .injected_script
            .contains("wedgedTest")
    );
}

#[test]
fn blocks_real_networks_offline_and_passes_content() {
    let engine = AdblockEngine::new();
    for url in [
        AD,
        "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
        "https://www.google-analytics.com/analytics.js",
        "https://c.amazon-adsystem.com/aax2/apstag.js",
        "https://cdn.taboola.com/lib.js",
        "https://widgets.outbrain.com/outbrain.js",
    ] {
        let result = engine.check_network_urls(url, PAGE, "Script");
        assert!(result.blocked, "{url}");
        assert!(result.matched_rule.is_some());
    }
    for url in [
        "https://news.example/content.js",
        "https://doubleclick.net.example/foo",
        "file:///C:/Users/doubao/ads/doubleclick.js",
        "invalid",
    ] {
        assert_eq!(
            engine.check_network_urls(url, PAGE, "script"),
            Default::default()
        );
    }
    assert!(
        engine
            .check_network_urls(AD, "file:///Users/doubao/index.html", "script")
            .blocked
    );
    assert_eq!(
        engine.cosmetic_resources_for_url("file:///Users/doubao/index.html"),
        Default::default()
    );
}

#[test]
fn exact_source_host_and_global_switch_apply_to_both_planes() {
    let mut engine = AdblockEngine::new();
    assert!(engine.toggle_site_allowlist("News.Example."));
    assert!(engine.is_site_allowlisted(PAGE));
    assert!(!engine.check_network_urls(AD, PAGE, "image").blocked);
    assert!(
        engine
            .check_network_urls(AD, "https://other.example", "image")
            .blocked
    );
    assert_eq!(engine.cosmetic_resources_for_url(PAGE), Default::default());
    assert!(!engine.toggle_site_allowlist(PAGE));
    assert!(engine.check_network_urls(AD, PAGE, "image").blocked);
    engine.set_enabled(false);
    assert!(!engine.check_network_urls(AD, PAGE, "image").blocked);
    assert_eq!(engine.cosmetic_resources_for_url(PAGE), Default::default());
}

#[test]
fn snapshot_restores_rules_settings_and_allows_updates() {
    let mut engine = AdblockEngine::new();
    engine.load_filter_list("[Adblock Plus 2.0]\n||ads.example^$script\n##.custom");
    engine.toggle_site_allowlist("other.example");
    engine.set_enabled(false);
    let mut bytes = engine.serialize();
    let mut restored = AdblockEngine::deserialize(&bytes).unwrap();
    assert!(!restored.enabled());
    assert!(restored.is_site_allowlisted("other.example"));
    assert_eq!(engine.rule_count(), restored.rule_count());
    restored.set_enabled(true);
    let url = "https://ads.example/x";
    assert!(restored.check_network_urls(url, PAGE, "script").blocked);
    assert!(!restored.check_network_urls(url, PAGE, "image").blocked);
    assert!(
        restored
            .cosmetic_resources_for_url(PAGE)
            .hide_selectors
            .contains(&".custom".into())
    );
    restored.load_filter_list("@@||ads.example^$domain=news.example");
    assert!(!restored.check_network_urls(url, PAGE, "script").blocked);
    assert!(
        restored
            .check_network_urls(url, "https://test.example", "script")
            .blocked
    );
    bytes.pop();
    assert!(AdblockEngine::deserialize(&bytes).is_err());
    assert!(AdblockEngine::deserialize(b"WAB1").is_err());
}

#[test]
fn generic_and_site_specific_css_honor_exceptions() {
    let mut engine = AdblockEngine::new();
    engine
        .load_filter_file(concat!(env!("CARGO_MANIFEST_DIR"), "/src/defaults.txt"))
        .unwrap();
    engine.load_filter_list(
        "news.example##.promo\nnews.example#@#.ad-banner\n@@||plain.example^$generichide",
    );
    let result = engine.cosmetic_resources_for_url(PAGE);
    assert!(
        result
            .injected_script
            .contains(".promo{display:none!important}")
    );
    assert!(result.injected_script.contains("document.createElement"));
    assert!(!result.hide_selectors.contains(&".ad-banner".into()));
    assert!(
        engine
            .cosmetic_resources_for_url("https://example.org")
            .hide_selectors
            .contains(&".ad-banner".into())
    );
    assert!(
        !engine
            .cosmetic_resources_for_url("https://plain.example")
            .hide_selectors
            .contains(&".ad-banner".into())
    );
}
