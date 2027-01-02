> **Language**: English | [简体中文](./zh-CN/06-packaging-assets-and-verification.md) · [Docs Index](./00-index.md)

# 06 · Packaging, Icon Optical Scaling & Real-World Golden Verification

This charter codifies cross-platform delivery and verification redlines distilled from real-device engineering—applicable across Windows, macOS, iOS / iPadOS, and Android.

---

## 1. Platform-Specific Icon Optical Scaling & High-DPI Completeness

A single vector master artwork (`assets/icons/source/`) **must never** be rasterized at an identical uniform padding across all operating systems. Each OS enforces distinct visual mass conventions:

| Target Platform | Optical Fill Standard | Mandatory High-DPI / Theme Completeness |
| :--- | :--- | :--- |
| **Windows 11 26H2+** | **~91%–94%** visible ink fill on unplated small/taskbar icons and `.ico` frames (crop outer macOS-style margin based on measured ink bbox so the icon matches Edge/Terminal/VS Code optical size); **~88%–90%** on large tiles. | Ship explicit `targetsize-24`, **`targetsize-32`**, and **`targetsize-48`** `_altform-unplated` plus `_altform-lightunplated` assets (missing `48px` unplated causes 200% DPI dark taskbar to scale down/fall back to plated tiles). Verify final PRI resource index includes every asset. |
| **macOS 27+** | Preserve authentic Apple HIG squircle outer margin & drop-shadow breathing room (`~80%–83%` visual body inside `1024px` canvas). | Full `AppIcon.iconset` / `.icns` (`16pt`–`512pt` `@1x/@2x`) + template monochrome menu-bar glyph (`18pt @1x/@2x/@3x`). |
| **iOS / iPadOS 27+** | Full-bleed opaque RGB `1024×1024` master (OS applies continuous squircle mask) + transparent monochrome `tinted` layer. | Universal `any.png` + `tinted.png` verified inside `.appiconset/Contents.json`. |
| **Android 17+** | Adaptive Icon foreground centered strictly inside the **66dp safe circle** within the `108dp` canvas (`~64%–68%` scale) + `24dp` monochrome notification glyph. | All `mdpi`–`xxxhdpi` mipmaps, monochrome themed drawables, and `512px` store graphic. |

---

## 2. Real-World Golden Verification Matrix

**Hard Redline**: Offline static mock pages, single-posture captures, and trivial "toy" extensions **must never** substitute for real-world acceptance. Before merging, every platform deliverable must pass all four verification checks:

1. **Live Complex Public Websites**: Test against real, complex public websites over live networks—mandatorily including **`bing.com`** and **`github.com`**—verifying rendering, scroll coupling, fixed bottom-bar clearance, IME input focus, history navigation, and content blocking under real CSP headers and dynamic DOM mutations.
2. **Multi-Posture Real-Device Visual QA**: Perform systematic screenshot Visual QA on real mobile/responsive targets across **portrait**, **landscape**, **soft-keyboard active (IME focused)**, and **open menu / drawer states** (specifically the **More Menu** and tab drawer), confirming top/bottom safe-area clearance, first-party material fidelity, crisp alignment, and zero clipped or occluded web controls. On a real device, test <https://xuzhunzhi.github.io> in all four combinations of portrait/landscape and top/bottom address bar. Keep page content and fixed bars clear at both edges. Verify transparent Edge-to-Edge behind the capsule and status bar with no solid bands, identical bottom margins across all four states and equal left, right and bottom margins in portrait.
3. **Real `Dark Reader` Extension Engine Litmus Test**: Validate every platform's extension runtime (`WebView2` shim, Apple `WKWebExtensionController` adapter, and Android Isolated-World engine) end-to-end using the **authentic `Dark Reader` extension** on live complex sites (`bing.com`, `github.com`), proving Dynamic theme analysis, cross-origin stylesheet fetching, and live Popup controls.
4. **Idle and process recovery (C-08)** After a long idle period, sleep/wake or network reconnection, navigation must work. Verify automatic recovery after unexpected termination of either the WebContent or network process. On both ends, TLS and network failures must show a native error with a retry action. Silent failures are forbidden.

---

## 3. Video Frame-by-Frame Verification Gate for Motion & Gestures

**Full-Refresh Zero-Frame-Drop Hard Redline**: Across all platforms, **every frontend interaction and gesture animation** (sidebar open/close/resize, Lifted panel vertical drag, Space and tab paging, scroll shrink, window island) **must sustain near-full target display refresh rate** (near **120fps** on 120Hz devices, near **60fps** on 60Hz devices; devices maintaining 120Hz even in Low Power Mode must likewise never drop frames). Triggering synchronous layout reflows, main-thread software snapshots, or blocking I/O on animation hot paths is **strictly forbidden**. In addition to video frames, record P95/P99 frame times on physical target devices, including Release builds (e.g. Android `adb shell dumpsys gfxinfo <package> framestats`). Report headroom against the frame budget (`1000 ms / refresh rate in Hz`). Frame-drop spikes or little/no headroom on a flagship fail the gate.

**Hard Redline**: Passing unit tests, zero-warning builds, and static screenshots **cannot** prove interactive motion quality. Static captures conceal coordinate feedback jitter, mid-air gesture freezes, snap-back capsules, stale-screenshot jumps, and post-swipe lockups.

Before merging any gesture, responsive transition, or scroll-coupled UI change on any platform, agents **must** record real-device / real-simulator video (`winapp ui record --fps 30 --frames` on Windows; `xcrun simctl io recordVideo` / ScreenCaptureKit on Apple; `adb shell screenrecord` on Android) and inspect the resulting frames to verify:
1. **Continuous 1:1 Tracking & Zero White Flash**: Both pages/spaces and chrome move smoothly together without sudden snaps or blank frames. Start horizontal Space swipes on a **regular tab row**, both at the top and after scrolling the list at least 300 px. Capture mid-swipe frames showing the Merged active row translating with its page and the main web view switching in sync.
2. **Deep-Scroll Zero-Jump Fidelity**: Scroll a long instrumented page deep into the middle (`scrollY >> 0`) before initiating horizontal tab swipes; confirm the live page never jumps to top and returning to it preserves exact scroll content.
3. **High-Speed Consecutive Swipes**: Fire $\ge 3$ rapid back-to-back swipes spaced shorter than the spring settle time (~120–150ms apart) across tabs and Spaces; every swipe must advance cleanly without dropping input or locking up.
4. **Mid-Flight Reversal Interruption**: Flick toward an adjacent tab/space, then re-grab and reverse mid-flight (~80–120ms later) across both touchscreen and precision trackpad inputs; confirm zero-jump catch and smooth cancellation. Reverse without lifting mid-drag. Drag the wide sidebar back in and pull it out again in one continuous gesture.
5. **Continuous Focused Breakpoint Resize & Monotonic Scroll Shrink**: Drag window continuously across the wide/narrow breakpoint in focused edit mode and scroll rapidly down/up, confirming monotonic smooth curves with zero jitter or layout jumps. Measure the capsule’s **outer width**. It must be narrower when minimized than at rest.

---

## 4. Authentic OS-Entry Reproduction Redline

Acceptance builds installed locally or on a physical device must still run after the temporary worktree is removed. Neither the package nor its launchers may point into that worktree.

System-level behaviors **must never** be signed off solely via CLI/debugger launches (`dotnet run`, `xcodebuild`, `adb shell am start`) when real users invoke them through the OS shell:

- **Foreground Activation & Window Z-Order**: Test launches directly from the real OS launcher (Windows Start Menu / Shell `IApplicationActivationManager` / Finder / Dock / Android Launcher) while another normal app actively holds foreground focus, asserting top-of-normal-Z-order placement, zero OS attention flashing (e.g., `HSHELL_FLASH`), and clean focus yield when switching away.
- **External Shell Artifacts, File Handoffs & Packaging**: Verify icons, OS **"Open With"** / **System Share Sheet** local-file handoffs, Start Menu / Applications shortcuts, and standalone PWA launches **from outside the app's sandbox/container** (e.g., real double-click / `ShellExecute` / `open` / share action / pinned shortcut tap) to catch container virtualization (MSIX VFS, App Sandbox, Scoped Storage) and execution-alias failures immediately.

---

## 5. Quality Governance Methodology, Preflight Checklist & Thin Local Gates

To prevent premature victory claims, bifurcated UI regressions, and heavy fragile test harnesses, every platform merge is governed by four systemic rules and two lightweight verification instruments:

### 5.1 Four Systemic Quality Governance Mandates
1. **Separation of Implementation & Acceptance (Zero-Context Independent QA)**: Implementation agents (**Builders**) have zero authority to sign off their own work. Before merging any platform branch, a **zero-context independent QA agent** (e.g., the adversarial **"Inspector / 公公"** role)—given zero implementation history—must blind-test the final packaged binary solely against this Constitution and the [Pilot Preflight Checklist](./verification/preflight-checklist.md), using screen recordings to catch motion and gesture defects invisible in screenshots.
2. **True Single-Component Isomorphism (Anti-Fork Redline)**: Wide/narrow viewports and top/bottom address bar placements must be driven by a single component changing only geometric anchors and layout direction. Duplicating render hierarchies, edge-dissolve masks, scroll-minimize state machines, or menu wiring is forbidden; any asymmetric bug ("works in wide/bottom, broken in narrow/top") is classified as an **architectural violation** and rejected immediately without local band-aids.
3. **Coordinator Adversarial Interrogation Gate**: Upon receiving any completion report, the coordinator agent **must never** merge or report success immediately. It must first interrogate: (a) **untested blind spots** across postures and input devices, (b) **physical Kill List eradication** in both source and compiled outputs, and (c) **end-to-end real-device evidence paths** across live networks and OS entry points.
4. **Do & Kill List Dispatch Protocol**: Every task brief and acceptance review pairs an explicit **Do List** (required user-facing behaviors) with a **Kill List** (deprecated UI copy, retired entries such as `Authorize Local Projects`, text-character pseudo-icons, dead buttons, and prohibited `[STORE-GATE]` symbols that must be physically zeroed out).

### 5.2 Standardized Pilot Preflight Checklist & Mandatory Hardware `HUMAN-GATE`
All independent QA sign-offs must fill out **[`docs/verification/preflight-checklist.md`](./verification/preflight-checklist.md)** row by row (`[PASS / FAIL / BLOCKED / HUMAN-GATE]` + mandatory artifact/video/screenshot evidence paths) across Matrix A (Preferences & Postures), Matrix B (Multi-Input & 120Hz Video Motion), and Matrix C (End-to-End Functional Hard Links & Kill List). Any unverified row or `FAIL` blocks merge.

- **Hardware `HUMAN-GATE`**: For physical inputs that OS automation frameworks cannot synthesize (most notably **macOS 27 physical direct-touch screens**), automated QA **must never** grant a final merge sign-off on mouse/pointer coverage alone. Mark the row **`HUMAN-GATE`** and require an explicit human touch-device verification before merging to `main`.
- **Zero Zombie-Process Hygiene**: Every test/QA run (especially macOS XCUITest / iOS Simulator / Windows AppX UI runs) must explicitly terminate all spawned test runners, simulators, and automation sessions before finishing so no runaway process holds "Automation Running" or burns host CPU.

### 5.3 Thin Local One-Command Verification Scripts
No heavy UI test frameworks or brittle automation harnesses are permitted. Machine-verifiable hard gates (compilation, unit tests, lints, and static/binary Kill List scans) are enforced through four thin scripts:
- **Rust Workspace**: [`scripts/verify-rust.ps1`](../scripts/verify-rust.ps1) — workspace tests, `--no-default-features` store-track FFI tests, and `clippy -D warnings`.
- **Windows (`Wedged.WinUI`)**: [`scripts/verify-windows.ps1`](../scripts/verify-windows.ps1) — x64 Debug build (`0` errors) + static Kill List scan.
- **Android (`app.doubao.wedged`)**: [`scripts/verify-android.ps1`](../scripts/verify-android.ps1) — `directDist` & `storeCompliant` unit tests, dual-flavor APK builds, and source/APK Kill List + Play `[STORE-GATE]` scan.
- **Apple (`macOS` & `iOS`)**: [`scripts/verify-apple.sh`](../scripts/verify-apple.sh) — `swift test`, Direct/Store dual-track builds, and source/Mach-O `nm`/`strings` Kill List + MAS `[STORE-GATE]` scan.
