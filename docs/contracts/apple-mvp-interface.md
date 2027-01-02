> [!WARNING]
> **ARCHIVED HISTORICAL MVP CONTRACT — SUPERSEDED BY CONSTITUTION [`00`](../00-index.md)–[`07`](../07-interaction-and-visual-design.md)**
> This document is retained strictly as an archive of the initial parallel-worktree MVP split. It has been **superseded by the active Constitution ([`00-index.md`](../00-index.md) through [`07-interaction-and-visual-design.md`](../07-interaction-and-visual-design.md)) and [`verification/preflight-checklist.md`](../verification/preflight-checklist.md)**. **Do NOT implement retired clauses** from this file—such as banning direct `file://` navigation, shipping `Authorize Local Project Folder` / parent-folder grant banners, or generating `.mobileconfig` WebClip profiles (see [`05-devtools-local-files-and-pwa.md`](../05-devtools-local-files-and-pwa.md) §2 & §3).

# Apple MVP Parallel Worktree Ownership & Interface Contract

**Frozen for macOS 27.0+ and iOS / iPadOS 27.0+.** This internal contract binds the shared Apple package, both native shells and the integration lead. The [index](../00-index.md), [platform boundaries](../01-vision-and-platform-boundaries.md), [core](../02-architecture-and-sync-core.md), [motion](../03-responsive-ux-and-motion.md), [extensions](../04-extensions-and-content-blocking.md), [platform services](../05-devtools-local-files-and-pwa.md) and [verification gates](../06-packaging-assets-and-verification.md) remain mandatory.

The ownership and build rules below specify the Apple implementation to deliver. The **existing exports** table describes the Rust ABI at `f61855d`. Only the integration lead may change that boundary on `main`.

## Strict File Ownership Boundaries (Zero-Conflict Merge Rules)

| Worktree / owner | Exclusive writes | Deliverable |
| --- | --- | --- |
| `feat/apple-contract` | `docs/contracts/apple-mvp-interface.md` only | This freeze |
| Apple shared core | `apps/apple/Packages/WedgedAppleCore/**` only | SwiftPM manifest, six modules below, package resources, fixtures and tests |
| macOS shell | `apps/apple/WedgedMac/**` only | AppKit host, windows, native input, extension presentation, Inspector, PWA launcher and Mac tests |
| iOS / iPadOS shell | `apps/apple/WedgediOS/**` only | UIKit host, scenes, touch, extension presentation, DevTools, PWA workspace, App Intents and mobile tests |
| Integration lead on `main` | Remaining Apple project files, `apps/apple/project.yml`, `apps/apple/Config/**`, build scripts, root ignore rules, canonical assets, Cargo manifests/lock and `crates/**` | Build graph, signing, Rust exports, binding generation, packaging and final OS-entry acceptance |

Use **XcodeGen**. Commit one `apps/apple/project.yml` with directory-based source membership, a local package reference and shared schemes `WedgedMac` and `WedgediOS`. Both produce `Wedged.app` in separate SDK output directories. Generate `Wedged.xcodeproj` locally. Never commit or hand-edit generated projects, DerivedData, bindings or binaries. Stage generated package inputs in ignored build paths before package resolution. Keep each platform's tests, entitlements, resources and direct-only sources under its own root. No cross-shell imports, shared file edits or duplicate bridge implementations. Request missing interfaces from their owner and use local test doubles until integrated.

### Frozen SwiftPM interfaces

| Module | Responsibility and handoff |
| --- | --- |
| `WedgedFFI` | Wrap the binary target for `WedgedFFI.xcframework` and matching UniFFI Swift bindings. Keep the C module name distinct from the Swift wrapper. Only `WedgedCoreBridge` calls generated APIs. |
| `WedgedCoreBridge` | Expose a `@MainActor @Observable` store of immutable, typed projections and async throwing commands keyed by stable IDs. Serialize synchronous engine work off the main actor. Supply shared WebExtension adapters and the public Chobitsu IPC bridge to both hosts. |
| `WedgedMotion` | Pure native 120 Hz gesture state, projected springs, scroll follower and tab/Space handoff. Input is stage delta, velocity, time and available neighbors. Output is visual progress, local rebinds and one settled selection. No Rust dependency. |
| `WedgedDesignSystem` | SwiftUI Liquid Glass chrome, one four-state address bar, suggestion presentation and shared semantic controls. Consume projections and motion, emit intents. Hosts supply anchors, safe areas and focus. |
| `WedgedLocalServer` | Resolve security-scoped bookmarks, own per-project loopback listeners and map stable project ID + relative path to a session URL. Hosts supply folder grants and lifecycle events. |
| `WedgedContentBlocking` | Consume Rust rule JSON and cosmetic results via the bridge, compile and attach WebKit lists and document-start scripts per profile. Report compilation errors and retain the last valid generation. |

Both shells own their persistent, main-actor `WKWebView` pools and implement platform effects. Pass IDs and immutable `Sendable` values across isolation boundaries. Keep WebKit objects, live gesture state and native handles out of Rust and off the bridge worker.

## Platform, Signing & Distribution

- Display **Wedged** in all UI and OS surfaces. Reserve “Wedged Browser” for the project. Both app targets use `app.doubao.wedged`, helpers use `app.doubao.wedged.<subcomponent>` and PWA identities use `app.doubao.wedged.pwa.<id>`.
- Set `MACOSX_DEPLOYMENT_TARGET = 27.0` and `IPHONEOS_DEPLOYMENT_TARGET = 27.0` throughout, including SwiftPM and native artifacts. Use Swift 6+ with complete Strict Concurrency, Observation and SwiftUI. No older-OS `#available` branches, compatibility shims, `ObservableObject`, `@Published`, Combine UI bindings or `WKProcessPool`. Use only system WebKit. Never bundle a browser engine.

### Local Debug signing

The integration lead must add `/apps/apple/Config/LocalSigning.xcconfig` to the root `.gitignore` and track **only the template** `apps/apple/Config/LocalSigning.xcconfig.example` for local overrides. Its contents are frozen below.

```xcconfig
DEVELOPMENT_TEAM = YOUR_TEAM_ID
// PRODUCT_BUNDLE_IDENTIFIER = com.example.yourname.wedged
```

For local device Debug, copy the template to `LocalSigning.xcconfig`. Sign in to Xcode with a free Apple ID ([Personal Team](https://developer.apple.com/help/account/basics/about-your-developer-account)), use automatic signing and supply the team ID. Override the bundle ID only if a unique development ID is needed. Keep Debug entitlements compatible with personal provisioning and rebuild when the profile expires.

In `Config/Debug.xcconfig`, set `CODE_SIGN_STYLE = Automatic`, inherit the canonical ID and place [`#include? "LocalSigning.xcconfig"`](https://developer.apple.com/documentation/xcode/adding-a-build-configuration-file-to-your-project) last. Do not shadow the override with inline target settings. Derive dependent Debug identifiers from the effective app ID. No personal credentials or IDs in source control. Release, store and CI builds must ignore local overrides and verify the canonical identity.

### Compile-time isolation

Set exactly one distribution flag in `SWIFT_ACTIVE_COMPILATION_CONDITIONS` for both schemes. Debug and Release default to **`DIRECT_DIST`** (full mainline, notarized Mac DMG or sideloaded/self-signed IPA). The Store configuration defines **`STORE_COMPLIANT`**. Fail on both or neither. Keep direct-only implementations in platform `DirectOnly/` directories under `#if DIRECT_DIST`. Exclude these files, dependencies, resources and entitlements from store builds. Keep shared SwiftPM code public-API-only. Select matching Rust features, generated bindings and XCFramework slices at build time. App target flags alone cannot strip prebuilt libraries.

| Gate | Direct build | Mandatory store behavior |
| --- | --- | --- |
| `[STORE-GATE: MAC-INSPECTOR]` | Guard `WKPreferences` KVC `developerExtrasEnabled` and `_WKInspector` attach/show with capability checks including `responds(to:)`. Support embedded and detached inspection. | Remove private selectors and KVC literals. Use `webView.isInspectable = true` and the shared injected pane. |
| `[STORE-GATE: MAC-SANDBOX]` | Write and ad-hoc sign standalone launchers in `~/Applications`. | Enable App Sandbox. No silent external writes, unrestricted filesystem access or signing subprocess. Offer in-app windows or explicit user-selected panel export. |
| `[STORE-GATE: IOS-SPI]` | Isolate any private WebKit scroll, fullscreen or inspection hooks. | Public `WKWebView` and `UIScrollView` APIs only. Strip all private hooks and `_WK*` selectors. |
| `[STORE-GATE: IOS-EXT]` | Allow arbitrary CRX, external URL and userscript installs including direct Chrome Web Store fetch. | Only user-imported local declarative rules or compliant bundled/curated flows. Remove arbitrary installers and feeds. |
| `[STORE-GATE: IOS-WEBCLIP]` | Optional experimental loopback `.mobileconfig` WebClip generation with explicit user installation. | Strip generator, profile routes and resources. Offer guided Shortcuts / URL-scheme setup. |

Both store targets prohibit unauthorized direct-install portals and unconfirmed script hot updates. Require user initiation and native permission sheets. Check source membership, link maps, entitlements, resources and **every shipped Mach-O** with `nm`, `otool` and `strings`. Any gated symbol, selector, literal or flow fails the build. Runtime hiding and dead stripping alone are insufficient.

## Rust Core & FFI Boundary

Rust Edition 2024 owns pure Crux-style transitions, storage, ranking, extension transforms and filters. Share the Space → pinned grid → hierarchical tab tree, settings, menu/command IDs, shortcuts, checked/enabled states and ranked FTS5 suggestions. Swift owns layout, color rendering, materials, springs and OS effects. No pixel DSL or platform I/O in reducers.

Persist locally in SQLite WAL + FTS5. Use UUIDv7 (charter also permits ULID), never `AUTOINCREMENT` user keys. Stamp mutations with HLC `(physical_unix_ms, logical_counter, device_node_id)`. Use fractional sibling indexing with Move-Tree CRDT / LWW semantics. Atomically commit projections and idempotent E2EE-ready `sync_oplog` deltas. Soft-delete with `deleted_at_hlc`, compact only past acknowledged watermarks. Never hard-delete syncable records or maintain a second Swift database of browser state.

### Existing exports

Use [`wedged-ffi/src/lib.rs`](../../crates/wedged-ffi/src/lib.rs) and UniFFI **0.32.2**. Names below are Rust names. The facade is **synchronous**, including `open`. Its worker serializes profile and thread-affine adblock work. Calls wait for replies and final drop joins the worker. Own one engine per open profile on a dedicated serial executor, including construction, decoding and final release. Publish ordered results on the main actor, discard stale query/navigation generations and reconcile failed optimistic changes from the core. Never block UI on SQLite or FFI.

Today `Vec<u8>` payloads are **UTF-8 JSON** with camelCase fields and numeric core enums. Decode statically typed models using the [schema](../../crates/wedged-core/src/schema.rs) and [interop fixtures](../../crates/wedged-ffi/tests/bridge.rs). Preserve nullability, integer widths and flat `WedgedFfiError` failures. `VM` below means `BrowserViewModel`. Refresh via `get_view_model` after mutations returning partial records. No reflection, guessed symbols or reinterpretation of JSON as `facet`.

| Existing export(s) | Result and Apple use |
| --- | --- |
| `wedged_core_version`, `WedgedEngine::open(db_path, device_node_id)` | Version string and engine respectively. Omit the node to reuse/generate it, or supply the matching canonical UUIDv7. |
| `get_view_model`, `create_space`, `switch_space`, `delete_space` | VM. Bind both layouts to the same ordered projection. |
| `open_tab(url, space_id?, parent_tab_id?, activate, pinned)` | One `TabNodeSnapshot`. |
| `activate_tab`, `close_tab`, `toggle_pin_tab`, `move_tab`, `update_tab_navigation` | VM. Move by destination Space, optional parent and sibling index. Send validated URL, title, optional favicon, loading, back/forward and audible flags together. |
| `evaluate_memory_policy_tick(now_unix_ms)`, `set_tab_memory_tier` | Array of `[tabId, tier]` recommendations, then VM on acknowledgement. |
| `save_tab_history_snapshot`, `get_tab_history_snapshot` | Save returns unit. Read returns JSON `null` or `NavigationHistorySnapshot` with `currentIndex`, `entries[{url,title}]`, `scrollX`, `scrollY`. |
| `query_omni_bar`, `get_settings`, `get_tab_context_menu`, `update_setting` | Arrays of `OmniBarSuggestion`, `SettingDescriptor`, `ContextMenuItem` respectively. Setting key/value strings in, VM out. |
| `get_cosmetic_filters`, `toggle_site_allowlist`, `set_adblock_enabled` | `CosmeticFilterResult` with `hideSelectors` and `injectedScript`. Both mutations return VM. |
| `check_adblock_url`, `record_blocked_request` | `AdblockCheckResult` for diagnostics only. Accounting returns VM by tab ID and ignores the page argument. Never infer a block or poll Rust per WebKit request. |
| `set_extension_enabled`, `remove_extension` | VM. Reconcile native contexts by extension ID. |
| `list_pwa_apps`, `update_pwa_shortcut_path` | `PwaAppInfo[]` and VM respectively. Record a verified artifact path by Rust record ID. |
| `get_sync_status_json` | JSON **String** with `deviceNodeId`, `pendingOps` and `hlc`. |
| `install_extension_package`, `register_local_project`, `prepare_pwa_install` | Return `InstalledExtensionInfo`, `LocalProjectInfo`, `PwaAppInfo` respectively. All three have Windows-specific behavior detailed below. |

### Required integration work on `main` (no implied exports)

Preserve Windows behavior and test each addition against Rust fixtures and generated Swift bindings. Do not ship a Swift substitute for a missing Rust capability.

| Gap | Required handoff |
| --- | --- |
| Packaging and track selection | The [crate](../../crates/wedged-ffi/Cargo.toml) emits `cdylib` and `rlib` only. Add static library output for the chosen XCFramework, module map, headers and matching bindings for macOS, iOS device and iOS Simulator. Build distinct direct/store artifacts, excluding prohibited installer entry points and code from the iOS store slice. |
| Model transport | Add versioned deterministic `facet` bytes for high-frequency projections, tab trees and completions per 02. Keep UniFFI for typed commands and capability callbacks. Test parity with current JSON before migration. |
| Network blocking | Export ordered Safari content-blocker JSON batches from the active `adblock-rust` lists, with revision, exact-host exceptions, enable state and unsupported-rule diagnostics. Preserve exception semantics across batches. Neither the binary engine cache nor a URL check is WebKit rule JSON. Expose local list ingestion for declarative imports. |
| Extension target | The facade hardcodes `TargetProfile::WinWebView2`. Expose the [existing Rust sanitizer](../../crates/wedged-extensions/src/sanitize.rs) with `AppleWKExt`, register the sanitized record and test that no WebView2 shim enters it. |
| Tab restoration | Add profile/tab-keyed save, read and invalidation of versioned opaque interaction bytes and viewport image bytes in Rust storage. The history JSON cannot carry them. Keep these device-local, outside sync. |
| Local projects | Registration synthesizes `https://<hash>.local.wedged.invalid/` and the reducer recognizes that origin only. Support stable project ID + encoded relative entry in navigation, restoration and search. Keep grants, ephemeral ports and tokens local. Never load the Windows host in WebKit. |
| PWA artifacts | Expose [Rust manifest parsing](../../crates/wedged-pwa/src/manifest.rs) and Apple icon synthesis/registration. Today a JSON candidate with optional base64 PNG produces Windows `.ico` and AUMID metadata. Return ICNS / PNG assets and a stable identity, preserving the UUIDv7 record on reinstall by normalized start URL. |
| Shutdown | Provide bounded cancellation/close semantics or a provably bounded worker drain. There is no close export. A Swift timeout cannot interrupt an in-progress Rust call or the `worker.join()` in `WedgedEngine::drop`. Test lock release under a stalled worker. |

## Native Viewport & Lifecycle Invariants

1. **Launch.** Show and activate the initial window or scene immediately. Defer engine initialization, migration, filter compilation and launcher repair until visible. Allow at most 500 ms for a launcher overlay handoff. Never force repeated activation or a floating window level.
2. **Own the surface.** Retain one host per live tab keyed by profile and tab ID in an AppKit `NSView` or UIKit `UIView` pool outside conditional SwiftUI trees. Use `WKWebsiteDataStore` default persistent, UUID-scoped persistent or `.nonPersistent()` for private browsing. Never persist private sessions. Resize, sidebar changes, rotation and breakpoint crossings must never unmount, recreate or reset the backing surface. Preserve scroll, video, IME focus, WebRTC and attached DevTools.
3. **Apply Rust policy.** `Active = 0` covers visible and hot MRU tabs. For `Suspended = 1`, quiesce timers and media as WebKit permits and trim resources. Recheck active/audible protections before acting. For `Disposed = 2`, persist navigation, [`interactionState`](https://developer.apple.com/documentation/webkit/wkwebview/interactionstate) and a current snapshot before eviction. Swift exposes the state as `Any?`. Validate its representation before storing opaque `Data`. On failure keep the tab recoverable and withhold the disposal acknowledgement. Remove handlers, observers and delegates, detach and release **all** strong references. Acknowledge each tier only after its transition succeeds.
4. **Restore.** Recreate an evicted view in its original data store, show its snapshot during hydration and restore valid interaction state or the last known good navigation. Reject stale callbacks and incomplete history. An empty URL or transient `about:blank` must **never overwrite a valid persisted URL**, including through `update_tab_navigation`.
5. **Close.** Checkpoint incrementally. Enforce **≤ 500 ms total** across all tabs and cleanup, including pending IPC and engine teardown. No serial per-tab waits. On timeout invalidate pending work and dispose native controllers immediately. Verify prompt Mac process exit on quit and immediate profile reopen without zombie locks. Checkpoint on mobile backgrounding without relying on a termination callback.

## Responsive Chrome & 120 Hz Motion

Choose layout by available window width, including narrow Mac windows and wide iPads. Apply native Liquid Glass `.glassEffect()` only to floating controls, overlays and drawers. Never wrap web content. Set `sizingOptions = []` on every Mac chrome/sidebar `NSHostingView` to avoid intrinsic-size feedback during divider drags.

- **Wide.** Edge-to-edge web canvas, no persistent title bar. Mac main and PWA windows are frameless with transient top-edge controls. The collapsible, edge-revealed left sidebar contains the address bar, Spaces, pinned grid and tree. Only the window island moves the Mac window ([07](../07-interaction-and-visual-design.md) §7.2); the sidebar has no drag region. Only list/strip gestures pan real neighboring Spaces side by side.
- **Narrow.** Float the pill above the bottom safe area with clearance. Start tab scrubs and upward drawer pulls strictly inside its physical shape. Reserve the bottom edge for system navigation and both 24 pt side insets for edge history gestures. Leave central page swipes to the DOM. Pull up 1:1 to morph the pill itself into the active row, interpolating width, height, radius and elevation while siblings, pins and Spaces unfold. Horizontal motion inside the open list/strip pages Spaces.
- **One address bar.** `WideDocked` sits in the sidebar. Click or Cmd+L moves it from that slot or the collapsed top-left trigger to `WideFocused`, full-width at upper center with ranked suggestions below. Resize continuously between that origin and `NarrowCapsule`. Tap or Cmd+L expands to `NarrowFocused` in place at the bottom or above the keyboard, hiding flanking icons and revealing suggestions above. Commit/dismiss returns to the current anchor. Preserve focus and spring velocity while retargeting. Flip/reveal suggestions by opacity, scale and translation only. No detached modal or per-frame layout height changes.

### Input and settling protocol

1. Read subpixel deltas in a **stationary root/stage coordinate space**. Track 1:1 in the same frame. Separate touch, mouse drag, precision trackpad and notched wheel input. Use `NSEvent.hasPreciseScrollingDeltas`, `NSEvent.phase` (began/changed/ended/cancelled) and `momentumPhase` on Mac. Use native UIKit pan translation and velocity on mobile. Never double-integrate momentum or synthesize trackpad input with wheel timers.
2. Translate the **live current WebView** and three independent Prev / Current / Next capsules at the identical center stride `viewportWidth + gap`. Center each capsule under its own page. The outgoing capsule exits completely. Refresh neighbor previews after debounced scroll settle and resize, and immediately before detach. Use top-left aligned aspect-fill cropping, never stretch or substitute a stale image for the active page.
3. Keep the drag source mounted and its hit-testing unchanged during tracking and flight. Route release, cancellation and capture loss through the same settle path. Project measured release velocity (px/s converted to the solver's units) into a critically damped or slightly underdamped spring. Choose an available `flightTarget ∈ {-1, 0, +1}`. No threshold-triggered tween or fixed duration.
4. For tabs **and** Spaces, catch a returning spring (target zero) or reverse at the exact displayed progress. On a same-direction re-grab toward ±1, **commit the pending step locally in that frame**, rebind Prev / Current / Next and carry `progress - flightTarget` in stride units before applying further input. Preserve visual continuity through repeated flicks.
5. **Zero FFI in the frame loop**, including scroll, resize and spring settlement. Budget 8.33 ms at 120 Hz and use actual frame timestamps. After final settle emit one discrete `CommitEvent` for a changed selection, mapped to `activate_tab` or `switch_space` by final ID. A cancelled return to the starting ID writes nothing. No per-frame or intermediate rebind calls.
6. Drive scroll shrink from one deduplicated native signal per active view. Observe `webView.scrollView` via `UIScrollViewDelegate` and `panGestureRecognizer` on iOS, and `enclosingScrollView` bounds notifications with event phases on Mac. Clamp to `[0, maxScrollY]` before computing deltas, ignore rubber-banding, require ~12 pt reversal hysteresis and use a critically damped follower. Shrink and simplify continuously via overlay transforms only. **Freeze WebView layout height** through scroll and keyboard animation. No async JS/JSON scroll bridge.

## Native Services

### Content blocking and extensions

- Compile EasyList / uBO sources once in Rust and cache the serialized engine. Compile exported batches asynchronously with [`WKContentRuleListStore`](https://developer.apple.com/documentation/webkit/wkcontentruleliststore), targeting roughly 150k rules/list or less. Attach the resulting `WKContentRuleList` objects to the profile's user content controllers. Swap complete generations, apply site allowlisting and global disable to both network and cosmetic paths immediately, and inject the matching cosmetic CSS/scriptlets via `WKUserScript`. Zero per-request IPC. Keep filtering independent of extension execution.
- Route CRX3 and ZIP through Rust. Validate `Cr24` and the Protobuf header, enforce Zip-Slip guards and derive the 32-character a–p ID from the public key SHA-256 prefix for keyed packages. Identity extraction alone does not authenticate a publisher. Require `AppleWKExt` output. Host `WKWebExtensionController` natively through shared Swift 6 adapters implementing `WKWebExtensionWindow`, `WKWebExtensionTab` and `WKWebExtensionControllerDelegate`. Exclude unsupported Chrome debugger and raw socket APIs.
- Enforce all five fixes from 04. Set MV2 background persistence to false, coerce split incognito to spanning and strip `chrome://` / `edge://` patterns. Convert offscreen-dependent MV3 workers to nonpersistent `_wv_bg.html` with a hidden iframe polyfill. Immediately prompt for a one-tap `<all_urls>` grant and respect denial. Retain `'wasm-unsafe-eval'` and provide ArrayBuffer fallback when streaming fails. Preserve the active content tab through `presentPopup` (popover on Mac/iPad, sheet on iPhone).

### DevTools, projects and installed web apps

- **DevTools.** Dock right/bottom when wide and use a draggable half/full drawer when compact. The direct Mac Inspector supports native breakpoints. For iOS/iPadOS and the Mac store pane, enable `webView.isInspectable = true`, inject Chobitsu and a resource `PerformanceObserver` via `WKUserScript(..., forMainFrameOnly: false)` and bridge frames to bundled `devtools-frontend` via `WKScriptMessageHandler`. Support nonblocking DOM, Console, Network waterfall and Storage inspection. No page WebSocket dependency. Never promise local JS pause/stepping on mobile. Guide Sources users to paired Mac Safari Web Inspector.
- **Local projects.** Offer “Authorize Local Project Folder”. If an externally opened HTML file lacks siblings, show a nonmodal one-tap parent grant banner and reload after authorization. Resolve and renew security-scoped bookmarks, balance access on close and request a new grant on revocation. Give each directory its own Network.framework `NWListener` bound strictly to `127.0.0.1:0`. Serve `http://127.0.0.1:<ephemeral-port>/<random-session-token>/`. Port separation isolates origins. Validate the token and reject decoded traversal and symlink escapes. Keep projects isolated on port reuse. Test secure context, ES modules, fetch, workers, WASM and HTTP 206 media ranges. No raw `file://` or `WKURLSchemeHandler` project loading. Suspend listeners on mobile backgrounding, restore and remap live URLs on foregrounding.
- **PWAs.** Rust parses manifests and synthesizes icons. Direct Mac builds create a thin `~/Applications/<Name>.app` launcher, sign it with `/usr/bin/codesign --force --deep -s - "<bundle-path>"` and route by PWA ID into a frameless window with the main window's top-edge controls. Verify the physical bundle is readable outside the container and survives Dock relaunch. On iOS/iPadOS provide a chromeless workspace plus App Intents / Shortcuts. Require user action for Home Screen placement. Never promise silent badgeless installation.
- **Notifications.** Bridge foreground `window.Notification` to native notifications with permission while the page is alive. No offline background Web Push, `PushManager` relay or helper daemon.

## Packaging & Merge Gates

### Canonical Apple assets

Consume the checked-in catalogs at their existing optical scales. Never apply a common padding pass or edit the masters from a shell worktree.

| Source | Packaging checks |
| --- | --- |
| [macOS](../../assets/icons/dist/macos/) | Use `default/AppIcon.appiconset`, `AppIcon.iconset` and `AppIcon.icns` from the same variant. `alt-floating-classic/` is the alternative. Preserve the 80–83% body on a 1024 px canvas, outer margin and shadow. Verify 16/32/128/256/512 pt at 1× and 2×. Use `menubar/WedgedMenuBar.imageset` or a matching monochrome variant, template 18 pt at 1×/2×/3×. |
| [iOS / iPadOS](../../assets/icons/dist/ios/) | Default `AppIcon.appiconset`. Alternatives use the `AppIcon-` prefix with Dramatic, FloatingClassic, FloatingLuminous or Glass. Verify each `Contents.json` maps universal full-bleed opaque RGB `any.png` and transparent monochrome `tinted.png`, both 1024×1024. Let the OS mask the icon. |

### Device and OS entry

Build and inspect both tracks on both platforms. Verify the Debug override with and without the local file and check Release/store identities independently. For the wireless **iPhone 12 on iOS 27.2**, enable Developer Mode, [pair and trust the Mac in Xcode](https://developer.apple.com/documentation/xcode/running-your-app-on-simulated-or-physical-devices) and confirm wireless connectivity. After staging the direct package inputs, run from `apps/apple/`. Set `DEVICE_UDID` to the paired phone's Xcode destination UDID from the device list.

```sh
xcodegen generate --spec project.yml
xcrun devicectl list devices
xcodebuild -project Wedged.xcodeproj -scheme WedgediOS -configuration Debug \
  -destination "platform=iOS,id=$DEVICE_UDID" -derivedDataPath "$PWD/DerivedData" \
  -allowProvisioningUpdates -allowProvisioningDeviceRegistration build
app="$PWD/DerivedData/Build/Products/Debug-iphoneos/Wedged.app"
xcrun devicectl device install app --device "$DEVICE_UDID" "$app"
bundle_id=$(plutil -extract CFBundleIdentifier raw -o - "$app/Info.plist")
xcrun devicectl device process launch --device "$DEVICE_UDID" "$bundle_id"
xcodebuild -project Wedged.xcodeproj -scheme WedgedMac -configuration Debug \
  -destination 'platform=macOS' -derivedDataPath "$PWD/DerivedData" build
```

CLI launch is a smoke test only. Cold-launch by tapping the installed Home Screen icon and **have a person double-click the built `Wedged.app` in Finder** with another regular app foregrounded. Repeat via Dock. Verify top-of-normal z-order, no attention flashing, immediate focus yield and bounded shutdown. Reopen immediately and check restored URLs. Launch the installed PWA externally via Finder/Dock or the mobile shortcut. Inspect the actual shell icons and verify routing outside the sandbox. Record build, OS, device, track and results.

### Frame-by-frame evidence required before merge

For every gesture, responsive or scroll change, retain recordings and inspect individual frames on the real Mac (ScreenCaptureKit) and physical iPhone for affected paths. Include iPad wide/compact coverage. Simulator video (`xcrun simctl io booted recordVideo`) may supplement device evidence. Log input intervals, capture cadence and frame references for all five checks. Tests, clean builds and stills cannot establish motion quality. Verify 120 Hz timing on capable hardware separately from functional phone acceptance.

1. Track pages, Spaces and chrome 1:1 through the full drag and settle. No snaps, white flashes or capsule rebound.
2. Swipe away and back on a long instrumented page at `scrollY >> 0`. Preserve the exact deep content and offset throughout.
3. Perform **≥ 3** consecutive flicks **120–150 ms apart**, faster than settlement, across both tabs and Spaces. Every step advances without stalls or dropped input.
4. Re-grab and reverse **80–120 ms** into flight on touch and precision trackpad. Verify continuous catch, cancellation and immediate next input.
5. Resize continuously across the breakpoint while editing, then scroll rapidly down/up. Verify focus, anchor and velocity continuity, monotonic shrink/expand per direction, stable viewport height and zero jitter.
