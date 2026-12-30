> **Language**: English | [简体中文](./zh-CN/00-index.md)

# Wedged Browser — Architecture & UX Constitution

## 1. Design Philosophy: Beyond the Chromium-Fork Trap

**Wedged Browser** (in-app and OS-facing name strictly **`Wedged`**, unified identifier **`app.doubao.wedged`**) is engineered as an ultra-lightweight, blazing-fast, native-feeling cross-platform browser.

It is explicitly designed to avoid the architectural failure modes exemplified by **Phi Browser**—where maintaining a private patched Chromium fork alongside a macOS-centric UI forced onto every OS produced massive binaries, lagging security patches, high RAM overhead, and uncanny-valley platform friction.

`Wedged` establishes a strict **Three-Pillar Doctrine**:
1. **Zero Bundled Engine**: 100% system-provided WebViews (`Edge WebView2`, `Apple WKWebView`, `Android System WebView`). Instant cold start, tiny installer footprint, OS-managed engine security updates.
2. **Headless Side-Effect-Free Rust Core (~65%)**: Pure state machine, local-first sync-ready persistence, extension/filter processing, and neutral semantic UI schemas—zero platform UI coupling.
3. **First-Party Contemporary Native Thin Shells (~35%)**: Uncompromising 120Hz interactive spring physics, first-party OS materials, and native WebView compositing pools per platform.

---

## 2. Zero-Legacy Baseline Tech Stack

No backward-compatibility shims, reflection fallbacks, or legacy OS branches are permitted anywhere in the codebase.

| Layer / Target | Minimum Baseline | Mandatory Contemporary Stack | Strictly Forbidden Legacy |
| :--- | :--- | :--- | :--- |
| **Shared Core** | Rust Edition 2024 (Latest Stable) | `Crux`-style pure core, `facet` (zero-reflection byte serialization), `UniFFI`, `SQLite (WAL + FTS5)`, `adblock-rust` | Platform I/O side effects in state reducers, pixel/layout UI DSLs, FFI inside 120Hz gesture loops |
| **Windows** | Windows 11 26H2+ | WinUI 3 (latest WinAppSDK, Fluent Design), C# / .NET 11 (`net11.0-windows...`, `PublishAot=true`), `{x:Bind}`, Source Generators, `[LibraryImport]`, `Microsoft.UI.Composition` (`InteractionTracker`) | Runtime reflection, `{Binding}`, P/Invoke `[DllImport]`, WPF/WinForms, windowed child-HWND WebView |
| **macOS & iOS** | macOS 27+ / iOS & iPadOS 27+ | Swift 6+ (Strict Concurrency, `@Observable`), SwiftUI (Liquid Glass `.glassEffect()`), AppKit `NSView` / UIKit `UIView` persistent WebView pools | `ObservableObject`, `@Published`, Combine UI bindings, deprecated no-op `WKProcessPool` |
| **Android** | Android 17+ (API 37+) | Kotlin 2.3+ (K2), Jetpack Compose, Material 3 Expressive (`MotionScheme.expressive()`), latest `androidx.webkit` (`JavaScriptExecutionWorld`, `ProfileStore`, `WebViewAssetLoader`) | XML Views, `Fragment`, legacy non-predictive `onBackPressed`, retaining >3 hot `WebView` instances |

---

## 3. Constitution Directory

Every coding agent must read and obey the domain charter relevant to its task before writing code:

```mermaid
flowchart LR
    IDX["00: Constitution Index"] --> D01["01: Vision & Platform Boundaries"]
    IDX --> D02["02: Core Architecture & Sync"]
    IDX --> D03["03: Responsive UX & 120Hz Motion"]
    IDX --> D04["04: Extensions & Content Blocking"]
    IDX --> D05["05: DevTools, Local Files & PWA"]
    IDX --> D06["06: Packaging, Icons & Verification"]
    IDX --> D07["07: Interaction & Visual Design"]
```

| Document | Scope & Binding Mandates |
| :--- | :--- |
| **[01 — Vision, Identity & Platform Boundaries](./01-vision-and-platform-boundaries.md)** | Naming rules (`Wedged` / `app.doubao.wedged`), OS baselines, 4-platform capability ceiling matrix, 4 unbreakable OS iron curtains, `DIRECT_DIST` vs. `STORE_COMPLIANT` dual-track `[STORE-GATE]` registry. |
| **[02 — Core Architecture, Sync & Lifecycle](./02-architecture-and-sync-core.md)** | Rust/Shell split, `facet` + `UniFFI` bridge, semantic UI schema boundaries, Day-1 UUIDv7/ULID + HLC + CRDT/OpLog E2EE sync readiness, 3-tier WebView memory state machine, startup handoff & bounded shutdown redlines. |
| **[03 — Responsive UX & 120Hz Motion](./03-responsive-ux-and-motion.md)** | Unified wide-sidebar / Safari-caliber compact narrow 3-segment paradigm, unified core menu trunk with controlled platform tail slots, single 4-state morphing address bar, 120Hz spring state machines, scroll coupling & safe-area clearance. |
| **[04 — Extensions & Content Blocking](./04-extensions-and-content-blocking.md)** | Cross-platform CRX/MV3 ingestion, native extension controllers vs. polyfill worlds, `adblock-rust` network/cosmetic pipelines, and `WKContentRuleList` compilation. |
| **[05 — DevTools, Local Files & PWA](./05-devtools-local-files-and-pwa.md)** | On-device inspection strategies per engine, first-class direct local-file opening (`Open With` / Share / `file://`) with optional dev-project mounting, and frameless standalone PWAs (`Shortcuts` / `App Intents` on iOS). |
| **[06 — Packaging, Icons & Verification](./06-packaging-assets-and-verification.md)** | Platform-calibrated icon optical scaling, real-world golden verification matrix, video frame-by-frame motion gates, authentic OS-entry reproduction, zero-context QA governance, [Pilot Preflight Checklist](./verification/preflight-checklist.md), and thin local verification gates. |
| **[07 — Interaction & Visual Design](./07-interaction-and-visual-design.md)** | Frozen chrome design: single-component isomorphism across wide/narrow & top/bottom poses, short-address & constant-font truncation invariants, horizontal ↔ vertical toolbar, Space switcher, gesture meaning, menu trunk, platform appearance, and the [interactive prototype](./design/one-panel-prototype.html). |

---

## 4. Global Engineering Discipline for Coding Agents

1. **Zero Legacy Fallbacks**: Assume the target OS baseline unconditionally. Never write `#available` guards for older OS releases, `Build.VERSION.SDK_INT < 37` branches, or reflection-based serialization fallbacks for Native AOT.
2. **Dual-Track `[STORE-GATE]` Compile-Time Isolation**:
   - **`DIRECT_DIST` (Default Mainline)**: Direct web / GitHub Release builds (notarized DMG, sideloaded/self-signed IPA, standalone APK, Windows installer) shipping 100% full capability.
   - **`STORE_COMPLIANT`**: Official store builds (App Store, Mac App Store, Google Play, Microsoft Store). Every feature marked **`[STORE-GATE]`** across `docs/` must be cleanly gated behind compile-time flags (`cfg(feature = "direct-dist")`, `#if DIRECT_DIST`, Gradle flavor `directDist` vs `storeCompliant`) so private symbols and restricted flows are completely stripped from store binaries at link time.
3. **Physics & Latency Over Abstraction Purity**: Cross-platform code sharing ends strictly at deterministic business state and semantic schemas. Never compromise 120Hz touch/trackpad tracking, native scroll coupling, or compositor materials for the sake of shared UI code.
4. **Respect Verified Platform Truths**: Never hallucinate non-existent WebView APIs (e.g., WebView2 `SaveState`, `WKProcessPool` isolation, Android `shouldInterceptRequest` POST bodies, or background Web Push). Build strictly upon the verified architectural contracts documented in `01`–`07`.
5. **User-First Flows Over Defensive Over-Engineering**: Anchor every user-facing entry feature in the most direct, intuitive user journey first. Never distort primary workflows (such as opening a local file) with complex virtual servers, folder-grant detours, or profile installers out of premature sandbox or CORS anxiety.
6. **Unified Information Architecture Trunk**: Functional menus (such as the **More Menu**) and command trees share a single semantic trunk defined by the Rust core across all four platforms, permitting only a controlled tail slot for platform-specific actions.
7. **First-Party Native Visual Contract**: Within the unified information architecture, every shell must strictly adhere to its platform's contemporary first-party design guidelines—**Windows Fluent Design**, **Android Material 3 Expressive**, and **Apple Liquid Glass**—categorically banning crude, homegrown non-native UI chrome.
8. **Real-World Golden Verification Matrix**: Never substitute offline static mock pages, single-posture captures, or toy extensions for real-world acceptance. Every merge must pass live complex public sites (`bing.com`, `github.com`), multi-posture real-device Visual QA (portrait, landscape, keyboard active, open menus), and authentic **Dark Reader** verification as the cross-platform extension litmus test (see [06](./06-packaging-assets-and-verification.md)).
9. **True Single-Component Isomorphism (Anti-Fork Redline)**: Between wide/narrow viewports and top/bottom address bar positions, only geometric anchors and layout direction may vary. Duplicating render trees, edge-dissolve masks, scroll-minimize state machines, or menu logic is strictly forbidden; any "works on one side, broken on the other" defect is an automatic **architectural violation** and immediate merge rejection.
10. **Do & Kill List Dispatch Protocol**: Every iteration task must explicitly define both the user-facing **Do List** and the physical **Kill List** of deprecated artifacts to eradicate from source and binaries (e.g., retired `Authorize Local Projects` menu entries/banners, text-character pseudo-icons, dead buttons, and `[STORE-GATE]` symbol leaks).
11. **Separation of Implementation & Acceptance (Zero-Context Independent QA)**: Builders are strictly barred from self-signing acceptance. Before merging any platform deliverable, an independent zero-context QA agent must execute adversarial blind testing solely against this Constitution and the final packaged binary using the [Pilot Preflight Checklist](./verification/preflight-checklist.md), relying on screen recordings to expose motion and interaction defects invisible in static screenshots.
12. **Coordinator Adversarial Interrogation Gate**: The coordinator agent must never merge or declare victory upon receiving a completion report without first interrogating untested blind spots, physical Kill List eradication, and end-to-end real-device hard-link evidence.
