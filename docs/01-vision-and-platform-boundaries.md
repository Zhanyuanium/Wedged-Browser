> **Language**: English | [简体中文](./zh-CN/01-vision-and-platform-boundaries.md) · [Docs Index](./00-index.md)

# 01 — Product Identity, Platform Baselines & Capability Boundaries

## 1. Unified Identity & OS Baselines

All repositories, manifests, build scripts, and UI strings must strictly adhere to a single identity convention:
- **GitHub / Repository Project Name**: `Wedged Browser`
- **App Display Name & In-App Self-Reference**: **`Wedged`** (Desktop/launcher icon, macOS menu bar, window title bars, About dialogs, and all user-facing copy must say **`Wedged`**—never `Wedged Browser`).
- **Canonical Package / Bundle / Application ID**: **`app.doubao.wedged`** (Helper binaries, extension bridges, and standalone PWA wrappers must use `app.doubao.wedged.<subcomponent>`).

| Platform | Minimum OS Baseline | Mandatory UI & Language Runtime | System WebView Engine |
| :--- | :--- | :--- | :--- |
| **Windows** | Windows 11 26H2+ | WinUI 3 (WinAppSDK) + C# / .NET 11 (`PublishAot=true`) | Microsoft Edge WebView2 (`CoreWebView2CompositionController`) |
| **macOS** | macOS 27+ | Swift 6+ (`@Observable`) + SwiftUI Liquid Glass + AppKit `NSView` | Apple `WKWebView` (macOS WebKit) |
| **iOS / iPadOS** | iOS / iPadOS 27+ | Swift 6+ (`@Observable`) + SwiftUI Liquid Glass + UIKit `UIView` | Apple `WKWebView` (iOS WebKit) |
| **Android** | Android 17+ (API 37+) | Kotlin 2.3+ (K2) + Jetpack Compose + M3 Expressive | Android System WebView + latest `androidx.webkit` |

---

## 2. Four-Platform Capability Ceiling Matrix

Because `Wedged` ships **0 bundled browser engine**, agents must design strictly within each system WebView's true physical ceiling rather than assuming desktop-Chromium parity:

| Capability Domain | Windows (WebView2) | macOS (`WKWebView`) | iOS / iPadOS (`WKWebView`) | Android (System WebView) |
| :--- | :--- | :--- | :--- | :--- |
| **CRX / MV3 Extensions** | Native `CoreWebView2Profile.AddBrowserExtensionAsync` (high MV3 fidelity) | Native `WKWebExtensionController` + Rust CRX unpack/manifest adapter | Native `WKWebExtensionController` + Rust CRX unpack/manifest adapter | **No native engine**: Rust CRX polyfill via `JavaScriptExecutionWorld` + popup WebView (curated MV3 subset) |
| **Content Blocking** | Rust `adblock-rust` (`WebResourceRequested` + cosmetic DOM scripts) | `adblock-rust` compiled to `WKContentRuleList` (~150k rules/list) + user scripts | `adblock-rust` compiled to `WKContentRuleList` + cosmetic user scripts | Rust `adblock-rust` (`shouldInterceptRequest` + document-start cosmetic scripts) |
| **On-Device DevTools** | Full native Chromium DevTools split WebView via loopback CDP (`--remote-debugging-port=0`) | Native WebKit Inspector embedded via `_WKInspector` **`[STORE-GATE]`** | Native-IPC enhanced Chobitsu + `devtools-frontend`; **no local JS debugger pause** | **100% native Chromium CDP** via in-process `LocalSocket` (`@webview_devtools_remote_<pid>`) |
| **Local File Access** | Unsandboxed direct `file://`, OS `Open With` & Share Target (optional virtual-host dev mount) | Unsandboxed direct `file://` (`DIRECT_DIST`) / granted `loadFileURL`, Finder `Open With` & Share (optional loopback dev mount) | Files `Open With`, Share Sheet & `file://` (`loadFileURL` within OS sandbox grant; sandbox limits accepted as-is) | OS `Open With` (`ACTION_VIEW`), Share Sheet & direct URI / `file://` within OS sandbox rules (optional SAF dev mount) |
| **PWA Installation** | `.lnk` + `app.doubao.wedged.pwa.<id>` AppUserModelID chromeless window | Standalone ad-hoc signed `.app` launcher in `~/Applications` **`[STORE-GATE]`** | Built-in frameless standalone workspace + automated/semi-automated `Shortcuts` / `App Intents` Home Screen addition | `ShortcutManagerCompat` pinned shortcut + standalone Recents task (**always bears `Wedged` badge**) |

---

## 3. Four Unbreakable OS Iron Curtains (Verified Truths)

Coding agents **must not** attempt hacks, background daemons, or brittle workarounds to breach these verified OS kernel/engine boundaries:

1. **No Offline Background Web Push (`PushManager`) Anywhere**: None of the four system WebViews wire the W3C `PushManager` / Service Worker background push lifecycle to vendor push daemons (WNS, APNs, FCM) for third-party embeds. Foreground Web Notifications may bridge to native OS notifications while pages are alive, but offline background Web Push is unsupported across all platforms.
2. **No On-Device JS Breakpoint Stepping on iOS / iPadOS**: iOS `WKWebView` does not expose a local loopback JavaScriptCore Remote Inspector socket to its own host process. On-device iOS DevTools are strictly limited to non-blocking DOM, Console, Network, and Storage inspection; true line-by-line JS execution pausing requires pairing with macOS Safari Web Inspector.
3. **Mobile Home-Screen PWA Icon Limits**:
   - **Android**: Generating true badgeless WebAPK packages (`BIND_WEBAPK_SERVICE`) is signature-restricted to OEM-whitelisted system browsers. `Wedged` pinned shortcuts will always carry the small `Wedged` app badge.
   - **iOS**: No public API exists to silently place a badgeless icon onto the Home Screen. Fragile `.mobileconfig` WebClip profile installation flows are permanently deprecated; `Wedged` standardizes on a built-in frameless standalone workspace paired with automated/semi-automated `Shortcuts` / `App Intents` Home Screen addition.
4. **Android `shouldInterceptRequest` Strips Request Bodies**: Chromium's `AwContentsIoThreadClient` intentionally omits `POST`/`PUT` `InputStream` payloads across JNI in `WebResourceRequest`. **Never intercept or replay `method != "GET"` requests in `shouldInterceptRequest`**—always return `null` so mutating requests pass straight through Chromium's native C++ network stack intact.

---

## 4. Dual-Track Distribution & `[STORE-GATE]` Master Registry

`Wedged` treats **`DIRECT_DIST`** (website / GitHub Releases: notarized macOS DMG, sideloaded/AltStore/Enterprise IPA, standalone APK, Windows installer) as the **100% full-power mainline target**, while keeping **`STORE_COMPLIANT`** clean via strict compile-time feature gating:

- **Zero Private-Symbol Leakage Rule**: In `STORE_COMPLIANT` builds, gated files/modules must be excluded from compilation—not merely hidden behind runtime `if` checks—so static binary scanners (e.g., App Store `otool`/`nm` SPI checks) find zero forbidden selectors or strings.
- **Deprecated Flow Removal**: Legacy iOS `.mobileconfig` WebClip profile generators are permanently retired across **both** `DIRECT_DIST` and `STORE_COMPLIANT` tracks in favor of the unified `Shortcuts` / `App Intents` Home Screen workflow.

| Gate ID & Platform | Capability in `DIRECT_DIST` | Store Review Blocker | Mandatory `STORE_COMPLIANT` Fallback |
| :--- | :--- | :--- | :--- |
| **`[STORE-GATE: IOS-SPI]`** (iOS) | Private `WKWebView` / scroll / fullscreen / inspection SPIs | App Store Guideline **2.5.1** (Private APIs trigger automatic binary rejection) | Strip all underscore selectors (`_WK*`); bind exclusively to public `WKWebView` & `UIScrollView` APIs |
| **`[STORE-GATE: IOS-EXT]`** (iOS) | Direct arbitrary `.crx` / external URL extension & userscript installation | App Store Guidelines **2.5.2 & 4.7** (downloading arbitrary executable code/stores) | Restrict to user-imported local declarative rules or Apple-compliant bundled/curated flows |
| **`[STORE-GATE: MAC-INSPECTOR]`** (macOS) | Direct `_WKInspector` attachment & detached native inspector window | Mac App Store Guideline **2.5.1** (Private WebKit SPI) | Disable `_WKInspector`; fall back to standard `webView.isInspectable = true` + injected DevTools |
| **`[STORE-GATE: MAC-SANDBOX]`** (macOS) | Unsandboxed direct `file://` access & writing standalone PWA `.app` bundles directly to `~/Applications` | Mac App Store **App Sandbox** restrictions | Open files within OS user-selected grants and prompt `NSOpenPanel` export or keep PWAs as in-app windowed sessions |
| **`[STORE-GATE: ANDROID-PLAY]`** (Android) | Direct one-tap CRX store scraping/installation & unrestricted local storage grants | Google Play Device & Network Abuse / arbitrary code market policies | Require explicit user local `.crx`/`.zip` SAF file picker import without built-in third-party store scraping |
| **`[STORE-GATE: WIN-STORE]`** (Windows) | Unrestricted Win32/Desktop integration & external updater | Microsoft Store MSIX self-updater prohibition | Disable built-in self-updater in `STORE_COMPLIANT` MSIX builds; delegate updates to Store |
