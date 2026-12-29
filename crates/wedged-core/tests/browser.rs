use std::{sync::Arc, thread};
use wedged_core::{
    sync::{Entity, EntityType, OpKind, SyncOp},
    *,
};

fn open(id: &str, parent: Option<&str>, activate: bool) -> Action {
    Action::OpenTab {
        id: id.into(),
        url: "example.org".into(),
        space_id: None,
        parent_tab_id: parent.map(str::to_owned),
        activate,
        pinned: false,
    }
}

#[test]
fn project_sync_rejects_mismatched_hosts_and_encoded_separators() -> Result<()> {
    let source = CoreRuntime::in_memory()?;
    let replica = CoreRuntime::in_memory()?;
    for kind in ["android_saf", "apple_loopback"] {
        let project =
            source.register_local_project_with_identity("opaque", "Site", "index.html", kind)?;
        let op = source
            .pending_ops(100)?
            .into_iter()
            .find(|op| op.entity_id == project.id)
            .unwrap();
        for path in [
            "../other",
            "%2e%2e/other",
            "..%2Fother",
            "..%5cother",
            "name%00",
        ] {
            let mut invalid = project.clone();
            invalid.entry_url = invalid.entry_url.replace("index.html", path);
            let mut forged = op.clone();
            forged.payload = Some(Entity::LocalProject(invalid));
            assert!(replica.apply_remote_op(forged).is_err());
        }
        let mut invalid = project.clone();
        invalid.entry_url = "http://127.0.0.1:8888/session/".into();
        let mut forged = op.clone();
        forged.payload = Some(Entity::LocalProject(invalid));
        assert!(replica.apply_remote_op(forged).is_err());
        assert!(replica.apply_remote_op(op)?);
    }
    Ok(())
}

#[test]
fn native_state_does_not_replicate_and_remote_delete_clears_all_kinds() -> Result<()> {
    let a = CoreRuntime::in_memory()?;
    let b = CoreRuntime::in_memory()?;
    let id = a
        .open_tab("https://example.org/", None, None, true, false)?
        .id;
    let before = a.pending_ops(100)?;
    a.save_tab_native_state(&id, "viewport_snapshot", b"private")?;
    assert_eq!(before, a.pending_ops(100)?);
    for op in before {
        b.apply_remote_op(op)?;
    }
    assert_eq!(b.get_tab_native_state(&id, "viewport_snapshot")?, None);
    b.save_tab_native_state(&id, "viewport_snapshot", b"second device")?;
    b.save_tab_native_state(&id, "webkit_interaction_state", b"v1")?;
    a.close_tab(&id)?;
    for op in a.pending_ops(100)? {
        b.apply_remote_op(op)?;
    }
    for kind in ["webkit_interaction_state", "viewport_snapshot"] {
        assert_eq!(b.get_tab_native_state(&id, kind)?, None);
        assert!(b.save_tab_native_state(&id, kind, b"late").is_err());
    }
    Ok(())
}

#[test]
fn deterministic_replay_tree_and_cycle_rejection() {
    let mut a = Model::new("device");
    let mut b = a.clone();
    for action in [
        Action::CreateSpace {
            id: "s".into(),
            name: "One".into(),
            icon_glyph: "".into(),
            accent_hex: "#112233".into(),
        },
        open("a", None, true),
        open("b", Some("a"), true),
        open("c", Some("b"), false),
        open("d", None, false),
        Action::TogglePinTab("d".into()),
    ] {
        let e = Event {
            now_unix_ms: 5000,
            action,
        };
        assert_eq!(update(&mut a, e.clone()), update(&mut b, e));
        assert_eq!(a, b);
    }
    let vm = view(&a);
    let space = &vm.spaces[0];
    assert_eq!(
        space.tree_tabs.iter().map(|t| t.depth).collect::<Vec<_>>(),
        [0, 1, 2]
    );
    assert!(space.tree_tabs[1].is_active);
    assert_eq!(space.pinned_tabs[0].id, "d");
    for parent in ["a", "c", "d", "missing"] {
        let effects = update(
            &mut a,
            Event {
                now_unix_ms: 6000,
                action: Action::MoveTab {
                    tab_id: "a".into(),
                    target_space_id: "s".into(),
                    new_parent_tab_id: Some(parent.into()),
                    target_index: 0,
                },
            },
        );
        assert!(matches!(&effects[..], [Effect::Rejected(_)]));
        assert_eq!(a, b);
    }
    update(
        &mut a,
        Event {
            now_unix_ms: 7000,
            action: Action::CloseTab("b".into()),
        },
    );
    assert_eq!(
        view(&a).spaces[0].tree_tabs[1].parent_tab_id.as_deref(),
        Some("a")
    );
}

#[test]
fn move_subtree_and_menu_wire_format() -> Result<()> {
    let core = CoreRuntime::in_memory()?;
    let root = core.open_tab("example.org", None, None, true, false)?;
    let child = core.open_tab("example.org/docs", None, Some(&root.id), true, false)?;
    let other = core.create_space("Work", "W", "#ABCDEF")?.active_space_id;
    let target = core.open_tab("target.org", None, None, false, false)?;
    core.activate_tab(&child.id)?;
    let menu = core.get_tab_context_menu(&child.id)?;
    assert!(
        menu.iter()
            .any(|i| i.action_id == "tab.suspend" && !i.is_enabled)
    );
    assert!(
        menu.iter()
            .any(|i| i.children.iter().any(|c| c.action_id.ends_with(&other)))
    );
    let vm = core.move_tab(&root.id, &other, None, 0)?;
    assert_eq!(vm.active_space_id, other);
    assert!(vm.spaces[0].tree_tabs.is_empty());
    let tabs = &vm.spaces[1].tree_tabs;
    assert_eq!(tabs[1].id, child.id);
    assert_eq!(tabs[2].id, target.id);
    assert!(tabs[0].order_key < tabs[2].order_key);
    let json = serde_json::to_value(&vm)?;
    assert_eq!(json["spaces"][1]["treeTabs"][1]["memoryTier"], 0);
    assert_eq!(json["activeTabId"], child.id);
    assert_eq!(serde_json::from_value::<BrowserViewModel>(json)?, vm);
    let vm = core.toggle_pin_tab(&root.id)?;
    assert_eq!(vm.spaces[1].tree_tabs[0].depth, 0);
    assert!(core.get_tab_context_menu(&root.id)?[0].is_checked);
    let vm = core.delete_space(&other)?;
    assert_eq!(vm.spaces.len(), 1);
    assert!(vm.active_tab_id.is_none());
    assert!(core.delete_space(&vm.active_space_id).is_err());
    Ok(())
}

#[test]
fn ranked_search_and_index_maintenance() -> Result<()> {
    use OmniBarSuggestionKind::*;
    let core = CoreRuntime::in_memory()?;
    let tab = core.open_tab("example.org", None, None, true, false)?;
    core.update_tab_navigation(
        &tab.id,
        Navigation {
            url: tab.url.clone(),
            title: "Quasar browser".into(),
            ..Default::default()
        },
    )?;
    let bookmark = core.add_bookmark("Quasar", "https://docs.example.org")?;
    let project = core.register_local_project("C:\\dev\\Quasar", "abc123", "index.html")?;
    assert!(
        core.register_local_project("dir", "abc123", "https://outside.test/")
            .is_err()
    );
    let suggestions = core.query_omni_bar("quas", 10)?;
    assert_eq!(
        suggestions.iter().map(|s| s.kind).collect::<Vec<_>>(),
        [OpenTab, LocalProject, Bookmark, History, WebSearch]
    );
    assert_eq!(suggestions[0].tab_id.as_ref(), Some(&tab.id));
    assert_eq!(suggestions[1].url_or_action, project.entry_url);
    assert!(suggestions.windows(2).all(|s| s[0].score >= s[1].score));
    assert_eq!(core.query_omni_bar("example.org", 1)?[0].kind, NavigateUrl);
    assert_eq!(
        core.query_omni_bar("Example.ORG/path", 1)?[0].url_or_action,
        "https://example.org/path"
    );
    assert!(
        core.open_tab(&project.entry_url, None, None, false, false)?
            .is_local_project
    );
    core.update_setting(SEARCH, "https://search.test/?q={query}")?;
    assert_eq!(
        core.query_omni_bar("a & b", 10)?
            .last()
            .unwrap()
            .url_or_action,
        "https://search.test/?q=a%20%26%20b"
    );
    assert!(core.query_omni_bar("  ", 1)?.is_empty());
    assert!(core.query_omni_bar("quas", 0)?.is_empty());
    for q in ["\" OR * - (", "中文", "NEAR(:)", "???"] {
        core.query_omni_bar(q, 10)?;
    }
    core.dispatch(Action::RemoveBookmark(bookmark))?;
    core.update_tab_navigation(
        &tab.id,
        Navigation {
            url: "https://alt.test".into(),
            title: "Nebula".into(),
            ..Default::default()
        },
    )?;
    assert!(
        !core
            .query_omni_bar("quas", 10)?
            .iter()
            .any(|s| matches!(s.kind, OpenTab | Bookmark))
    );
    core.close_tab(&tab.id)?;
    assert_eq!(core.query_omni_bar("nebula", 1)?[0].kind, History);
    Ok(())
}

#[test]
fn memory_recommendations_are_discrete_and_protect_media_and_focus() -> Result<()> {
    use TabMemoryTier::*;
    let core = CoreRuntime::in_memory()?;
    core.update_setting(SUSPEND, "10")?;
    core.update_setting(DISPOSE, "30")?;
    assert!(core.update_setting(SUSPEND, "-1").is_err());
    let [active, idle, music, pinned] = std::array::from_fn(|_| new_id());
    for id in [&active, &idle, &music, &pinned] {
        core.dispatch_event(Event {
            now_unix_ms: 1000,
            action: open(id, None, id == &active),
        })?;
    }
    core.toggle_pin_tab(&pinned)?;
    core.update_tab_navigation(
        &music,
        Navigation {
            is_audible: true,
            url: "https://music.test/".into(),
            ..Default::default()
        },
    )?;
    assert!(core.set_tab_memory_tier(&music, Suspended).is_err());
    assert!(core.set_tab_memory_tier(&active, Suspended).is_err());
    assert!(core.evaluate_memory_policy_tick(-100)?.is_empty());
    let expected = vec![(idle.clone(), Suspended)];
    assert_eq!(core.evaluate_memory_policy_tick(11000)?, expected);
    assert_eq!(core.evaluate_memory_policy_tick(11000)?, expected);
    assert_eq!(core.evaluate_memory_policy_tick(21000)?.len(), 2);
    core.set_tab_memory_tier(&idle, Suspended)?;
    core.set_tab_memory_tier(&pinned, Suspended)?;
    assert!(core.evaluate_memory_policy_tick(30999)?.is_empty());
    assert_eq!(
        core.evaluate_memory_policy_tick(31000)?,
        [(idle.clone(), Disposed)]
    );
    core.set_tab_memory_tier(&idle, Disposed)?;
    assert_eq!(
        core.evaluate_memory_policy_tick(61000)?,
        [(pinned, Disposed)]
    );
    let vm = core.activate_tab(&idle)?;
    assert_eq!(
        vm.spaces[0]
            .tree_tabs
            .iter()
            .find(|t| t.is_active)
            .unwrap()
            .memory_tier,
        Active
    );
    Ok(())
}

#[test]
fn wal_reopen_backup_outbox_and_transaction_rollback() -> Result<()> {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("target")
        .join(format!("{}.db", new_id()));
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    let core = CoreRuntime::open(&path)?;
    let tab = core.open_tab("example.org", None, None, true, false)?;
    let snapshot = NavigationHistorySnapshot {
        current_index: 1,
        entries: vec![
            NavigationHistoryEntry {
                title: "A".into(),
                url: "https://example.org/a".into(),
            },
            NavigationHistoryEntry {
                title: "B".into(),
                url: "https://example.org/b".into(),
            },
        ],
        scroll_x: 1.75,
        scroll_y: 501.125,
    };
    core.save_tab_history_snapshot(&tab.id, snapshot.clone())?;
    assert!(
        core.save_tab_history_snapshot(
            &tab.id,
            NavigationHistorySnapshot {
                current_index: 2,
                ..snapshot.clone()
            }
        )
        .is_err()
    );
    core.update_setting("custom", "first")?;
    core.update_setting("custom", "second")?;
    core.dispatch(Action::RegisterExtension {
        id: new_id(),
        info: InstalledExtensionInfo {
            extension_id: "package".into(),
            ..Default::default()
        },
    })?;
    core.dispatch(Action::RegisterPwa(PwaAppInfo {
        id: new_id(),
        name: "App".into(),
        ..Default::default()
    }))?;
    let ops = core.pending_ops(100)?;
    for op in &ops {
        assert_eq!(
            uuid::Uuid::parse_str(&op.op_id).unwrap().get_version_num(),
            7
        );
        assert_eq!(
            uuid::Uuid::parse_str(&op.entity_id)
                .unwrap()
                .get_version_num(),
            7
        );
        assert_eq!(
            &serde_json::from_slice::<SyncOp>(&serde_json::to_vec(op)?)?,
            op
        );
    }
    let keys: Vec<_> = ops
        .iter()
        .filter(|op| op.entity_type == EntityType::Setting)
        .collect();
    assert_eq!(keys[0].entity_id, keys[1].entity_id);
    assert!(ops.windows(2).all(|p| p[0].hlc < p[1].hlc));
    assert!(core.acknowledge(&ops[0].op_id, 42)?);
    assert!(!core.acknowledge(&ops[0].op_id, 42)?);
    let before = core.get_view_model()?;
    assert_eq!(before.sync_pending_op_count as usize, ops.len() - 1);
    {
        let observer = rusqlite::Connection::open(&path)?;
        assert_eq!(
            observer.query_row("PRAGMA journal_mode", [], |r| r.get::<_, String>(0))?,
            "wal"
        );
        observer.execute_batch("CREATE TRIGGER fail_write BEFORE UPDATE ON tabs BEGIN SELECT RAISE(ABORT,'injected'); END;")?;
        // History and its posting are written before the failing tab update.
        assert!(
            core.update_tab_navigation(
                &tab.id,
                Navigation {
                    url: "https://rollback.test/".into(),
                    ..Default::default()
                }
            )
            .is_err()
        );
        assert_eq!(core.get_view_model()?, before);
        assert_eq!(core.pending_ops(100)?.len(), ops.len() - 1);
        assert_eq!(core.query_omni_bar("rollback", 10)?.len(), 1);
    }
    drop(core);
    let restored = CoreRuntime::open(&path)?;
    assert_eq!(restored.get_view_model()?, before);
    assert_eq!(restored.get_setting("custom")?.as_deref(), Some("second"));
    assert_eq!(restored.get_tab_history_snapshot(&tab.id)?, Some(snapshot));
    drop(restored);
    std::fs::remove_file(path).unwrap();
    Ok(())
}

fn tab_ops(core: &CoreRuntime, id: &str) -> Result<Vec<SyncOp>> {
    Ok(core
        .pending_ops(100)?
        .into_iter()
        .filter(|op| op.entity_type == EntityType::Tab && op.entity_id == id)
        .collect())
}

#[test]
fn out_of_order_tombstones_and_clock_receive() -> Result<()> {
    let source = CoreRuntime::in_memory()?;
    let tab = source.open_tab("zombie.test", None, None, false, false)?;
    source.toggle_pin_tab(&tab.id)?;
    source.close_tab(&tab.id)?;
    let ops = tab_ops(&source, &tab.id)?;
    assert_eq!(ops.len(), 3);
    assert_eq!(ops[2].op_kind, OpKind::Delete);
    let space = source.pending_ops(1)?.remove(0);
    for order in [[2, 0, 1], [0, 1, 2], [1, 2, 0], [1, 0, 2]] {
        let core = CoreRuntime::in_memory()?;
        core.apply_remote_op(space.clone())?;
        for i in order {
            core.apply_remote_op(ops[i].clone())?;
            assert!(!core.apply_remote_op(ops[i].clone())?);
        }
        let mut newer = ops[0].clone();
        newer.op_id = new_id();
        newer.hlc.physical_unix_ms += 86400000;
        assert!(!core.apply_remote_op(newer.clone())?);
        assert!(
            !core
                .query_omni_bar("zombie", 10)?
                .iter()
                .any(|s| s.kind == OmniBarSuggestionKind::OpenTab)
        );
        assert!(
            core.get_view_model()?
                .spaces
                .iter()
                .all(|s| s.tree_tabs.is_empty() && s.pinned_tabs.is_empty())
        );
        assert_eq!(core.pending_ops(100)?.len(), 2);
        core.update_setting("x", "1")?;
        assert!(core.pending_ops(100)?.last().unwrap().hlc > newer.hlc);
    }
    Ok(())
}

#[test]
fn late_parent_and_concurrent_moves_converge() -> Result<()> {
    let source = CoreRuntime::in_memory()?;
    let a = source.open_tab("a.test", None, None, false, false)?;
    let b = source.open_tab("b.test", None, None, false, false)?;
    let space = source.pending_ops(1)?.remove(0);
    let mut left = tab_ops(&source, &a.id)?.remove(0);
    let mut right = tab_ops(&source, &b.id)?.remove(0);
    let originals = [left.clone(), right.clone()];
    for (op, parent) in [(&mut left, &b.id), (&mut right, &a.id)] {
        op.op_id = new_id();
        op.hlc.physical_unix_ms += 50;
        let Some(Entity::Tab(tab)) = &mut op.payload else {
            panic!()
        };
        tab.parent_tab_id = Some(parent.clone());
        tab.order_key = "V".into();
    }
    let mut views = Vec::new();
    for order in [
        [&left, &right, &originals[0], &originals[1]],
        [&originals[1], &originals[0], &right, &left],
    ] {
        let core = CoreRuntime::in_memory()?;
        for op in order {
            core.apply_remote_op(op.clone())?;
        }
        assert!(core.apply_remote_op(space.clone())?);
        let tabs = core
            .get_view_model()?
            .spaces
            .into_iter()
            .find(|s| s.id == a.space_id)
            .unwrap()
            .tree_tabs;
        assert_eq!(tabs.len(), 2);
        assert_eq!((tabs[0].depth, tabs[1].depth), (0, 1));
        assert_eq!(tabs[1].parent_tab_id.as_ref(), Some(&tabs[0].id));
        views.push(tabs);
    }
    assert_eq!(views[0], views[1]);
    Ok(())
}

#[test]
fn concurrent_writers_share_one_serial_history() -> Result<()> {
    let core = Arc::new(CoreRuntime::in_memory()?);
    let workers: Vec<_> = (0..8)
        .map(|_| {
            let c = core.clone();
            thread::spawn(move || c.open_tab("thread.test", None, None, true, false))
        })
        .collect();
    for worker in workers {
        worker.join().unwrap()?;
    }
    let vm = core.get_view_model()?;
    let tabs = &vm.spaces[0].tree_tabs;
    assert_eq!(tabs.len(), 8);
    assert_eq!(tabs.iter().filter(|t| t.is_active).count(), 1);
    assert!(tabs.windows(2).all(|w| w[0].order_key < w[1].order_key));
    assert_eq!(
        core.pending_ops(100)?.len(),
        vm.sync_pending_op_count as usize
    );
    Ok(())
}

#[test]
fn equal_fractions_split_and_remote_close_wakes_fallback() -> Result<()> {
    let core = CoreRuntime::in_memory()?;
    let a = core.open_tab("first.test", None, None, false, false)?;
    let b = core.open_tab("second.test", None, None, false, false)?;
    let c = core.open_tab("third.test", None, None, true, false)?;
    let mut tie = tab_ops(&core, &b.id)?.remove(0);
    tie.op_id = new_id();
    tie.hlc.physical_unix_ms += 1000;
    let Some(Entity::Tab(tab)) = &mut tie.payload else {
        panic!()
    };
    tab.order_key = a.order_key;
    core.apply_remote_op(tie)?;
    let vm = core.move_tab(&c.id, &a.space_id, None, 1)?;
    let tabs = &vm.spaces[0].tree_tabs;
    assert_eq!(tabs[1].id, c.id);
    assert!(tabs.windows(2).all(|p| p[0].order_key < p[1].order_key));
    core.set_tab_memory_tier(&a.id, TabMemoryTier::Suspended)?;
    core.set_tab_memory_tier(&b.id, TabMemoryTier::Suspended)?;
    let mut delete = tab_ops(&core, &c.id)?.remove(0);
    delete.op_id = new_id();
    delete.op_kind = OpKind::Delete;
    delete.payload = None;
    assert!(core.apply_remote_op(delete)?);
    let vm = core.get_view_model()?;
    let fallback = vm.spaces[0].tree_tabs.iter().find(|t| t.is_active).unwrap();
    assert_eq!(fallback.memory_tier, TabMemoryTier::Active);
    let work = core.create_space("Work", "W", "#123456")?.active_space_id;
    let vm = core.move_space(&work, 0)?;
    assert_eq!(vm.spaces[0].id, work);
    assert!(vm.spaces[0].order_key < vm.spaces[1].order_key);
    Ok(())
}

#[test]
fn metadata_updates_keep_stable_ids() -> Result<()> {
    let core = CoreRuntime::in_memory()?;
    let tab = core.open_tab("example.org", None, None, true, false)?;
    assert!(
        core.toggle_site_allowlist("EXAMPLE.ORG")?
            .adblock
            .current_site_allowlisted
    );
    assert_eq!(
        core.record_blocked_request(&tab.id)?
            .adblock
            .total_blocked_count,
        1
    );
    assert!(!core.set_adblock_enabled(false)?.adblock.enabled);
    let first = core.register_local_project("site", "cafedead", "a.html")?;
    let second = core.register_local_project("site", "cafedead", "b.html")?;
    assert_eq!(first.id, second.id);
    assert!(
        core.register_local_project("other", "cafedead", "index.html")
            .is_err()
    );
    let id = new_id();
    core.register_pwa(PwaAppInfo {
        id: id.clone(),
        start_url: "https://app.test/".into(),
        ..Default::default()
    })?;
    core.update_pwa_shortcut_path(&id, "app.lnk")?;
    assert_eq!(
        core.list_pwa_apps()?[0].shortcut_path.as_deref(),
        Some("app.lnk")
    );
    core.register_extension(InstalledExtensionInfo {
        extension_id: "example".into(),
        ..Default::default()
    })?;
    assert!(core.set_extension_enabled("example", true)?.extensions[0].enabled);
    assert!(core.remove_extension("example")?.extensions.is_empty());
    let ops: Vec<_> = core
        .pending_ops(100)?
        .into_iter()
        .filter(|op| op.entity_type == EntityType::Extension)
        .collect();
    assert_eq!(ops.len(), 3);
    assert!(ops.iter().all(|op| op.entity_id == ops[0].entity_id));
    assert_eq!(ops[2].op_kind, OpKind::Delete);
    Ok(())
}

#[test]
fn local_file_uris_navigate_persist_sync_and_reject_unsafe_schemes() -> Result<()> {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("target")
        .join(format!("{}.db", new_id()));
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    let core = CoreRuntime::open(&path)?;

    let valid_files = [
        (
            "file:///C:/Users/doubao/Desktop/index.html",
            "file:///C:/Users/doubao/Desktop/index.html",
        ),
        (
            "file://C:/Users/doubao/app.html?mode=dev#root",
            "file:///C:/Users/doubao/app.html?mode=dev#root",
        ),
        (
            "file:///Users/doubao/Documents/spec.html",
            "file:///Users/doubao/Documents/spec.html",
        ),
        (
            "file:///storage/emulated/0/Download/offline.html",
            "file:///storage/emulated/0/Download/offline.html",
        ),
        (
            "file://localhost/Users/doubao/notes.html",
            "file:///Users/doubao/notes.html",
        ),
        (
            "file://fileserver/share/team/handbook.html",
            "file://fileserver/share/team/handbook.html",
        ),
    ];

    for (raw, canonical) in valid_files {
        let suggestions = core.query_omni_bar(raw, 5)?;
        assert_eq!(
            suggestions[0].kind,
            OmniBarSuggestionKind::NavigateUrl,
            "{raw}"
        );
        assert_eq!(suggestions[0].url_or_action, canonical, "{raw}");
        let tab = core.open_tab(raw, None, None, true, false)?;
        assert_eq!(tab.url, canonical);
        assert!(!tab.is_local_project);
        assert_eq!(tab.local_origin, None);
    }

    for malformed in [
        "file:",
        "file://",
        "file:///",
        "file://server",
        "file://server/",
        "file:///C:/bad%00.html",
        "javascript:alert(1)",
        "data:text/html,<script>alert(1)</script>",
    ] {
        let suggestions = core.query_omni_bar(malformed, 5)?;
        assert!(
            suggestions
                .iter()
                .all(|s| s.kind != OmniBarSuggestionKind::NavigateUrl),
            "unexpected NavigateUrl for {malformed}"
        );
    }

    let win_tab = core.open_tab(
        "file:///C:/Users/doubao/index.html",
        None,
        None,
        true,
        false,
    )?;
    core.update_tab_navigation(
        &win_tab.id,
        Navigation {
            url: "file:///Users/doubao/Sites/dashboard.html".into(),
            title: "Local Dashboard".into(),
            can_go_back: true,
            ..Default::default()
        },
    )?;

    // Blank or about:blank transient callbacks must never overwrite a valid tab URL/title.
    for blank in ["", "   ", "about:blank", "ABOUT:BLANK"] {
        let vm = core.update_tab_navigation(
            &win_tab.id,
            Navigation {
                url: blank.into(),
                title: blank.into(),
                is_loading: true,
                ..Default::default()
            },
        )?;
        let current = vm.spaces[0]
            .tree_tabs
            .iter()
            .find(|t| t.id == win_tab.id)
            .unwrap();
        assert_eq!(current.url, "file:///Users/doubao/Sites/dashboard.html");
        assert_eq!(current.title, "Local Dashboard");
        assert!(current.is_loading);
    }

    // Incomplete blank history snapshots must not overwrite a valid tab's recovery state.
    assert!(
        core.save_tab_history_snapshot(
            &win_tab.id,
            NavigationHistorySnapshot {
                current_index: 0,
                entries: vec![NavigationHistoryEntry {
                    url: "about:blank".into(),
                    title: String::new(),
                }],
                scroll_x: 0.0,
                scroll_y: 0.0,
            },
        )
        .is_err()
    );

    let snapshot = NavigationHistorySnapshot {
        current_index: 2,
        entries: vec![
            NavigationHistoryEntry {
                url: "about:blank".into(),
                title: String::new(),
            },
            NavigationHistoryEntry {
                url: "file:///C:/Users/doubao/index.html".into(),
                title: "Windows Entry".into(),
            },
            NavigationHistoryEntry {
                url: "file:///Users/doubao/Sites/dashboard.html".into(),
                title: "Local Dashboard".into(),
            },
        ],
        scroll_x: 12.5,
        scroll_y: 240.0,
    };
    core.save_tab_history_snapshot(&win_tab.id, snapshot.clone())?;
    core.add_bookmark("UNC Manual", "file://fileserver/share/manual.html")?;

    // Dangerous schemes must be rejected across navigation, bookmarks, snapshots, and remote sync.
    for dangerous in [
        "javascript:alert(1)",
        "JAVASCRIPT://%0aalert(1)",
        "data:text/html,<script>alert(1)</script>",
        "vbscript:msgbox(1)",
    ] {
        assert!(
            core.update_tab_navigation(
                &win_tab.id,
                Navigation {
                    url: dangerous.into(),
                    title: "Spoof".into(),
                    ..Default::default()
                },
            )
            .is_err(),
            "{dangerous}"
        );
        assert!(core.add_bookmark("Bad", dangerous).is_err(), "{dangerous}");
        assert!(
            core.save_tab_history_snapshot(
                &win_tab.id,
                NavigationHistorySnapshot {
                    current_index: 0,
                    entries: vec![NavigationHistoryEntry {
                        url: dangerous.into(),
                        title: "Bad".into(),
                    }],
                    scroll_x: 0.0,
                    scroll_y: 0.0,
                },
            )
            .is_err(),
            "{dangerous}"
        );
    }

    let before_restart = core.get_view_model()?;
    let ops = core.pending_ops(500)?;
    let replica = CoreRuntime::in_memory()?;
    let template_tab_op = ops
        .iter()
        .find(|op| op.entity_type == EntityType::Tab && op.entity_id == win_tab.id)
        .unwrap()
        .clone();
    for dangerous in [
        "javascript:alert(1)",
        "data:text/html,<script>alert(1)</script>",
    ] {
        let mut forged = template_tab_op.clone();
        forged.op_id = new_id();
        let Some(Entity::Tab(ref mut tab)) = forged.payload else {
            panic!()
        };
        tab.url = dangerous.into();
        assert!(replica.apply_remote_op(forged).is_err());
    }
    for op in ops {
        replica.apply_remote_op(op)?;
    }
    assert!(replica.get_view_model()?.spaces.iter().any(|s| {
        s.tree_tabs
            .iter()
            .any(|t| t.url == "file:///Users/doubao/Sites/dashboard.html")
    }));

    drop(core);
    let restored = CoreRuntime::open(&path)?;
    assert_eq!(restored.get_view_model()?, before_restart);
    assert_eq!(
        restored.get_tab_history_snapshot(&win_tab.id)?,
        Some(snapshot)
    );
    let hits = restored.query_omni_bar("Dashboard", 10)?;
    assert!(hits.iter().any(|s| {
        s.kind == OmniBarSuggestionKind::OpenTab
            && s.url_or_action == "file:///Users/doubao/Sites/dashboard.html"
    }));
    assert!(hits.iter().any(|s| {
        s.kind == OmniBarSuggestionKind::History
            && s.url_or_action == "file:///Users/doubao/Sites/dashboard.html"
    }));
    assert!(
        restored
            .query_omni_bar("UNC Manual", 10)?
            .iter()
            .any(|s| s.kind == OmniBarSuggestionKind::Bookmark
                && s.url_or_action == "file://fileserver/share/manual.html")
    );
    drop(restored);
    std::fs::remove_file(path).unwrap();
    Ok(())
}

#[test]
fn address_bar_preferences_validate_persist_and_sync() -> Result<()> {
    let mut model = Model::new("device");
    assert_eq!(model.setting(ADDRESS_BAR_STYLE), Some("independent"));
    assert_eq!(model.setting(ADDRESS_BAR_POSITION), Some("bottom"));

    let descriptors = schema::settings(&model);
    let style_desc = descriptors
        .iter()
        .find(|d| d.key == "address_bar.style")
        .expect("missing address_bar.style descriptor");
    assert_eq!(style_desc.section, "Address Bar");
    assert_eq!(style_desc.title, "Address bar style");
    assert!(!style_desc.description.is_empty());
    assert_eq!(style_desc.kind, SettingItemKind::Choice);
    assert!(!style_desc.bool_value);
    assert_eq!(style_desc.string_value, "independent");
    assert_eq!(style_desc.choices, ["independent", "integrated"]);

    let pos_desc = descriptors
        .iter()
        .find(|d| d.key == "address_bar.position")
        .expect("missing address_bar.position descriptor");
    assert_eq!(pos_desc.section, "Address Bar");
    assert_eq!(pos_desc.title, "Address bar position");
    assert!(!pos_desc.description.is_empty());
    assert_eq!(pos_desc.kind, SettingItemKind::Choice);
    assert!(!pos_desc.bool_value);
    assert_eq!(pos_desc.string_value, "bottom");
    assert_eq!(pos_desc.choices, ["bottom", "top"]);

    for (key, bad) in [
        (ADDRESS_BAR_STYLE, ""),
        (ADDRESS_BAR_STYLE, "separate"),
        (ADDRESS_BAR_STYLE, "merged"),
        (ADDRESS_BAR_STYLE, "Independent"),
        (ADDRESS_BAR_STYLE, " independent "),
        (ADDRESS_BAR_POSITION, ""),
        (ADDRESS_BAR_POSITION, "left"),
        (ADDRESS_BAR_POSITION, "right"),
        (ADDRESS_BAR_POSITION, "Top"),
        (ADDRESS_BAR_POSITION, " bottom "),
    ] {
        let before = model.clone();
        let effects = update(
            &mut model,
            Event {
                now_unix_ms: 1000,
                action: Action::UpdateSetting {
                    key: key.into(),
                    value: bad.into(),
                },
            },
        );
        assert_eq!(effects, [Effect::Rejected("invalid setting")]);
        assert_eq!(model, before);
    }

    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("target")
        .join(format!("{}.db", new_id()));
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    let core = CoreRuntime::open(&path)?;
    assert_eq!(
        core.get_setting("address_bar.style")?.as_deref(),
        Some("independent")
    );
    assert_eq!(
        core.get_setting("address_bar.position")?.as_deref(),
        Some("bottom")
    );

    assert!(
        core.update_setting("address_bar.style", "separate")
            .is_err()
    );
    assert!(
        core.update_setting("address_bar.position", "middle")
            .is_err()
    );

    for (style, pos) in [
        ("integrated", "bottom"),
        ("independent", "top"),
        ("integrated", "top"),
    ] {
        core.update_setting("address_bar.style", style)?;
        core.update_setting("address_bar.position", pos)?;
        assert_eq!(
            core.get_setting("address_bar.style")?.as_deref(),
            Some(style)
        );
        assert_eq!(
            core.get_setting("address_bar.position")?.as_deref(),
            Some(pos)
        );
    }

    let ops = core.pending_ops(100)?;
    let style_ops: Vec<_> = ops
        .iter()
        .filter(|op| {
            matches!(
                &op.payload,
                Some(Entity::Setting { key, .. }) if key == "address_bar.style"
            )
        })
        .collect();
    let pos_ops: Vec<_> = ops
        .iter()
        .filter(|op| {
            matches!(
                &op.payload,
                Some(Entity::Setting { key, .. }) if key == "address_bar.position"
            )
        })
        .collect();
    assert_eq!(style_ops.len(), 3);
    assert!(
        style_ops
            .iter()
            .all(|op| op.entity_id == style_ops[0].entity_id)
    );
    assert_eq!(pos_ops.len(), 3);
    assert!(
        pos_ops
            .iter()
            .all(|op| op.entity_id == pos_ops[0].entity_id)
    );

    let replica = CoreRuntime::in_memory()?;
    for (key, bad) in [
        ("address_bar.style", "separate"),
        ("address_bar.style", ""),
        ("address_bar.position", "left"),
        ("address_bar.position", "TOP"),
    ] {
        let mut forged = style_ops[0].clone();
        forged.op_id = new_id();
        forged.entity_id = new_id();
        forged.payload = Some(Entity::Setting {
            key: key.into(),
            value: bad.into(),
        });
        assert!(replica.apply_remote_op(forged).is_err());
    }
    assert_eq!(
        replica.get_setting("address_bar.style")?.as_deref(),
        Some("independent")
    );
    assert_eq!(
        replica.get_setting("address_bar.position")?.as_deref(),
        Some("bottom")
    );

    for op in ops {
        replica.apply_remote_op(op)?;
    }
    assert_eq!(
        replica.get_setting("address_bar.style")?.as_deref(),
        Some("integrated")
    );
    assert_eq!(
        replica.get_setting("address_bar.position")?.as_deref(),
        Some("top")
    );

    drop(core);
    let reopened = CoreRuntime::open(&path)?;
    assert_eq!(
        reopened.get_setting("address_bar.style")?.as_deref(),
        Some("integrated")
    );
    assert_eq!(
        reopened.get_setting("address_bar.position")?.as_deref(),
        Some("top")
    );
    let restored_settings = reopened.get_settings()?;
    assert_eq!(
        restored_settings
            .iter()
            .find(|s| s.key == "address_bar.style")
            .unwrap()
            .string_value,
        "integrated"
    );
    assert_eq!(
        restored_settings
            .iter()
            .find(|s| s.key == "address_bar.position")
            .unwrap()
            .string_value,
        "top"
    );
    drop(reopened);
    std::fs::remove_file(path).unwrap();
    Ok(())
}
