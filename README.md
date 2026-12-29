> **Language**: English | [简体中文](./README.zh-CN.md)

# Wedged Browser

**Wedged** (`app.doubao.wedged`) is an ultra-lightweight, native-first modern browser built on **zero bundled rendering engines**, **pure OS system WebViews**, a **headless Rust core**, and **contemporary first-party native UIs** across Windows, macOS, iOS / iPadOS, and Android.

- **Zero Bundled Engine**: Ships in single-digit megabytes by riding the OS's resident WebView runtime and hardware media decoders—no 300 MB Chromium/Gecko duplication.
- **Fluid Adaptive Ergonomics**: Seamless **Zen / Arc-inspired vertical workspace sidebar** on wide viewports that collapses into a **Safari-grade 120Hz physics-driven floating bottom capsule** on compact screens.
- **Uncompromised Power Capabilities**: Zero-JS native content blocking via `adblock-rust`, platform-tailored CRX extension runtimes, embedded split-pane DevTools, CORS-free local multi-file HTML workspaces, and standalone PWAs.
- **Zero-Legacy Headless Core**: Single Rust (`Crux`) state machine governing tab trees, `SQLite (WAL + FTS5)` instant history search, and a CRDT/HLC-ready schema built for real-time cross-device sync.

---

## Global Identity & Zero-Legacy Policy

- **Repository Name**: `Wedged Browser`
- **App Name & In-App Branding**: **`Wedged`** (strictly uniform across launcher icons, menu bars, window titles, and all UI copy)
- **Canonical Identifier**: **`app.doubao.wedged`** (derived components and PWA containers use **`app.doubao.wedged.*`**)
- **Zero Legacy Baggage**: Strictly targets the latest OS baselines and modern native toolkits—no legacy OS fallback branches or deprecated APIs.

---

## Target Platforms & Modern Tech Stack

| Layer / Platform | Minimum OS Baseline | First-Party Native Tech Stack |
| :--- | :--- | :--- |
| **Shared Core** | All Target Platforms | **Rust (Edition 2024)** · `Crux` stateless core · `facet` / `UniFFI` zero-reflection FFI · `SQLite (WAL + FTS5)` · CRDT/HLC sync foundation · **`adblock-rust`** |
| **Windows** | **Windows 11 26H2+** | **WinUI 3** (latest Windows App SDK) · **C# / .NET 11** (`net11.0-windows...`, **Native AOT**) · **Edge WebView2** |
| **macOS** | **macOS 27+** | **Swift 6+** (`@Observable`, Strict Concurrency) · **SwiftUI (Liquid Glass)** · `AppKit` WebView Pool · **WebKit** (`WKWebView` + `WKWebExtensionController`) |
| **iOS / iPadOS** | **iOS / iPadOS 27+** | **Swift 6+** (`@Observable`, Strict Concurrency) · **SwiftUI (Liquid Glass)** · `UIKit` WebView Pool · **WebKit** (`WKWebView` + `WKWebExtensionController`) |
| **Android** | **Android 17+ (API 37+)** | **Kotlin 2.3+** · **Jetpack Compose (Material 3 Expressive)** · Latest `androidx.webkit` (`JavaScriptExecutionWorld`, `WebViewAssetLoader`, Cookie-aware interception) |

---

## Architecture & Subsystem Charters

All engineering decisions, hard redlines, and verified platform truths are codified in [`docs/`](./docs/00-index.md):

1. [**00 · Documentation Index**](./docs/00-index.md) — Global naming contracts, identifier namespaces, and build-track conventions.
2. [**01 · Vision & Platform Boundaries**](./docs/01-vision-and-platform-boundaries.md) — Product positioning, OS baselines, and system WebView physical capabilities vs. non-goals.
3. [**02 · Architecture & Sync Core**](./docs/02-architecture-and-sync-core.md) — Headless Rust `Crux` state machine, zero-reflection bindings, storage, and CRDT/HLC sync readiness.
4. [**03 · Responsive UX & Motion**](./docs/03-responsive-ux-and-motion.md) — Wide-to-compact adaptive chrome, 120Hz interruptible physics, and platform-native design idioms.
5. [**04 · Extensions & Content Blocking**](./docs/04-extensions-and-content-blocking.md) — Native `adblock-rust` pipeline, CRX3 sanitization, and four-platform extension runtime redlines.
6. [**05 · DevTools, Local Files & PWA**](./docs/05-devtools-local-files-and-pwa.md) — Split-pane embedded DevTools, CORS-free local folder mounting, and standalone PWA containers.
7. [**06 · Packaging, Icons & Verification**](./docs/06-packaging-assets-and-verification.md) — Cross-platform icon optical scaling, mandatory video frame-by-frame motion gates, and authentic OS-entry testing.
8. [**07 · Interaction & Visual Design**](./docs/07-interaction-and-visual-design.md) — Frozen chrome design standard with an [interactive prototype](./docs/design/one-panel-prototype.html).

---

## Dual-Track Distribution (`DIRECT_DIST` & `[STORE-GATE]`)

- **`DIRECT_DIST` (Primary Full-Power Track)**: Direct distribution via official website and GitHub Releases (Windows installer, Apple Developer ID notarized `.dmg`, standalone Android `.apk`, and sideloaded/self-signed iOS `.ipa`). Enables **100% unrestricted capabilities** by default (e.g., native macOS `_WKInspector` embedding, one-click Chrome Web Store CRX installation, ad-hoc signed `~/Applications` macOS PWA bundles).
- **`STORE_COMPLIANT` (`[STORE-GATE]` Isolated Track)**: Every private SPI, out-of-sandbox operation, or extension flow incompatible with official app stores (especially **iOS App Store** and **Mac App Store**, alongside Google Play and Microsoft Store) is explicitly tagged **`[STORE-GATE]`** in the charters and isolated behind compile-time feature flags (`DIRECT_DIST` vs. `STORE_COMPLIANT`), ensuring a store-compliant build can be cut cleanly at any time.
