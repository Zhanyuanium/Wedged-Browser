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

**Hard Redline**: Offline static mock pages, single-posture captures, and trivial "toy" extensions **must never** substitute for real-world acceptance. Before merging, every platform deliverable must pass all three golden verification pillars:

1. **Live Complex Public Websites**: Test against real, complex public websites over live networks—mandatorily including **`bing.com`** and **`github.com`**—verifying rendering, scroll coupling, fixed bottom-bar clearance, IME input focus, history navigation, and content blocking under real CSP headers and dynamic DOM mutations.
2. **Multi-Posture Real-Device Visual QA**: Perform systematic screenshot Visual QA on real mobile/responsive targets across **portrait**, **landscape**, **soft-keyboard active (IME focused)**, and **open menu / drawer states** (specifically the **More Menu** and tab drawer), confirming top/bottom safe-area clearance, first-party material fidelity, crisp alignment, and zero clipped or occluded web controls.
3. **Real `Dark Reader` Extension Engine Litmus Test**: Validate every platform's extension runtime (`WebView2` shim, Apple `WKWebExtensionController` adapter, and Android Isolated-World engine) end-to-end using the **authentic `Dark Reader` extension** on live complex sites (`bing.com`, `github.com`), proving Dynamic theme analysis, cross-origin stylesheet fetching, and live Popup controls.

---

## 3. Video Frame-by-Frame Verification Gate for Motion & Gestures

**Hard Redline**: Passing unit tests, zero-warning builds, and static screenshots **cannot** prove interactive motion quality. Static captures conceal coordinate feedback jitter, mid-air gesture freezes, snap-back capsules, stale-screenshot jumps, and post-swipe lockups.

Before merging any gesture, responsive transition, or scroll-coupled UI change on any platform, agents **must** record real-device / real-simulator video (`winapp ui record --fps 30 --frames` on Windows; `xcrun simctl io recordVideo` / ScreenCaptureKit on Apple; `adb shell screenrecord` on Android) and inspect the resulting frames to verify:
1. **Continuous 1:1 Tracking & Zero White Flash**: Both pages/spaces and chrome move smoothly together without sudden snaps or blank frames.
2. **Deep-Scroll Zero-Jump Fidelity**: Scroll a long instrumented page deep into the middle (`scrollY >> 0`) before initiating horizontal tab swipes; confirm the live page never jumps to top and returning to it preserves exact scroll content.
3. **High-Speed Consecutive Swipes**: Fire $\ge 3$ rapid back-to-back swipes spaced shorter than the spring settle time (~120–150ms apart) across tabs and Spaces; every swipe must advance cleanly without dropping input or locking up.
4. **Mid-Flight Reversal Interruption**: Flick toward an adjacent tab/space, then re-grab and reverse mid-flight (~80–120ms later) across both touchscreen and precision trackpad inputs; confirm zero-jump catch and smooth cancellation.
5. **Continuous Focused Breakpoint Resize & Monotonic Scroll Shrink**: Drag window continuously across the wide/narrow breakpoint in focused edit mode and scroll rapidly down/up, confirming monotonic smooth curves with zero jitter or layout jumps.

---

## 4. Authentic OS-Entry Reproduction Redline

System-level behaviors **must never** be signed off solely via CLI/debugger launches (`dotnet run`, `xcodebuild`, `adb shell am start`) when real users invoke them through the OS shell:

- **Foreground Activation & Window Z-Order**: Test launches directly from the real OS launcher (Windows Start Menu / Shell `IApplicationActivationManager` / Finder / Dock / Android Launcher) while another normal app actively holds foreground focus, asserting top-of-normal-Z-order placement, zero OS attention flashing (e.g., `HSHELL_FLASH`), and clean focus yield when switching away.
- **External Shell Artifacts, File Handoffs & Packaging**: Verify icons, OS **"Open With"** / **System Share Sheet** local-file handoffs, Start Menu / Applications shortcuts, and standalone PWA launches **from outside the app's sandbox/container** (e.g., real double-click / `ShellExecute` / `open` / share action / pinned shortcut tap) to catch container virtualization (MSIX VFS, App Sandbox, Scoped Storage) and execution-alias failures immediately.
