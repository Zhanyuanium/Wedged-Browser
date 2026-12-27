> **Language**: English | [简体中文](./zh-CN/05-devtools-local-files-and-pwa.md) · [Docs Index](./00-index.md)

# 05 · Embedded DevTools, Local Multi-File Projects & PWA

## 1. Cross-Platform Split-Pane Embedded DevTools

**Wedged** delivers built-in split-pane DevTools across all four platforms (docked right/bottom on wide viewports; draggable half/full bottom drawer on compact viewports):

| Platform | Protocol & Transport | Frontend Bundle | True V8/JSC Breakpoints | `[STORE-GATE]` Constraint |
| :--- | :--- | :--- | :--- | :--- |
| **Windows 11 26H2+** | Loopback CDP (`127.0.0.1:<ephemeral>`) | Zero-bloat built-in WebView2 Runtime | **Yes (100% Native)** | Fully store-safe |
| **macOS 27+** | Private `_WKInspector` / Chobitsu fallback | Native Safari Web Inspector / `devtools-frontend` | **Yes (`DIRECT_DIST`)** / No (`MAS`) | **`[STORE-GATE]`**: Strip `_WKInspector` for MAS |
| **Android 17+** | In-process `LocalSocket` self-connect CDP | Hash-matched offline `devtools-frontend` | **Yes (100% Native V8)** | Fully store-safe (dynamic toggle) |
| **iOS / iPadOS 27+** | `WKUserScript` + `WKScriptMessageHandler` IPC | Bundled `devtools-frontend` + Chobitsu | **No** (Mac Safari attach guided) | **`[STORE-GATE]`**: No `_WKInspector` SPI |

### 1.1 Windows (`Edge WebView2`) — Loopback CDP Split WebView
- **Hard Redline**: **NEVER** call `OpenDevToolsWindow()` and attempt Win32 `SetParent` reparenting into WinUI 3—cross-process Chromium Aura HWND nesting causes focus deadlocks, DPI tearing, and IME crashes.
- **Standard Architecture**: Pass `--remote-debugging-port=0` explicitly via `CoreWebView2EnvironmentOptions.AdditionalBrowserArguments` in code (never rely on environment variables). Read the assigned port from `UserDataFolder\DevToolsActivePort` and load `http://127.0.0.1:<port>/devtools/inspector.html?ws=127.0.0.1:<port>/devtools/page/<targetId>` inside a second split-pane `WebView2`. **NEVER** pass `--remote-allow-origins=*`.

### 1.2 macOS 27+ (`WKWebView`) — `[STORE-GATE]` Dual-Track Inspector
- **`[STORE-GATE]` `DIRECT_DIST` Track**: Under `#if DIRECT_DIST`, enable `WKPreferences` KVC `"developerExtrasEnabled"` and invoke WebKit's private `_WKInspector` (`attach` / `show`), defensively guarded by `responds(to:)`. Delivers 100% authentic, zero-bloat embedded Safari Web Inspector and passes Apple Developer ID Notarization cleanly.
- **`[STORE-GATE]` `STORE_COMPLIANT` (Mac App Store) Track**: Compile out all `_WKInspector` selectors and private KVC string literals to pass MAS static binary scanning; enable public `webView.isInspectable = true` and fall back to the iOS-shared Native-IPC Chobitsu pane.

### 1.3 Android 17+ (`System WebView`) — In-Process Self-Connect Native CDP
- **Verified Truth**: AOSP SELinux (`allow domain self:unix_stream_socket connectto`) and Chromium's `CanUserConnectToDevTools` (`peer_uid == getuid()`) **100% allow the host app process to connect via `LocalSocket` to its own abstract socket `webview_devtools_remote_<pid>`**, unlocking **100% authentic Chrome DevTools (including real V8 `Debugger.pause` breakpoints and flamegraphs)** on-device without Root or ADB.
- **Three Mandatory Engineering & Security Redlines**:
  1. **Dynamic Lifecycle Gating**: Keep `WebView.setWebContentsDebuggingEnabled(false)` by default. **Enable `true` strictly while the DevTools drawer is expanded, and immediately reset to `false` on collapse/close** to prevent persistent USB `adb` exposure.
  2. **Mandatory `Host: localhost` Handshake**: The local Kotlin socket bridge **must hardcode `Host: localhost`** on `/json` discovery and WebSocket `Upgrade` HTTP headers—otherwise Chromium's internal host check aborts with `HTTP 500`.
  3. **Hash-Matched Offline Frontend**: Read the WebView's exact `@<git-hash>` from `/json/version`, lazily download the matching `devtools-frontend` archive once, and persist it offline via `WebViewAssetLoader`.

### 1.4 iOS 27+ (`WKWebView`) — Native-IPC Enhanced Chobitsu
- **Standard Architecture**: Inject Chobitsu + a `PerformanceObserver('resource')` network waterfall collector via `WKUserScript(..., forMainFrameOnly: false)` bridged over `WKScriptMessageHandler` to a split-pane `devtools-frontend` (**100% immune to page CSP `connect-src` blocks and cross-origin `<iframe>` walls**), alongside `webView.isInspectable = true`.
- **Physical Boundary & `[STORE-GATE]`**: Single-threaded in-page JS instrumentation cannot support on-device `Debugger.pause` single-step breakpoints (Sources panel clearly guides attaching Mac Safari Web Inspector). **`[STORE-GATE]`**: Never invoke private iOS `_WKInspector` SPIs in `STORE_COMPLIANT` builds.

---

## 2. CORS-Free Local Multi-File HTML Project Loading

- **Core Redline**: **Raw `file://` loading for local web projects is strictly prohibited.** `file://` yields `Origin: null`, breaking ES Modules (`<script type="module">`), `fetch()`, Workers, and WASM streaming.
- **Folder-First Grant UX**: All platforms promote **"Authorize Local Project Folder"**. When a single `.html` file is opened externally and relative sub-resources fail to resolve, **Wedged** presents a non-modal banner for **one-tap parent folder authorization** and instant reload.

| Platform | Secure Origin (`isSecureContext === true`) | Underlying Zero-CORS Transport |
| :--- | :--- | :--- |
| **Windows** | `https://<folder-hash>.local.wedged.invalid/` | `CoreWebView2.SetVirtualHostNameToFolderMapping` |
| **Android** | `https://<folder-hash>.local.androidplatform.net/` | SAF `ACTION_OPEN_DOCUMENT_TREE` + custom `WebViewAssetLoader.PathHandler` |
| **macOS & iOS** | `http://127.0.0.1:<ephemeral-port>/<token>/` | Security-Scoped Bookmark + Apple `Network.framework` (`NWListener` on `127.0.0.1:0`) |

- **Critical Platform Implementation Redlines**:
  - **Origin Storage Isolation**: Every opened directory hashes to a distinct subdomain (Windows/Android) or binds an independent ephemeral port (macOS/iOS) so `localStorage` and `IndexedDB` never collide across local projects.
  - **Android SAF $O(1)$ Lookup Redline**: **NEVER** call `DocumentFile.findFile()` inside `PathHandler` (sequential Binder IPC stalls multi-module apps for seconds). Resolve paths in **$O(1)$** via `DocumentsContract.buildDocumentUriUsingTree` or an in-memory URI map, explicitly normalize `.js`/`.mjs` (`text/javascript`) and `.wasm` (`application/wasm`) MIME types, and serve HTTP `206 Partial Content` byte ranges for `<video>`/`<audio>` scrubbing.
  - **Apple Loopback Rationale**: W3C natively classifies `http://127.0.0.1` as a Secure Context while avoiding `WKURLSchemeHandler` bugs (dropped `POST` bodies, broken HTTP `206` media streaming). Prefix URLs with a random session token against local port scanning, and cleanly suspend/resume `NWListener` across iOS background transitions.

---

## 3. Cross-Platform PWA Installation & Notification Boundaries

All installed PWAs share the **`app.doubao.wedged.pwa.<id>`** identifier namespace with manifest parsing and icon synthesis handled in Rust:

- **Windows**: Generate multi-size `.ico` files and `.lnk` shortcuts (Desktop + Start Menu) launching via the registered App Execution Alias (`wedged.exe --pwa=<id>`) into a **100% frameless WinUI 3 window** (identical zero-titlebar + auto-revealing top-edge controls as the main browser). Explicitly assign window-level `AppUserModelID` (`app.doubao.wedged.pwa.<id>`) and `PKEY_AppUserModel_RelaunchCommand` for independent taskbar identity, grouping, and pinning.
- **Container Virtualization Escape Redline**: On sandboxed/packaged runtimes (Windows MSIX VFS, macOS App Sandbox, Android Scoped Storage), writes to standard user-data paths may be silently redirected inside private container caches invisible to the OS shell (causing blank `.ico` icons or missing Start Menu entries). Every external shell-consumed artifact (`.ico`, `.lnk`, `.app` launcher) **must write to a verified physical path readable outside the container** and be verified by launching from outside the app process.
- **Frameless Parity Rule**: Standalone desktop PWA windows must share the exact same edge-to-edge frameless chrome & auto-revealing top controls as the main browser—never regress to persistent top title bars.
- **macOS**: In `DIRECT_DIST`, emit a thin native launcher bundle at `~/Applications/<Name>.app` (`app.doubao.wedged.pwa.<id>`) and execute `/usr/bin/codesign --force --deep -s -` for local ad-hoc signing and Dock persistence. **`[STORE-GATE]`**: `STORE_COMPLIANT` MAS builds **must not** silently write to `~/Applications` or invoke `codesign`, degrading gracefully to user `NSSavePanel` export or an in-app Launchpad.
- **Android**: Call `ShortcutManagerCompat.requestPinShortcut` targeting `PwaStandaloneActivity` (`FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASKS` for independent Recents cards), honestly accepting the OS host badge on pinned icons (unbadged WebAPK minting is restricted to Google Play privileged browsers).
- **iOS**: Default UX provides an in-app chromeless Web App workspace plus `App Intents` / Shortcuts actions for guided one-tap Home Screen icon setup. **`[STORE-GATE: IOS-WEBCLIP]`**: Local HTTP `.mobileconfig` WebClip profile generators (clunky Settings password flow) must be stripped from `STORE_COMPLIANT` builds and reserved at most as an opt-in experimental path under `DIRECT_DIST`.
- **Unified Notification Rule**: Bridge foreground/active `window.Notification` calls on all four platforms to each OS's native notification center; offline background `PushManager` (requiring proprietary push relay servers) is explicitly not provided.
