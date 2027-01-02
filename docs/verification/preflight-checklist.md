> **Language**: English | [简体中文](../zh-CN/verification/preflight-checklist.md) · [Docs Index](../00-index.md) · [06 Verification](../06-packaging-assets-and-verification.md)

# Wedged Browser — Pilot Preflight Checklist (Zero-Context QA Sign-Off)

> [!IMPORTANT]
> **Mandatory Separation of Powers**: Implementation agents (**Builders**) are strictly forbidden from filling out or self-signing this checklist. An independent, zero-context adversarial QA agent (**Inspector / 公公**) must execute every applicable row against the **final packaged binary** and this Constitution alone. Any `FAIL`, unverified `PASS` lacking an evidence path, or static screenshot substituted for a Matrix B video gate **blocks merge immediately**.

## 0. Sign-Off Header & Thin Local Gate Pre-Check

| Field | Value |
| :--- | :--- |
| **Target Platform & OS Build** | `Windows 11 26H2+ / macOS 27+ / iOS & iPadOS 27+ / Android 17+` |
| **Distribution Track** | `DIRECT_DIST` / `STORE_COMPLIANT` |
| **Commit & Artifact Path (SHA-256)** | `<commit> — <installer/app/apk path>` Acceptance builds installed locally or on a physical device must still run after the temporary worktree is removed. Neither the package nor its launchers may point into that worktree. |
| **Zero-Context QA Agent ID** | `<agent-id>` |
| **Thin Local Gate Script Result** | `[PASS / FAIL]` — [`verify-rust.ps1`](../../scripts/verify-rust.ps1) + platform script ([`verify-windows.ps1`](../../scripts/verify-windows.ps1) / [`verify-android.ps1`](../../scripts/verify-android.ps1) / [`verify-apple.sh`](../../scripts/verify-apple.sh)) |
| **Final Merge Verdict** | `[APPROVED / REJECTED]` |

---

## Matrix A — Preference & Posture Combinations (Visual & Structural Isomorphism)

Every applicable posture must be verified across **4 address-bar preferences (`Top`/`Bottom` × `Separate`/`Merged`) × 3 panel states (`Docked`/`Lifted`/`Closed`) × 4 viewports (`Wide`/`Narrow`/`Landscape`/`Portrait`)**, including active pinned tabs ([07](../07-interaction-and-visual-design.md) §§1–2, §7).

| ID | Verification Dimension & Pass Criteria | Status | Evidence Path (Screenshots / Tree Dump) |
| :--- | :--- | :--- | :--- |
| **A-01** | **4×3×4** All applicable combinations above share one panel and one address bar. Any asymmetric behavior fails. In wide/narrow layouts and portrait/landscape, Lifted must fully show both bars, one pinned row and at least three regular rows. When height permits, verify the default low stop (~2/5 of screen height, respecting this minimum) and the high stop near the opposite safe area. | `[PASS / FAIL / BLOCKED]` | |
| **A-02** | **Progressive Scroll Edge Dissolve & Merged Docked Occlusion**: Tab lists, sidebar, Space strips, and long menus dissolve progressively *only* at edges with remaining overflow content and stay crisp at reached bounds. In **Merged** style, the docked active row acts as the scroll boundary—underlying rows fade out before reaching it and **never bleed or show through**. | `[PASS / FAIL / BLOCKED]` | |
| **A-03** | **Truly Stationary Pinned Tiles**: Pinned tiles sit adjacent to the address bar and remain strictly fixed while normal tabs scroll; bottom address bar gravitates the list downward without ever reversing tab order. | `[PASS / FAIL / BLOCKED]` | |
| **A-04** | **Safe areas and floating capsule** Top chrome clears cutouts, Dynamic Island, the status bar and the window control island. On a real device, test <https://xuzhunzhi.github.io> in all four combinations of portrait/landscape and top/bottom address bar. Keep page content and fixed bars clear at both edges. Verify transparent Edge-to-Edge behind the capsule and status bar with no solid bands, identical bottom margins across all four states and equal left, right and bottom margins in portrait. In landscape, clear only cutouts on the sidebar’s side. Update insets once per settled state, never per frame. The keyboard must leave the address bar and visible suggestions clear. | `[PASS / FAIL / BLOCKED]` | |
| **A-05** | **Constant Font Size Under Narrow Width & Scroll-Minimized Content Parity**: Narrowing the sidebar or top/bottom address bar keeps font size strictly constant and applies width truncation/fade only. Font size shrinks **solely** in the scroll-minimized capsule, which displays the **exact same short-address text** as the resting state without shortening or rewriting. | `[PASS / FAIL / BLOCKED]` | |
| **A-06** | **Short-Address Format & Harmonious Merged Two-Line Alignment**: Outside editing, tabs and address bars display concise **short addresses** rather than raw full URLs (full URL expands only on edit). `Separate` centers the short address; `Merged` active two-line rows align **title and short address harmoniously along the same leading axis**. | `[PASS / FAIL / BLOCKED]` | |
| **A-07** | **Native Platform Chrome, Full-Canvas/HIG Icons & macOS Native Rounded Window**: Matches [06](../06-packaging-assets-and-verification.md) §1 & [07](../07-interaction-and-visual-design.md) §7—specifically **macOS optically calibrated icon & full-canvas iOS icon (zero double-margin shrinkage) plus pure native rounded macOS window corners (zero rectangular backing or double border)**; page background extends beneath macOS sidebar & iPhone Duo rail with zero empty band while content respects insets; Windows uses rounded-rectangle address bar in every state + full `24/32/48` unplated high-DPI taskbar icons; Android uses pure Material 3 Expressive tonal surfaces. | `[PASS / FAIL / BLOCKED]` | |

---

## Matrix B — Multi-Input & 120Hz Motion Fidelity (Screen Recording Mandatory)

> [!WARNING]
> **Static screenshots are invalid for Matrix B.** Every row requires real-device or real-simulator video capture + extracted frame inspection ([06](../06-packaging-assets-and-verification.md) §3, [07](../07-interaction-and-visual-design.md) §§3–5, §8).
> **Full-Refresh Zero-Frame-Drop Hard Redline**: Across all platforms, **every frontend interaction and gesture animation** (sidebar open/close/resize, Lifted panel vertical drag, Space & tab paging, scroll shrink, window island) **must run at near-full target display refresh rate** (near **120fps** on 120Hz devices, near **60fps** on 60Hz devices; devices maintaining 120Hz even in Low Power Mode must likewise never drop frames), with **zero synchronous layout reflows, main-thread software snapshots, or blocking I/O on animation hot paths**. Record P95/P99 frame times on physical target devices including Release builds (e.g. Android `adb shell dumpsys gfxinfo <package> framestats`) and report headroom against the frame budget (`1000 ms / refresh rate in Hz`); frame drops or zero flagship headroom fail Matrix B.

| ID | Verification Dimension & Pass Criteria | Status | Video & Frame Evidence Path |
| :--- | :--- | :--- | :--- |
| **B-01** | **4-Input Coverage (`Touch` / `Mouse` / `Precision Trackpad` / `Notched Wheel`)**: Switching between touch and pointer updates tab close-button visibility immediately; blank sidebar area never moves the window and switches Spaces with every input; the window moves only by its island, buttons included, by mouse and by touch ([07](../07-interaction-and-visual-design.md) §7.2); notched wheel steps exactly 1 Space per notch while trackpad scrubs continuously. *(On macOS touch devices where automation cannot inject direct touch, mark **`HUMAN-GATE`** and block merge until verified on physical touchscreen.)* | `[PASS / FAIL / BLOCKED / HUMAN-GATE]` | |
| **B-02** | **Lifted travel** In portrait and landscape, test both narrow layouts and wide layouts with the sidebar closed. Drag vertically or scroll with two fingers on the address bar. Where height permits, move smoothly from A-01's default low stop (~2/5, minimum one pinned + three regular rows and both bars) to the high stop and back. Opening, reversing mid-gesture and closing track 1:1 without jumps or white flashes. Back and More stay still. Never cover the whole page. Close one-handed without starting at a screen edge. | `[PASS / FAIL / BLOCKED]` | |
| **B-03** | **Sidebar Edge Pull Overrides All Back Gestures**: Desktop reveal target is generous and **not glued solely to the 1px OS resize border**. Across all four platforms, **whenever a sidebar interaction mode exists, pulling out the sidebar from its physical edge handle segment strictly takes priority over and overrides both OS edge-back and webpage/WebView edge-back gestures** (Windows touch, Android Predictive Back, iOS/macOS WebKit back swipe), returning edge-back outside the handle segment or when no sidebar mode exists. Reverse without lifting mid-drag. Drag the wide sidebar back in and pull it out again in one continuous gesture. | `[PASS / FAIL / BLOCKED]` | |
| **B-04** | **Continuous Horizontal Capsule ↔ Vertical Rail Transformation**: Crossing the width hysteresis threshold morphs via one interruptible progress—**zero cross-fade, zero land-then-turn two-step**; **macOS traffic lights and outer sidebar edge stay locked to the exact same pixel**; **`Forward` appearing/disappearing never shifts Space items**; **tab-list content moves monotonically in one direction only**. | `[PASS / FAIL / BLOCKED]` | |
| **B-05** | **Continuous Space Strip & Rapid Consecutive Swipes**: With $\ge 10$ Spaces, horizontal and vertical strips scrub smoothly via touch, trackpad, and wheel in lockstep with the tab list; $\ge 3$ rapid flicks (<150ms apart) and mid-air reversals (~80–120ms) never drop input or lock up; deep-scrolled pages (`scrollY >> 0`) never jump to top during tab swipes. Start horizontal Space swipes on a **regular tab row**, both at the top and after scrolling the list at least 300 px. Capture mid-swipe frames showing the Merged active row translating with its page and the main web view switching in sync. | `[PASS / FAIL / BLOCKED]` | |
| **B-06** | **Jitter-Free Scroll Minimize & Restore**: Rapidly scrolling web pages down and up shrinks and restores the address capsule monotonically with **zero text reflow twitching, baseline bounce, or threshold oscillation**. Measure the capsule’s **outer width**. It must be narrower when minimized than at rest. | `[PASS / FAIL / BLOCKED]` | |
| **B-07** | **Zero-Lag Merged List Scrolling & Overscroll Elastic Coupling**: Rapidly scrolling the tab list in **Merged** style keeps the docked active two-line address row and edge-dissolve mask locked in frame-accurate sync—zero trailing lag, detachment, or under-row flicker. When the list (sidebar or Lifted panel) reaches either scroll end or is too short to scroll, overscroll translates the Merged active row elastically in lockstep with the other tab rows—never frozen or detached. | `[PASS / FAIL / BLOCKED]` | |
| **B-08** | **Platform-Native Modal / Sheet Transitions**: Opening and dismissing `History`, `Downloads`, `Extensions`, and `Settings` dialogs/sheets uses authentic first-party platform transition physics (Fluent / Liquid Glass / Material 3 Expressive)—zero abrupt pop-in or crude custom backdrops. | `[PASS / FAIL / BLOCKED]` | |

---

## Matrix C — End-to-End Real-Device Functional Hard Links & Kill List

All rows must be executed on the packaged app through authentic OS entry points over a live network ([05](../05-devtools-local-files-and-pwa.md), [06](../06-packaging-assets-and-verification.md) §§2, 4, 5).

| ID | Verification Dimension & Pass Criteria | Status | Evidence Path (Video / Logs / Captures) |
| :--- | :--- | :--- | :--- |
| **C-01** | **Live Complex Sites (`bing.com` & `github.com`)**: Loads over live network with **zero white/black flash**; tapping links, IME text input, scrolling, back/forward history, and `adblock-rust` filtering work cleanly in **both portrait and landscape**. | `[PASS / FAIL / BLOCKED]` | |
| **C-02** | **Authentic `Dark Reader` Litmus Test**: Real unmodified **Dark Reader** renders complete dark mode on `bing.com` & `github.com`; opening the **Dark Reader Popup** allows live interactive toggling/tuning; **cold-restarting the app preserves dark rendering and permissions with `0` repeated permission prompts**. | `[PASS / FAIL / BLOCKED]` | |
| **C-03** | **Real Binary File Download**: Triggering a real file download lands the complete file cleanly on disk with accurate Downloads list status and **never triggers a false `Frame load interrupted` / navigation-error page**. | `[PASS / FAIL / BLOCKED]` | |
| **C-04** | **Direct Local File Opening (`Open With` / Share / `file://`)**: Opening local `.html`/media/documents from **outside the container** via OS **Open With**, **System Share Sheet**, and address bar **`file://`** renders directly in one step with zero mandatory folder-authorization detours. | `[PASS / FAIL / BLOCKED]` | |
| **C-05** | **Embedded DevTools Live Inspection**: Clicking **Developer Tools** opens the split-pane/drawer inspector with working **DOM (Elements)** inspection, **Console** evaluation, and **Network** request waterfall (on Android, closing the drawer immediately resets `WebContentsDebugging` to `false`). | `[PASS / FAIL / BLOCKED]` | |
| **C-06** | **Standalone PWA Install & Cold OS-Entry Launch**: Installing a site as a Web App and cold-launching it from the external OS entry point (Start Menu/Desktop `.lnk`, `~/Applications` launcher, Android pinned shortcut, iOS Shortcuts Home Screen icon) while the main browser is terminated opens a **frameless standalone window** with crisp icons and independent OS task identity. | `[PASS / FAIL / BLOCKED]` | |
| **C-07** | **Kill List Zero Residue**: Full UI walk + static/binary gate scripts confirm **`0` deprecated local-project menus/banners** (`Authorize Local Projects`, `Authorize Parent Folder`, `本地文件与项目`), **`0` text-character pseudo-icons**, **`0` dead no-op menu items/buttons**, and **`0` `[STORE-GATE]` symbol leaks** (`_WK*`, `install_extension_package`, `Cr24`, remote CRX URLs) in `STORE_COMPLIANT` artifacts. | `[PASS / FAIL / BLOCKED]` | |
| **C-08** | **Idle and process recovery** After a long idle period, sleep/wake or network reconnection, navigation must work. Verify automatic recovery after unexpected termination of either the WebContent or network process. On both ends, TLS and network failures must show a native error with a retry action. Silent failures are forbidden. | `[PASS / FAIL / BLOCKED]` | |

---

## Coordinator Adversarial Interrogation Sign-Off (Mandatory Before Merge)

1. **Untested Blind Spots**: Which posture combinations, input peripherals, or OS entry paths were `BLOCKED` or skipped, and why?
2. **Physical Kill List Eradication**: Did the platform `verify-*` gate pass with `0` source and binary matches, verified against a clean build?
3. **End-to-End Hard Evidence**: Are real video frames (`B-01`–`B-08`), cold-restart / out-of-container proofs (`C-02`–`C-06`) and recovery evidence (`C-08`) archived and linked above?
