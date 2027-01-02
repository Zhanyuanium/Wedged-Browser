> [!WARNING]
> **ARCHIVED HISTORICAL MVP CONTRACT — SUPERSEDED BY CONSTITUTION [`00`](../00-index.md)–[`07`](../07-interaction-and-visual-design.md)**
> This document is retained strictly as an archive of the initial parallel-worktree MVP split. It has been **superseded by the active Constitution ([`00-index.md`](../00-index.md) through [`07-interaction-and-visual-design.md`](../07-interaction-and-visual-design.md)) and [`verification/preflight-checklist.md`](../verification/preflight-checklist.md)**. **Do NOT implement retired clauses** from this file—such as banning direct `file://` navigation or shipping `Authorize Local Project Folder` / parent-folder grant banners (see [`05-devtools-local-files-and-pwa.md`](../05-devtools-local-files-and-pwa.md) §2).

# Android MVP Parallel Worktree Ownership & Interface Contract

**Frozen for Android 17+** · Internal contract for the Android counterpart of `v0.1.0-windows-mvp`. The [Windows contract](./windows-mvp-interface.md) sets the integration pattern. [00](../00-index.md), [01](../01-vision-and-platform-boundaries.md), [02](../02-architecture-and-sync-core.md), [03](../03-responsive-ux-and-motion.md), [04](../04-extensions-and-content-blocking.md), [05](../05-devtools-local-files-and-pwa.md) and [06](../06-packaging-assets-and-verification.md) remain binding. The paths and Kotlin interfaces below specify work to implement. Only the Rust exports in §3 are available today.

## 1. Build and distribution

- Use **Wedged** for the launcher, app label, About and all self-reference. Reserve Wedged Browser for the repository. Set namespace and `applicationId` to `app.doubao.wedged` in both flavors. Derive component identities under that prefix.
- Android 17 (API 37+) only. Set `minSdk = 37`, `targetSdk = 37` at baseline and `compileSdk >= targetSdk`. Zero pre-37 branches (including `Build.VERSION.SDK_INT < 37`), reflection fallbacks, XML Views, Fragments or legacy `onBackPressed`.
- Kotlin 2.3+ (K2), Jetpack Compose, Material 3 Expressive with `MotionScheme.expressive()`. Use only Android System WebView and the latest `androidx.webkit` with `ProfileStore`, `JavaScriptExecutionWorld` and `WebViewAssetLoader`. Pin the resolved version centrally. No bundled engine. Check independently updated provider capabilities with `WebViewFeature.isFeatureSupported` (`MULTI_PROFILE`, `SAVE_STATE`, `JS_INJECTION_IN_FRAME_AND_WORLD`, `COOKIE_INTERCEPT`). Report missing support and require a provider update for the affected capability. Never silently share profiles, weaken isolation or save an unbounded Bundle.
- Define one Gradle distribution dimension. **`directDist`** (`DIRECT_DIST`) is the default development and standalone APK release target with full capabilities, including one-tap third-party store CRX acquisition. **`storeCompliant`** (`STORE_COMPLIANT`) accepts only explicit local `.crx` / `.zip` imports via the SAF picker for extension installation.
- **`[STORE-GATE: ANDROID-PLAY]`** Put store discovery, scraping, fetch/install and any unrestricted storage grants exclusively in `src/directDist` and direct-only dependencies/features. Supply the picker implementation in `src/storeCompliant`. Exclude gated code, native symbols, endpoints, resources, permissions and intent routes at compile/link time. A runtime switch or hidden button fails the gate.

## 2. Strict file ownership boundaries (zero-conflict merge rules)

One Gradle project at `apps/android/`, one `:app` module. Package paths below are relative to `app/src/main/kotlin/app/doubao/wedged/`. Ownership follows the same package under `directDist`, `storeCompliant`, `test` and `androidTest`.

| Sole writer | Owned paths only | Responsibility |
| --- | --- | --- |
| A · Integration and core | Project root files, Gradle wrapper/catalog, `app/` build files, all manifests, `res/**`, shared assets, native packaging, root Kotlin entry points, `ffi/**`, `core/**` | Bootstrap, MainActivity, dependency wiring, generated bindings, codecs, shared interfaces, icons and final acceptance |
| B · WebView host | `webview/**` | Stable AndroidView host, profiles, process pool, navigation, native scroll source, snapshots, request dispatch and blocking |
| C · Responsive UI | `motion/**`, `ui/**` | Compose chrome, input arbitration, springs, sidebar/drawer, suggestions, settings and feature panels |
| D · Platform services | `extensions/**`, `devtools/**`, `localfiles/**`, `pwa/**` | Acquisition variants, extension runtime, inspector, SAF, shortcuts and `pwa/PwaStandaloneActivity.kt` |

For three worktrees combine B and D under one writer. A publishes the build skeleton and interfaces first. Other owners request shared changes through A and keep tests in their own packages. No feature worktree edits another package, manifests, Gradle files, generated output, shared Rust crates or source artwork. Rust changes require separate integration review.

### Frozen Kotlin boundaries

- A owns `core/Contracts.kt` and `core/Models.kt`. `CoreService` exposes immutable `StateFlow<BrowserViewModel>`, suspending commands/queries from §3 and a synchronous, worker-only request filter. Only `ffi/` imports UniFFI bindings. A injects implementations through `PlatformServices` at startup. UI consumes semantic models and dispatches IDs, never SQL, raw JSON or engine handles.
- B implements `WebViewHost` for slot acquisition/release, navigation, native scroll deltas and preview lookup by stable ID. It owns the sole WebView factory and request callback. C supplies layer transforms and receives same-frame deltas locally. Neither crosses UniFFI on a frame.
- D implements `ExtensionHost`, `DevToolsService`, `LocalProjectService` and `PwaService`. Services request leases from B and register scoped GET handlers and document scripts through the host. C presents service state and routes user actions through these interfaces. Bind callbacks to profile, owner ID and lease generation. Discard callbacks from a closed, recycled or superseded lease.

## 3. Rust and UniFFI mapping

Use [wedged-ffi](../../crates/wedged-ffi/src/lib.rs) (`libwedged_ffi.so`, workspace UniFFI 0.32.2) and matching generated Kotlin bindings. The names below are Rust symbols. The facade is synchronous and serializes profile work on its own thread. Load, open, call and release it off the UI thread. Final drop joins the worker. Serialize mutations and projection publication per profile, discard stale query results and surface `WedgedFfiError` without inventing a successful state.

The current wire format is UTF-8 JSON in `Vec<u8>` / `ByteArray` with camelCase records and numeric enums from [schema.rs](../../crates/wedged-core/src/schema.rs). Use generated Kotlin serializers without reflection. Preserve nullable fields and 64-bit values. The charter's `facet` transport remains a coordinated future migration. Do not decode today's bytes as a new binary schema.

| Direct reuse | Result and caller obligations |
| --- | --- |
| `wedged_core_version`, `WedgedEngine::open(db_path, device_node_id)` | Free function returns a string. Constructor returns an engine for an app-private DB. Pass null to reuse/generate the node ID or seed a canonical UUIDv7. |
| `get_view_model`, `create_space`, `switch_space`, `delete_space` | Return the full `BrowserViewModel` (VM). Render one Space → pinned grid → hierarchical tab tree in both layouts. |
| `open_tab(url, space_id?, parent_tab_id?, activate, pinned)` | Returns one `TabNodeSnapshot`. Refresh the VM after this and other record-only mutations. |
| `activate_tab`, `close_tab`, `toggle_pin_tab`, `move_tab`, `update_tab_navigation` | VM. Move by target Space, optional parent and index. Publish validated URL, title, optional favicon, loading, back/forward and audible flags together. |
| `evaluate_memory_policy_tick(now_unix_ms)`, `set_tab_memory_tier` | Recommendations as `[tabId, tier]` pairs. Acknowledgment returns VM. Active = 0, Suspended = 1, Disposed = 2. |
| `save_tab_history_snapshot`, `get_tab_history_snapshot` | Save returns unit. Read returns JSON null or `NavigationHistorySnapshot` with `currentIndex`, `entries[{url,title}]`, `scrollX`, `scrollY`. |
| `query_omni_bar`, `get_settings`, `get_tab_context_menu`, `update_setting` | Ranked suggestions, descriptors, semantic action trees and VM respectively. Preserve Rust ordering, checked/enabled flags and action IDs. |
| `check_adblock_url`, `get_cosmetic_filters` | `AdblockCheckResult` and `CosmeticFilterResult`. Use the profile's compiled filter cache. |
| `record_blocked_request`, `toggle_site_allowlist`, `set_adblock_enabled` | VM. Account once per block against the originating tab ID. The page URL argument currently does not select the counter. |
| `set_extension_enabled`, `remove_extension`, `list_pwa_apps` | First two return VM. Last returns registered `PwaAppInfo` records. |
| `get_sync_status_json` | JSON **String**. This exposes status only. |

Rust Edition 2024 owns the pure reducer, semantic commands, FTS5 ranking and SQLite WAL persistence. Keep layout, materials, spring parameters and platform I/O out of reducers. Preserve UUIDv7/ULID keys (no auto-increment), HLC physical/logical/node stamps, fractional sibling ordering and move-tree/LWW convergence. Commit each projection and idempotent E2EE-ready `sync_oplog` delta atomically. Use `deleted_at_hlc` tombstones until acknowledged compaction. Never maintain a second Kotlin tab database.

### Required adaptations before feature sign-off

These are proposals for the integration owner. Preserve existing Windows signatures and behavior.

1. **Extension target.** `install_extension_package(source_path, extensions_root_dir)` returns `InstalledExtensionInfo` but hardcodes `WinWebView2`. Add a target-aware entry point using the existing `TargetProfile::AndroidIsolated` and the same registration path. The [sanitizer](../../crates/wedged-extensions/src/sanitize.rs) already writes `_wedged_android.json`. Complete the background module wrapper and userscript metadata required by §6.
2. **SAF project identity.** `register_local_project(folder_path, entry_relative_path)` returns `LocalProjectInfo` after filesystem canonicalization and constructs `.local.wedged.invalid`. Add registration by opaque folder identity, display name and relative entry. Support the Android host in project projection, local-tab detection and sync validation. Keep the actual tree URI and grant device-local. Never pass a `content://` URI as a filesystem path.
3. **PWA assets.** `prepare_pwa_install(candidate, icons_root_dir)` accepts JSON candidate bytes and returns a registered `PwaAppInfo` with a stable UUIDv7 for the same start URL, but produces Windows ICO/AUMID artifacts. Expose Rust manifest parsing and Android PNG synthesis with the same registration semantics. `update_pwa_shortcut_path` returns VM for a filesystem path. Keep Android pin state in the launcher and query by shortcut ID. Do not fabricate a path.

No additional Rust API is needed for native view leases, bitmap caching, gestures, CDP transport or launcher calls.

## 4. Process pool, persistence and lifecycle

1. Show the initial window immediately. Defer native loading, migrations, filter preparation and shortcut reconciliation. Respect launcher focus and yield on user switch. Bind `ProfileStore` and `WebViewCompat.setProfile` before navigation or script setup. Never recycle a view across profiles.
2. **One process-wide pool, three slots maximum.** Count every undestroyed WebView, including detached/suspended instances, PWA tasks, the single extension background host, popup and DevTools frontend. Favor the visible tab and immediate MRU neighbor. Additional neighbors use snapshots. Reserve a slot before construction. Reclaim the least recently used eligible view first. Never allocate a transient fourth view. If all are protected, defer the request or close a competing auxiliary panel with user-visible feedback.
3. Apply Rust idle recommendations and enforce the cap independently of idle timers. Protect active and audible tabs. Suspend per view with `onPause()` and explicit media quiescence. Never call process-wide `pauseTimers()` for one tab or assume full script suspension. Acknowledge only successful transitions. On eviction, capture a hardware bitmap, read `copyBackForwardList()` and scroll offsets, and call `WebViewCompat.saveState(view, bundle, maxSizeBytes, includeForwardState)` on the view thread. Budget at most 512 KiB per state and prune history. Keep aggregate Binder transactions strictly below 1 MiB. Never parcel the pool or bitmaps through Activity state.
4. Persist the thumbnail in private storage and the validated navigation snapshot via Rust off-thread. Keep bounded native state separate from Rust JSON. Detach, destroy and release references before reusing the slot. Acknowledge Disposed after durable backup and teardown. On focus, restore compatible native state before loading or fall back to the saved current URL and scroll position. Never replay form submissions. An empty URL, incomplete `about:blank`, invalid index or stale callback must never overwrite a valid URL or snapshot. Retain the last good checkpoint on failure.
5. Treat a shared renderer loss as affecting multiple tabs. Handle each `onRenderProcessGone`, invalidate affected leases, detach and destroy dead views, then rehydrate on demand. Checkpoint incrementally while alive. Backgrounding or destruction has **one total ≤500 ms budget** across all views and workers. Stop waiting at the deadline, release doomed surfaces and use the last durable checkpoint. No serial CDP waits, UI-thread joins, forced process exit or dependency on a final lifecycle callback.

## 5. Responsive chrome and 120 Hz motion

Use window width for the breakpoint. Keep a stable pooled `AndroidView` host across resize, rotation and fold changes. Re-anchor outer chrome without unmounting, recreating or resetting the WebView. Preserve playback, WebRTC, IME composition, focus and inspection. Wide mode has an edge-to-edge top canvas with no title bar and a collapsible left sidebar. The narrow drawer presents the identical tree.

### One address bar, four anchors

| State | Position and behavior |
| --- | --- |
| `WideDocked` | Rest in the sidebar above Spaces, pins and tree. Use the compact top-left trigger when collapsed. |
| `WideFocused` | Tap or Ctrl+L lifts the same bar to upper center as a floating full-width editor. Suggestions unfold below. |
| `NarrowCapsule` | Rest above the bottom gesture inset with clearance, translucent material and hardware `RenderEffect` backdrop blur. |
| `NarrowFocused` | Tap or Ctrl+L expands in place at the bottom or just above the IME. Fade flanking actions and show suggestions above. |

Maintain one editor, selection and query across anchors. Commit or dismiss springs back to the current resting anchor. Continuously retarget during resize with velocity intact. Reveal and flip suggestions with `graphicsLayer` translation, alpha and scale. No per-frame list height changes. Pulling up morphs the capsule itself 1:1 into the active row, interpolating bounds, corners and elevation while siblings, pins and Spaces unfold.

### Shared tab and Space physics

- Sample subpixel deltas in a **stationary root**. Keep touch/mouse drag, precision trackpad and discrete wheels separate. Bind movement 1:1 on the same frame. Keep pointer ownership and source hit-testing stable throughout drag and flight. Release, cancel and capture loss enter the same settle path.
- For tabs let `stride = viewportWidth + gap`, with positive progress toward Next. Place page and capsule centers at `viewportCenter + (i - progress) * stride` for `i ∈ {-1, 0, +1}`. Use three independent Prev / Current / Next capsules. Translate the live current WebView directly. Render fresh adjacent snapshots with aspect-preserving fill and top-left crop. Refresh after debounced scroll settle, viewport resize and immediately before detach. Never stretch a bitmap or replace the moving live page with a stale capture.
- Pan real adjacent Spaces continuously within the open list or Spaces strip. Exclude blank sidebar drag areas. Project release velocity in px/s into the Expressive critically or slightly underdamped spring, converting units by the track stride. Choose an available `flightTarget ∈ {-1, 0, +1}`. No threshold-triggered tween.
- On a same-direction repeat toward ±1, commit that pending step **locally on the same frame**, rebind the triplet and carry `progress - flightTarget` as the new offset. For example, progress 0.72 toward +1 becomes −0.28 around the new center. On re-grab toward zero or reversal, cancel the solver at its exact visual position and continue there without a jump. Invalidate stale settle callbacks.
- Keep the entire 8.33 ms frame loop native. No FFI, SQLite or blocking capture in input, scroll or spring callbacks. At final settle emit one discrete commit for the resulting ID (`activate_tab` or `switch_space`) off the frame path. Suppress no-ops. Reconcile the returned VM without snapping back to an intermediate selection.

### Scroll and gesture arbitration

`NestedScrollWebView` implements `NestedScrollingChild3` and feeds Compose's `NestedScrollConnection` synchronously. Use one deduplicated consumed scroll signal, clamp to `[0, maxScrollY]`, reject rubber-band overscroll, require about 12 dp of reversed travel to change direction and drive a critically damped follower. Shrink and simplify the capsule monotonically. No JS scroll bridge. Scroll and `WindowInsets.ime` animate overlay transforms only. Never vary WebView layout height per frame.

Start tab scrubs and drawer pulls only inside the physical pill. Reserve the bottom edge for Home/Recents and at least 24 dp on each side (or larger system gesture insets) for predictive Back. Use `OnBackInvokedCallback` with predictive animation integration. Commit dismissal/history only on invocation and restore on cancellation. Leave central horizontal input to the DOM, including carousels, tables and code blocks.

## 6. Content blocking and isolated extensions

**The first branch in every `shouldInterceptRequest` is unconditional.**

```kotlin
if (request.method != "GET") return null
```

Chromium retains the body. This applies even to HEAD, POST, PUT, PATCH, DELETE, virtual hosts and extension traffic. Never filter, read, synthesize or replay these requests.

1. Route GETs for registered virtual HTTPS hosts to their scoped loaders. Reject unauthorized paths and misses locally. For ordinary network GETs check Rust `adblock-rust` on the interception worker with URL, source URL and resource type. Return an empty 403 or 204 only on a block, enqueue accounting and return `null` for allowed traffic except the explicit document case below. Never proxy general subresources through JNI.
2. Compile lists once and reuse serialized filter snapshots. Honor enablement and per-site allowlisting for both paths. Pre-register origin-scoped cosmetic CSS from `hideSelectors` and JS from `injectedScript` in a dedicated isolated world at document start. Invalidate registrations on policy, document or lease change.
3. Stage user-approved packages privately. Rust handles CRX3 `Cr24`/protobuf parsing, canonical 32-character a–p identity, ZIP traversal guards and Android sanitization. [CRX parsing](../../crates/wedged-extensions/src/crx.rs) reads identity metadata only. Never treat a claimed ID as proof of signature or authority to replace an installation.
4. System WebView has no native extension engine. For the curated MV3 subset, check matches, grants, frames and run timing. Use `WebViewCompat.getExecutionWorld` per extension and view, `addJavaScriptOnEvent` with `INJECTION_EVENT_DOCUMENT_START` for early scripts and world-scoped `addWebMessageListener`. Share DOM access while isolating JS globals. Validate origin, extension, frame and lease on messages. Revoke scripts and bridges on disable/removal.
5. Multiplex all background modules in **one** hidden minimal WebView while needed. Serve assets and the original popup in a leased popup WebView via `WebViewAssetLoader` at `https://<ext-id>.ext.wedged.local/`. Keep popup focus distinct from active tab identity. Use `WebSettingsCompat.setCookiesIncludedInShouldInterceptRequest(settings, true)` for cookie parity. Never expose ambient cookies to scripts or logs.
6. Target userscripts (95%+, `GM_*`, permission-scoped OkHttp `GM_xmlhttpRequest`, explicit `@inject-into` isolated/main selection without privileged page bridges), Dark Reader (90%+, dynamic styles, cross-origin stylesheets and popup) and Ruffle on standard GET pages. Exclude full uBlock Origin and wallets requiring verified `chrome-extension://` origins.
7. Only opt-in Ruffle main-frame GET HTML may use OkHttp to remove CSP headers and meta CSP for WASM. Disable both HTTP and SSL redirect following. Preserve raw redirect handling in Chromium. Android [WebResourceResponse](https://developer.android.com/reference/android/webkit/WebResourceResponse) forbids synthetic 3xx responses, so close the probe and return `null` on redirect. Never consume the redirect chain or substitute a final response under the original origin.

## 7. Platform services

### Native on-device DevTools

- Dock right/bottom on wide windows or use a draggable half/full bottom drawer on compact windows. Default `WebView.setWebContentsDebuggingEnabled(false)`. Enable only while expanded. Immediately disable and disconnect on collapse, close, background or failure. Coordinate this process-global switch across tasks.
- Connect in process using `LocalSocket` to `@webview_devtools_remote_<pid>` (abstract namespace, omit the printed `@` from the address). Use **`Host: localhost`** on `/json/version`, `/json` discovery and WebSocket Upgrade. Bind only the selected page target, excluding the frontend and extension hosts. No root, ADB forwarding or public TCP listener.
- Extract the exact Chromium `@<git-hash>` from version discovery. Fetch the matching `devtools-frontend` once per hash, cache privately and serve offline via `WebViewAssetLoader`. Bridge the trusted frontend to native CDP, including real V8 pause, stepping and profiling. Report unavailable targets or missing matching bundles explicitly.

### Local projects

- Promote **Authorize Local Project Folder** via SAF `ACTION_OPEN_DOCUMENT_TREE` and persist only granted access. For an external HTML file with missing relatives, offer a non-modal parent-folder grant and reload. Never use raw `file://`.
- Serve each folder at its own `https://<folder-hash>.local.androidplatform.net/` via a custom `WebViewAssetLoader.PathHandler`. Validate the encoded path, reject traversal and confine reads to the granted tree. On revocation, invalidate the map and request authorization again. Isolate localStorage and IndexedDB per origin.
- Resolve each path in **O(1)** using a pre-indexed relative-path → document ID map and `DocumentsContract.buildDocumentUriUsingTree`. Read via `ContentResolver`. Treat provider IDs as opaque. No `DocumentFile.findFile()` or directory scans per request. Serve `.js`/`.mjs` as `text/javascript`, `.wasm` as `application/wasm`. Read Range headers at the request boundary before path-only dispatch. Support 206 Partial Content with correct byte bounds for media seeking.

### Standalone PWAs and notifications

Resolve the Rust record by stable ID. Use `app.doubao.wedged.pwa.<id>` for shortcut identity and `ShortcutManagerCompat.requestPinShortcut` with a launcher-readable icon and explicit `PwaStandaloneActivity` intent. Set `FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASK` for a chromeless, independent Recents task. Android spells the second constant **`MULTIPLE_TASK`** (singular). Validate the ID on entry, launch the stored start URL and send out-of-scope navigation to the browser. Distinguish a requested pin from launcher confirmation. The OS adds the Wedged host badge. Badgeless WebAPK creation is unavailable.

Bridge foreground `window.Notification` to Android notifications with user permission while the page is alive. No offline background Web Push, `PushManager` relay or keepalive daemon.

## 8. Packaging and mandatory merge gates

Source all Android art from [assets/icons/dist/android](../../assets/icons/dist/android/). Use `default/` for the standard identity. The matching alternatives are `alt-dramatic/`, `alt-floating-classic/`, `alt-floating-luminous/` and `alt-glass/`. Keep resource names distinct when packaging variants.

| Source under the Android asset root | Required output |
| --- | --- |
| `<variant>/mipmap-<density>/ic_launcher.png` | Launcher raster set, 48/72/96/144/192 px |
| `<variant>/monochrome/drawable-<density>/ic_launcher_monochrome.png` | Themed adaptive layer, 108/162/216/324/432 px |
| `notification/drawable-<density>/ic_stat_wedged.png` | 24 dp notification glyph, 24/36/48/72/96 px |
| `<variant>/ic_launcher-playstore.png` | 512 × 512 store graphic |

Densities in order are mdpi, hdpi, xhdpi, xxhdpi and xxxhdpi. A assembles adaptive icon resources from the supplied art. Center foreground ink inside the 66 dp safe circle on a 108 dp canvas (approximately 64–68% design scale). Verify masking, monochrome tint and optical size on the launcher.

**Evidence required before merge.** Record build, flavor, physical Android 17+ device, provider version, refresh rate and input device. With one connected device, capture each relevant state and record each motion run in a fresh evidence directory.

```sh
android layout --full --output=layout.json
android screen capture --output=screen.png
adb shell screenrecord --time-limit 30 /sdcard/wedged-motion.mp4
adb pull /sdcard/wedged-motion.mp4 .
ffmpeg -i wedged-motion.mp4 -fps_mode passthrough frame-%06d.png
```

- [ ] Build and inspect both release flavors. Check merged manifests, permissions, DEX, native libraries, resources and strings for zero Play-gated leakage. Exercise direct acquisition and explicit SAF import on their respective builds.
- [ ] Launch from the real Launcher over another foreground app. Verify focus handoff and yield, icons, notification glyph, actual pinned shortcut, host badge, separate Recents task and relaunch after process death. CLI-only entry fails this gate.
- [ ] Inspect layout JSON, PNGs and **every recorded frame**. Verify 1:1 tab and Space tracking, equal page/capsule stride, continuous drawer morph, no flash, snap-back, jitter or lockup. Start deeply scrolled, pan away and back, and verify exact content position. Correlate with frame timing on a 120 Hz device. Recorded video alone cannot establish 8.33 ms delivery.
- [ ] On both touch and precision trackpad, perform ≥3 consecutive flicks 120–150 ms apart before settle, then re-grab and reverse after 80–120 ms. Repeat for tabs and Spaces. Verify every advance, zero-jump interruption, cancel/capture loss and immediate reuse.
- [ ] Continuously resize across the breakpoint while focused. Rotate and unfold during playback, editing and inspection. Verify suggestion side changes, IME, monotonic scroll shrink/expand, stable viewport height, predictive Back commit/cancel, Home and DOM swipes.
- [ ] Exceed three tabs with auxiliary surfaces and PWA tasks. Trace peak live views ≤3, LRU recovery, bounded saved state, renderer loss, empty/blank restore protection and total background/teardown ≤500 ms.
- [ ] Verify GET blocks, cosmetics, counters and allowlisting. Confirm login, PUT, POST and uploads arrive intact, redirects preserve origin, extension globals stay isolated and popup routing survives focus changes. Exercise the userscript, Dark Reader and Ruffle cases.
- [ ] Pause and step real JS on-device, reopen the matched frontend offline and verify debugging turns off on close. Test two SAF origins, ES modules, fetch, Workers, WASM, 206 seeking, traversal denial and revoked grants.

Missing evidence or a failed check blocks sign-off. Builds, unit tests and still images alone cannot certify motion.
