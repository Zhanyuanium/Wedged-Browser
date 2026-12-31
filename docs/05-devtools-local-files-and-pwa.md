> **Language**: English | [简体中文](./zh-CN/05-devtools-local-files-and-pwa.md) · [Docs Index](./00-index.md)

# 05 · Embedded DevTools, Direct Local File Opening & PWA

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

## 2. First-Class Direct Local File Opening (User-First Flow)

- **First-Class Intuitive Capability**: Opening local files (`.html`, documents, images, media) is a primary user workflow that must work immediately without ceremony across three standard entry points:
  1. **OS File Manager "Open With"** and system file associations;
  2. **System Share Sheet / Share Target** (sharing any local file directly to **`Wedged`**);
  3. **Address Bar `file://` Navigation** for opening local HTML and local assets directly.
- **Direct-Open Execution & Zero Over-Engineering**:
  - **Desktop (`Windows` & `macOS DIRECT_DIST`)**: Runs **unsandboxed by default** and opens `file://` URLs directly with zero virtual-host detours or mandatory folder-authorization prompts (sandboxed `STORE_COMPLIANT` MAS builds open directly using the OS-supplied file grant).
  - **Mobile (`Android` & `iOS / iPadOS`)**: Opens files directly within each OS's native grant model (e.g., iOS security-scoped URLs via `loadFileURL`, Android `ACTION_VIEW` / `ACTION_SEND` URI or file grants). Where cross-directory relative references or `Origin: null` sub-resources are blocked by OS sandbox rules or `file://` CORS limits, **accept the platform boundary as-is**—never force complex folder virtual-project pickers or loopback servers onto basic file opening.
- **Optional Advanced Developer Mode (Local Project Mounting)**: Virtual secure-origin folder mounting (`SetVirtualHostNameToFolderMapping` on Windows, SAF `WebViewAssetLoader` with $O(1)$ `DocumentsContract` resolution on Android, or per-folder `127.0.0.1:0` `NWListener` loopback on Apple) is retained strictly as an **optional, explicitly invoked developer feature** (or pruned on demand) for multi-file ES-Module/Worker web apps, isolated per folder origin so storage never collides.

---

## 3. Cross-Platform PWA Installation & Notification Boundaries

All installed PWAs share the **`app.doubao.wedged.pwa.<id>`** identifier namespace with manifest parsing and icon synthesis handled in Rust:

- **Windows**: Generate multi-size `.ico` files and `.lnk` shortcuts (Desktop + Start Menu) launching via the registered App Execution Alias (`wedged.exe --pwa=<id>`) into a **100% frameless WinUI 3 window** (identical zero-titlebar + auto-revealing top-edge controls as the main browser). Explicitly assign window-level `AppUserModelID` (`app.doubao.wedged.pwa.<id>`) and `PKEY_AppUserModel_RelaunchCommand` for independent taskbar identity, grouping, and pinning.
- **Container Virtualization Escape Redline**: On sandboxed/packaged runtimes (Windows MSIX VFS, macOS App Sandbox, Android Scoped Storage), writes to standard user-data paths may be silently redirected inside private container caches invisible to the OS shell (causing blank `.ico` icons or missing Start Menu entries). Every external shell-consumed artifact (`.ico`, `.lnk`, `.app` launcher) **must write to a verified physical path readable outside the container** and be verified by launching from outside the app process.
- **Frameless Parity Rule**: Standalone desktop PWA windows must share the exact same edge-to-edge frameless chrome & auto-revealing top controls as the main browser—never regress to persistent top title bars. Both use the window island defined in [07](./07-interaction-and-visual-design.md) §7.2.
- **macOS**: In `DIRECT_DIST`, emit a thin native launcher bundle at `~/Applications/<Name>.app` (`app.doubao.wedged.pwa.<id>`) and execute `/usr/bin/codesign --force --deep -s -` for local ad-hoc signing and Dock persistence. **`[STORE-GATE]`**: `STORE_COMPLIANT` MAS builds **must not** silently write to `~/Applications` or invoke `codesign`, degrading gracefully to user `NSSavePanel` export or an in-app Launchpad.
- **Android**: Call `ShortcutManagerCompat.requestPinShortcut` targeting `PwaStandaloneActivity` (`FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASKS` for independent Recents cards), honestly accepting the OS host badge on pinned icons (unbadged WebAPK minting is restricted to Google Play privileged browsers).
- **iOS**: **Explicitly deprecates `.mobileconfig` WebClip profile installation** (cumbersome Settings passcode detours and fragile loopback handoffs are prohibited across all build tracks). Standardizes on a **built-in frameless standalone app workspace paired with automated / semi-automated `Shortcuts` (`App Intents`) Home Screen addition**.
- **Unified Notification Rule**: Bridge foreground/active `window.Notification` calls on all four platforms to each OS's native notification center; offline background `PushManager` (requiring proprietary push relay servers) is explicitly not provided.
