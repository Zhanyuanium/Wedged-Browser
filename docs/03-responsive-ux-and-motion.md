> **Language**: English | [简体中文](./zh-CN/03-responsive-ux-and-motion.md) · [Docs Index](./00-index.md)

# 03 — Responsive UX Paradigm & 120Hz Spring Motion Standards

## 1. Unified Wide / Narrow Responsive Paradigm

`Wedged` rejects fragmented "desktop vs. mobile" product mental models. Every platform shares **one unified width-breakpoint responsive architecture**—shrinking a desktop window on Windows or macOS seamlessly morphs into the narrow capsule layout, while an iPad or foldable in landscape presents the wide sidebar layout.

```mermaid
flowchart LR
    Wide["Wide Mode (Desktop / Tablet Landscape): Zen/Arc Sidebar + 100% Pure Web Canvas"]
    Narrow["Narrow Mode (Phone Portrait / Narrow Desktop Window): Floating Bottom Glass Capsule"]
    Drawer["Pull-Up Vertical Tab Drawer (100% Isomorphic Tab Tree with Wide Sidebar)"]

    Wide <-->|"Window Resize / Rotation (Zero WebView Teardown)"| Narrow
    Narrow <-->|"1:1 Pull-Up Scrub on Capsule"| Drawer
    Narrow -->|"1:1 Horizontal Scrub on Capsule"| SwitchTab["Live Dual-Viewport Tab Pan"]
    Drawer -->|"1:1 Horizontal Swipe Inside Drawer"| SwitchSpace["Continuous Space Paging"]
```

### Wide Mode (Broad Window / Landscape)
- **Zen / Arc Pure Sidebar**: Consolidates the Omni-Bar, Spaces switcher, Pinned Tabs icon grid, and hierarchical vertical tab tree into a clean left sidebar (collapsible to edge hover), leaving the right pane as a **100% distraction-free web viewport**.
- Horizontal two-finger trackpad scroll or touch drag across the sidebar continuously scrubs between **Spaces**.

### Narrow Mode (Phone Portrait / Narrowed Desktop Window)
An iPhone Safari-caliber minimalist **Floating Bottom Translucent Capsule** driven by four orthogonal continuous gestures:
1. **Horizontal Scrub on Capsule**: 1:1 continuous finger/trackpad pan across adjacent tabs (live neighboring viewport or full-res GPU snapshot translates in lockstep).
2. **Pull Up on Capsule**: 1:1 continuous drag pulling out the vertical tab drawer—**backed by the exact same isomorphic `Space -> Pinned Grid -> Tab Tree` data structure as the wide sidebar** (zero duplicate mobile-only tab model).
3. **Horizontal Swipe Inside Open Tab Drawer**: 1:1 continuous paging across **Spaces**.
4. **Webpage Vertical Scroll**: The floating capsule continuously scales down and simplifies pixel-for-pixel with downward document scroll, expanding smoothly on reverse scroll.

---

## 2. 120Hz Interactive Spring Physics Redline

- **STRICT PROHIBITION (The "Firefox Mobile Anti-Pattern")**: Threshold-triggered canned animations—where dragging past $X$ pixels fires a fixed-duration, non-reversible tween switch—are **categorically banned**.
- **Mandatory Motion Standard**: Every gesture across both touchscreens and desktop precision trackpads—specifically macOS `NSEvent.hasPreciseScrollingDeltas` (`began` / `changed` / `ended` / `momentumPhase` streams) and Windows DirectManipulation wired directly into `Microsoft.UI.Composition.Interactions.InteractionTracker`—must enforce:
  1. **1:1 Continuous Progress Binding**: Every sub-pixel of finger or trackpad delta translates the target layer on the exact same frame.
  2. **Mid-Flight Interruptibility**: Grabbing or reversing a settling element mid-animation immediately re-anchors tracking with zero jump.
  3. **True Initial Velocity Projection**: Release velocity ($\text{px/s}$) feeds directly into a critically/slightly under-damped physical spring solver to decide target snap point and travel duration naturally.

---

## 3. Four Low-Level Compositing & Gesture Engineering Mandates

### 3.1 Zero-Teardown WebView Persistence Across Breakpoints
When resizing a desktop window across the wide/narrow breakpoint, unfolding a foldable, or rotating a device, the native WebView host container (`Visual` / `NSView` / `UIView` / pooled `AndroidView` host) **must never unmount, recreate, or reset its backing surface**. Active video playback, IME text composition focus, WebRTC streams, and DevTools sessions must survive uninterrupted while only outer navigation chrome anchors re-layout around it.

### 3.2 First-Party Materials & Compositor Quirks
- **Windows (WinUI 3)**: Must host WebView2 via windowless **`CoreWebView2CompositionController`** (eliminating HWND Airspace occlusion) so the floating capsule and sidebar render true **In-App `AcrylicBrush`** (live-blurring the moving webpage underneath), clipped via `CompositionGeometricClip` (`CompositionRoundedRectangleGeometry`) for zero-aliasing DWM hardware rounded corners.
- **macOS & iOS (SwiftUI + AppKit/UIKit)**: Apply native **Liquid Glass (`.glassEffect()`)** strictly to floating chrome controls (capsule, sidebar overlay, drawers)—never wrap the WebView content layer itself in glass modifiers. **Verified macOS Anti-Flicker Redline**: Any `NSHostingView` hosting SwiftUI sidebar/chrome layers **must set `sizingOptions = []`** to prevent AppKit–SwiftUI intrinsic-size feedback loops that cause violent flickering during live sidebar divider resizing.
- **Android (Jetpack Compose)**: Standardize all spatial and deformative springs on **Material 3 Expressive** `MotionScheme.expressive()`, pairing `graphicsLayer` transforms with hardware `RenderEffect` backdrop blur on the floating capsule.

### 3.3 Zero-Latency Native Scroll Coupling & Frozen WebView Height
- **Lethal Reflow Redline**: Neither webpage scroll-shrinking of the bottom capsule nor mobile soft-keyboard (`WindowInsets.ime`) transitions may **ever mutate the WebView's layout height frame-by-frame**. Resizing viewport height per frame triggers catastrophic CSS `100vh`/`100dvh` reflows, layout thrashing, and jank. The capsule must live purely as a floating GPU overlay driven strictly by transform matrices (`Translation`, `Scale`, `Alpha`).
- **Direct Native Scroll Sources (No Async JSON JS `onscroll` Bridges)**:
  - **iOS**: Observe `webView.scrollView` directly (`UIScrollViewDelegate` + `panGestureRecognizer`).
  - **macOS**: Hook WebKit's underlying `enclosingScrollView` bounds notifications + `NSEvent` scroll phase deltas.
  - **Android**: Subclass `WebView` as **`NestedScrollWebView : NestedScrollingChild3`**, pumping touch scroll deltas synchronously within the same frame into Compose's `NestedScrollConnection`.
  - **Windows**: Couple `CoreWebView2CompositionController` pointer/wheel input directly to `InteractionTracker` on the compositor thread, corrected by lightweight binary offset sync rather than asynchronous stringified JSON `PostWebMessage`.

### 3.4 Orthogonal Spatial Hit-Test Zones
To achieve zero gesture conflicts between `Wedged` chrome, OS system navigation, and web DOM content:
- Position the floating bottom capsule strictly **above** the OS bottom Safe Area / Gesture Inset with breathing clearance.
- **Confine tab-scrubbing (horizontal) and drawer-pulling (vertical) hit-test bounds 100% strictly to the physical pill geometry of the bottom capsule**:
  - **Bottom-most screen edge**: Reserved 100% for the OS Home Indicator swipe-home / app-switcher gesture.
  - **Left & right screen edges (`24pt` inset)**: Reserved 100% for OS Predictive Back (`OnBackInvokedCallback` on Android 17+ / interactive edge history swipe on iOS).
  - **Entire central webpage viewport**: Horizontal swipes pass 100% unintercepted to web DOM carousels, tables, canvases, and `<pre><code>` blocks.
