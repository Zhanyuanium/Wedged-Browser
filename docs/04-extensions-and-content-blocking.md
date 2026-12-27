> **Language**: English | [简体中文](./zh-CN/04-extensions-and-content-blocking.md) · [Docs Index](./00-index.md)

# 04 · Native Content Blocking & Cross-Platform CRX Extensions

## 1. Dual-Track Philosophy: Decoupling Traffic Filtering from Extensions

Running heavy network-filtering extensions (e.g., full uBlock Origin) inside system WebViews triggers severe IPC serialization bottlenecks and mobile OOMs. **Wedged** strictly separates high-frequency traffic blocking from interactive browser extensions:

- **First-Class Native Engine (`adblock-rust`)**: Embedded directly inside the Rust Shared Core (`Crux` state-managed) with zero JS runtime overhead. Filter lists (EasyList / uBO syntax) compile once into shared binary snapshots (`Engine::serialize`) consumed across all four platforms, supporting instant per-site allowlisting.
- **Zero-Copy Native Enforcement Paths**:
  - **Windows (`WebView2`)**: Native `WebResourceRequested` interception on network contexts + `AddScriptToExecuteOnDocumentCreatedAsync` for pre-compiled cosmetic CSS and scriptlets.
  - **macOS & iOS (`WKWebView`)**: Rust transpiles active filter rules into WebKit-native `WKContentRuleList` bytecode (compiled into WebKit's C++ DFA with zero per-request IPC roundtrips), paired with `WKUserScript` cosmetic filtering.
  - **Android (`System WebView`)**: `shouldInterceptRequest` short-circuits *only* matched blocked URLs with an empty `403`/`204` `WebResourceResponse`; allowed requests return `null` to stay 100% inside Chromium's native C++ network stack, paired with Isolated World cosmetic injection.

---

## 2. Unified Rust CRX3 Ingestion & Sanitization Pipeline

Every `.crx` or `.zip` package passes through a deterministic Rust pipeline before reaching any platform host:

1. **CRX3 Unpacking & ID Derivation**: Validates and strips the `Cr24` magic header and Protobuf signature block, derives the canonical 32-char `ExtensionId` (base16 `a`–`p` of the public key SHA-256 prefix), and enforces strict Zip-Slip path guards.
2. **Target-Aware Sanitization Matrix**:

| Target Profile | Manifest Transformations | Synthesized Artifacts |
| :--- | :--- | :--- |
| **`WinWebView2`** | Preserve MV2/MV3 schema; ensure background entry hooks | Prepend Multi-Tab **Prelude Shim** + internal tab-ID probe to Background & Popup HTML |
| **`AppleWKExt`** | Coerce MV2 `persistent: false`, `incognito: "spanning"`; strip `chrome://` patterns; ensure `'wasm-unsafe-eval'` | Rewrite `"offscreen"`-dependent MV3 `service_worker` into Event Page `_wv_bg.html` + `<iframe>` polyfill |
| **`AndroidIsolated`** | Extract `content_scripts`, `permissions`, `action.default_popup`, and userscript metadata | Generate module wrapper for multiplexed Background WebView + `*.ext.wedged.local` asset manifest |

---

## 3. Cross-Platform Extension Runtime Matrix

| Platform | Runtime Foundation | Compatibility Target | Explicit Non-Goals / Boundaries |
| :--- | :--- | :--- | :--- |
| **Windows 11 26H2+** | `Edge WebView2` Native Extensions + Multi-Tab Prelude Shim | **~85% – 90%** | Browser-chrome theming, `chrome.debugger` |
| **macOS 27+ & iOS 27+** | Native `WKWebExtensionController` + Manifest/Offscreen Sanitizer | **~75% – 85%** | Unimplemented WebKit Chrome APIs (`debugger`, raw sockets) |
| **Android 17+ (API 37+)** | Custom `androidx.webkit` `JavaScriptExecutionWorld` Runtime | **Userscripts 95%+ · Dark Reader 90%+ · Ruffle (`GET`)** | Strict `chrome-extension://` origin wallets (MetaMask), full uBO |

---

## 4. Platform Architectures, Verified Truths & Hard Redlines

### 4.1 Windows (`Edge WebView2`) — Native Engine + Multi-Tab Prelude Shim

- **Foundation**: Enable `CoreWebView2EnvironmentOptions.AreBrowserExtensionsEnabled = true` and install sanitized unpacked directories into the persistent profile via `CoreWebView2Profile.AddBrowserExtensionAsync`.
- **Verified Truth (The Multi-Tab & Popup Focus Trap)**:
  - `WebView2` has no multi-tab browser shell concept—each tab is an isolated `CoreWebView2` instance, leaving `chrome.tabs.query` blind to window topology.
  - Opening an extension Popup in its own `WebView2` steals Win32 focus, causing `chrome.tabs.query({ active: true, currentWindow: true })` to **misidentify the Popup itself as the active web tab**.
- **Standard Solution & Hard Redlines**:
  - Maintain a live `NativeTabId <-> CoreWebView2 <-> Real Chromium tabId` bidirectional registry via an internal probe and the injected **Prelude Shim** in Background and Popup contexts.
  - Override **only** shell-routing APIs (`chrome.tabs.{query, create, update, remove}`, `chrome.windows`, `chrome.action`) and **strictly filter out all Popup `tabId`s** from query results.
  - **Hard Redline**: Once the Shim resolves a real Chromium `tabId`, data-plane calls—specifically `chrome.tabs.sendMessage`, `chrome.tabs.connect`, and `chrome.scripting.executeScript`—**must pass straight through Chromium's native C++ IPC unmodified** with zero C# host proxying.

### 4.2 macOS 27+ & iOS 27+ (`WKWebExtensionController`) — Host Bridging & Five Mandatory Fixes

- **Foundation**: Host window and tab objects natively conform to `WKWebExtensionWindow`, `WKWebExtensionTab`, and `WKWebExtensionControllerDelegate` via a shared Swift 6 strict-concurrency adapter layer.
- **Five Mandatory Engineering Fixes (Verified Truths)**:
  1. **Manifest Pre-Sanitization**: WebKit hard-rejects unsupported manifest flags. Always coerce MV2 `background.persistent: true` -> `false`, rewrite `incognito: "split"` -> `"spanning"`, and strip illegal `chrome://` / `edge://` match patterns.
  2. **MV3 `chrome.offscreen` Compensation**: WebKit lacks `chrome.offscreen`. Automatically transpile `"offscreen"`-dependent MV3 `service_worker`s into a non-persistent Event Page (`_wv_bg.html`) hosting a hidden `<iframe>` polyfill.
  3. **Mandatory `<all_urls>` Post-Install Grant Prompt**: WebKit defaults to per-site denied access. Immediately after installation, surface a prominent **one-tap `<all_urls>` grant prompt**—without it, Dark Reader cross-origin CSS fetches and DNR `modifyHeaders` rules **fail silently**.
  4. **WASM Execution Guarantee (e.g., Ruffle)**: Retain/inject `'wasm-unsafe-eval'` in extension CSPs and provide `ArrayBuffer` instantiation fallbacks where custom schemes reject `WebAssembly.instantiateStreaming`.
  5. **Popup Focus Continuity**: Bind `presentPopup` lifecycles (Popover on macOS/iPadOS, Sheet on iPhone) while preserving the active `WKWebExtensionTab` reference.
- **`[STORE-GATE]` Store Compliance Isolation**:
  - `WKWebExtensionController` itself is fully App Store / Mac App Store compliant.
  - `STORE_COMPLIANT` builds **must not** include unconfirmed remote hot-update script feeds or unauthorized third-party pirate extension store direct-install portals; require explicit user-initiated import/web triggers and native permission sheets.
  - `DIRECT_DIST` builds may enable seamless one-click Chrome Web Store (CWS) CRX3 fetching, sanitization, and direct installation.

### 4.3 Android 17+ (`System WebView`) — Custom Isolated-World Runtime

- **Verified Truth**: Chromium's `//android_webview` target hardcodes `enable_extensions = false` at GN compile time—native CRX support is **0%**.
- **Modern `androidx.webkit` Foundation**:
  - **True V8 Scope Isolation**: Inject content scripts via `JavaScriptExecutionWorld` (true Isolated Worlds), sharing live DOM access while keeping JS globals 100% isolated from page scripts.
  - **Single Multiplexed Background Host**: Bridge Isolated Worlds via `addWebMessageListener` to **exactly one** hidden minimalist Background `WebView` multiplexing extension background scopes (never spawn one WebView per extension).
  - **Virtual HTTPS Origin & Cookie Parity**: Serve extension assets and Popup UIs via `WebViewAssetLoader` at `https://<ext-id>.ext.wedged.local/` and enable `setCookiesIncludedInShouldInterceptRequest(true)`.
- **Capability Pledge**:
  - **Userscripts (95%+)**: Full `GM_*` suite, cross-origin `GM_xmlhttpRequest` via host `OkHttp`, and `@inject-into` Isolated/Main world targeting.
  - **Dark Reader (90%+)**: Full Dynamic theme analysis engine, cross-origin stylesheet fetching, and original Popup UI.
  - **Ruffle (Standard `GET` Pages)**: On-demand `OkHttp` main-document `GET` fetching that strips HTTP `Content-Security-Policy` headers and `<meta>` CSP tags to unlock WASM execution.
- **Hard Redlines**:
  - **NEVER intercept `method != "GET"` requests**: `shouldInterceptRequest` omits HTTP request bodies; intercepting `POST`/`PUT` silently destroys form submissions, logins, and uploads.
  - **NEVER enable `followRedirects(true)` in `OkHttp`**: Swallowing `301/302` redirects inside `OkHttp` desynchronizes WebView's `window.location` and security `Origin`; return `3xx` responses raw to WebView.
  - **NEVER proxy general sub-resources through JNI**: Outside `adblock-rust` blocks, `*.ext.wedged.local` assets, and opt-in CSP-stripped `GET` HTML documents, `shouldInterceptRequest` must return `null`.
  - **Honest Non-Goals**: Extensions requiring strict `chrome-extension://` origin verification (`externally_connectable` crypto wallets) and full uBlock Origin are explicitly unsupported on Android.
