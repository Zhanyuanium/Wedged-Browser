> **Language**: English | [简体中文](./zh-CN/03-responsive-ux-and-motion.md) · [Docs Index](./00-index.md)

# 03 — Responsive UX Paradigm & 120Hz Spring Motion Standards

## 1. Unified Wide / Narrow Responsive Paradigm

`Wedged` rejects fragmented "desktop vs. mobile" product mental models. Every platform shares **one unified width-breakpoint responsive architecture**—shrinking a desktop window on Windows or macOS seamlessly morphs into the narrow capsule layout, while an iPad or foldable in landscape presents the wide sidebar layout.

```mermaid
flowchart LR
    Wide["Wide Mode (Desktop / Tablet Landscape): Zen/Arc Sidebar + 100% Pure Web Canvas"]
    Narrow["Narrow Mode (Phone / Narrow Desktop Window): Top Progressive Blur + Safari-Compact 3-Segment Bottom Bar"]
    Drawer["Tab Panel (Same Object as the Wide Sidebar)"]

    Wide <-->|"Window Resize / Rotation (Zero WebView Teardown)"| Narrow
    Narrow <-->|"1:1 Vertical Scrub on Capsule"| Drawer
    Wide <-->|"Sidebar Closed: Same Vertical Scrub"| Drawer
    Narrow -->|"1:1 Horizontal Scrub on Capsule"| SwitchTab["Live Dual-Viewport Tab Pan"]
    Drawer -->|"1:1 Horizontal Swipe Inside Drawer"| SwitchSpace["Continuous Space Paging"]
```

### Wide Mode (Broad Window / Landscape)
- **Zero-Chrome Edge-to-Edge Frameless Window**: The web viewport reaches 100% flush to the top window edge with **no persistent title bar of any kind**. Window controls form a **translucent floating island that is completely hidden at rest**: Minimize / Maximize / Close at the top right on Windows, and the traffic lights at the top left on macOS while the sidebar is hidden. The island glides in when the pointer reaches that corner's edge hotzone or a finger pulls inward from it, and withdraws shortly after the pointer leaves, after a short delay following a touch reveal, or on a tap elsewhere. Both platforms share the same behavior and timing. The island is also the only drag region of the window; its layout, and the permanent capsule that replaces it in narrow windows with a top address bar, are defined in [07](./07-interaction-and-visual-design.md) §7.2.
- **Zen / Arc Pure Sidebar**: Consolidates the Omni-Bar, Spaces switcher, Pinned Tabs icon grid, and hierarchical vertical tab tree into a clean left sidebar (collapsible to edge hover). The sidebar contains **no window drag region**, so drag and passthrough rectangles never need recomputing when its content changes; swipes on its blank areas switch Spaces ([07](./07-interaction-and-visual-design.md) §5).
- Horizontal two-finger trackpad scroll or touch drag **over the sidebar** continuously pans real adjacent Spaces side-by-side (never a threshold-triggered instant swap).
- **With the sidebar closed, Wide Mode uses the Narrow Mode group and gestures** described below, centered at a limited width. Pulling the capsule lifts the same panel object that docks as the sidebar; a separate wide popover is prohibited ([07](./07-interaction-and-visual-design.md) §1).
- Sidebar layout, the horizontal capsules / vertical rail and menu contents are defined in **[07 — Interaction & Visual Design Standard](./07-interaction-and-visual-design.md)**.

### Narrow Mode (iOS Safari Compact Paradigm — Phone & Narrowed Desktop Window)
Benchmarked directly against the **iOS Safari compact paradigm**, Narrow Mode pairs minimal chrome footprint with full safe-area respect:
- **Top Progressive Blur & Bottom 3-Segment Bar**: A subtle **top progressive-blur safe-area scrim** preserves status-bar legibility without an opaque header, while the bottom floating zone adopts a **`Back — Address Capsule — More` three-segment structure**. The address capsule can also be placed at the top; the toolbar then stays at the bottom ([07](./07-interaction-and-visual-design.md) §2).
- **Top/Bottom Safe-Area & Web Bottom-Bar Clearance**: Both top and bottom zones must respect OS safe areas and coordinate viewport bottom clearance so fixed webpage bottom toolbars/controls are never obstructed (without violating §3.3's ban on per-frame WebView layout-height mutation).
- **Four Orthogonal Continuous Interactions**:
  1. **Horizontal Scrub on Capsule (Shared Progress, Separate Distances)**: 1:1 continuous finger/trackpad pan across adjacent tabs. The page and the `Prev / Current / Next` capsules are driven by **one progress value**, but the page travels a full `viewportWidth + gap` while capsules travel only **within their own slot**, squashing at its edges with contents kept centered. The difference in distance creates the layered parallax. Never reuse a single snap-back capsule. **Continuing to swipe left past the rightmost tab naturally reveals and creates a new tab.**
  2. **Vertical Pull on Capsule (Capsule Becomes the Panel's Address Bar)**: 1:1 continuous drag where **the capsule itself moves and widens into the address bar of the tab panel**—a separate bar by default, or the active tab row in the *Merged into tab* style. Never leave a detached capsule behind while popping up an unrelated sheet, and always keep part of the page visible beside the panel.
  3. **Horizontal Swipe Inside Open Tab List / Spaces Strip**: 1:1 continuous multi-pane paging across **Spaces**.
  4. **Webpage Vertical Scroll (Minimalist Capsule Collapse)**: Scrolling down smoothly hides the flanking **Back** and **More** buttons and shrinks the center bar into an ultra-compact minimal address capsule pixel-for-pixel (smaller type, never a shortened address)—driven by a **single deduplicated scroll signal** clamped to `[0, maxScrollY]` (filtering top/bottom rubber-band overscroll), gated by a **~12pt/dip direction-reversal hysteresis deadzone**, and smoothed by a **critically-damped follower**.

### Unified Menu Information Architecture & First-Party Native Visual Contract
- **Unified Menu Trunk + Controlled Platform Tail**: Primary functional menus—especially the **More Menu**—share a canonical four-platform main trunk defined semantically by the Rust core, allowing only a small, controlled tail slot for platform-specific items. Menu contents are defined in [07](./07-interaction-and-visual-design.md) §6.
- **Strict First-Party Design Guidelines**: Under the shared information architecture, each platform shell must strictly implement its OS's contemporary first-party visual language—**Windows Fluent Design**, **Android Material 3 Expressive**, and **Apple Liquid Glass**. Crude, custom-drawn non-native UI chrome is strictly forbidden. Android may additionally offer optional skins within the limits of [07](./07-interaction-and-visual-design.md) §7.1; Material 3 Expressive remains the default.

### Single Unified Address Bar Identity (Four Continuous Morph States)
Splitting the address bar into separate unrelated widgets (e.g., a detached floating command modal that looks foreign to the sidebar bar and bottom capsule) is **strictly prohibited**. Across all platforms, the address bar is **one single continuous visual object** morphing smoothly across four states:
1. **`WideDocked`**: Resting in the left sidebar, at the top or bottom according to the user's preference, or as the active tab row in the *Merged into tab* style.
2. **`WideFocused`**: On click or `Ctrl+L` / `Cmd+L`, the same bar **expands in place** toward the page into an editable input bar—never flying to the window center—and unfolds ranked suggestions on the side with room (below a top bar, above a bottom bar); dismissing/committing returns it to its origin slot.
3. **`NarrowCapsule`**: The floating capsule, also used by Wide Mode while the sidebar is closed. Resizing across the wide/narrow breakpoint smoothly transitions the same address bar object between its wide sidebar anchor and the floating capsule anchor.
4. **`NarrowFocused`**: Tapping the capsule or pressing `Ctrl+L` **expands it in place into a full-width editable input bar**, moving only as far as needed to clear the soft keyboard—smoothly hiding the flanking **Back** / **More** buttons—while ranked suggestions unfold directly above a bottom bar or below a top bar; dismissing/committing collapses it back into its capsule.
- **Continuous Resize & Zero-Reflow Suggestion Rule**: During continuous window resizing across the breakpoint (especially in focused input states), **update the target anchor continuously while preserving active spring velocity**—never reset spring velocity to zero on every resize tick. Suggestion lists must reveal/flip sides via pure GPU compositor transforms (`Opacity`, `Scale`, `Translation`) rather than mutating layout `MaxHeight` per frame.

---

## 2. 120Hz Interactive Spring Physics Redline

- **STRICT PROHIBITION (The "Firefox Mobile Anti-Pattern")**: Threshold-triggered canned animations—where dragging past $X$ pixels fires a fixed-duration, non-reversible tween switch—are **categorically banned**.
- **Full-Refresh Zero-Frame-Drop Hard Redline**: Across all four platforms, **every frontend interaction and gesture animation**—sidebar open/close and live width resize, Lifted panel vertical drag, Space and tab paging, scroll-minimize collapse/restore, and window island reveal/hide—**must sustain near-full target display refresh rate** (near **120fps** on 120Hz displays, near **60fps** on 60Hz displays; devices maintaining 120Hz even under Low Power Mode must likewise exhibit zero frame drops). Triggering synchronous layout reflows, main-thread software snapshot captures, or blocking I/O / FFI calls on any animation hot path is **strictly forbidden**.
- **Mandatory Motion Standard**: Every gesture across both touchscreens and desktop precision trackpads—specifically macOS `NSEvent.hasPreciseScrollingDeltas` (`began` / `changed` / `ended` / `momentumPhase` streams) and Windows DirectManipulation wired directly into `Microsoft.UI.Composition.Interactions.InteractionTracker` (`CapableTouchpadOnly` for precision touchpads, strictly prohibiting raw `PointerWheelChanged` + timer hacks that cause uninterruptible jitter and overspeed)—must enforce:
  1. **1:1 Continuous Progress Binding**: Every sub-pixel of finger or trackpad delta translates the target layer on the exact same frame.
  2. **Mid-Flight Interruptibility & High-Speed Repeat Swiping**: Track the active spring's target (`flightTarget ∈ {-1, 0, +1}`). Grabbing or reversing mid-flight (`target == 0` or opposite direction) immediately re-anchors at the exact current visual progress with zero jump; initiating another rapid swipe in the **same direction** while heading to `±1` must **synchronously commit the pending `±1` switch on the same frame, rebind the new `Prev / Current / Next` set, and inherit the remaining visual offset (`progress - target`)** so rapid consecutive flicks never drop inputs or hit a wall.
  3. **True Initial Velocity Projection**: Release velocity ($\text{px/s}$) feeds directly into a critically/slightly under-damped physical spring solver to decide target snap point and travel duration naturally.
- **Gesture State Machine Engineering Redlines**:
  - **Root-Coordinate Input Decoupling**: Always read pointer deltas in a **stationary parent/stage coordinate space**—never read local deltas from a visual element that is simultaneously translating or scaling (eliminates coordinate feedback oscillation).
  - **Never Disable Source Hit-Testing Mid-Gesture**: Never flip `IsHitTestVisible` / `userInteractionEnabled` on the active drag source while a pointer or spring is in flight; route `Released`, `Canceled`, and `CaptureLost` identically into spring settle so mid-air freezes are mathematically impossible.
  - **Clean Input Channel Separation**: Keep touch/mouse drag, precision trackpad DirectManipulation, and notched mouse wheels on strictly separated channels; on Windows `InteractionTracker`, **never call `TryUpdatePosition(Zero)` during `InertiaStateEntered`** (it blocks rapid re-touch interruption—track incremental `_position - _origin` instead).

---

## 3. Four Low-Level Compositing & Gesture Engineering Mandates

### 3.1 Zero-Teardown WebView Persistence & Live-Viewport Panning
When resizing a desktop window across the wide/narrow breakpoint, unfolding a foldable, or rotating a device, the native WebView host container (`Visual` / `NSView` / `UIView` / pooled `AndroidView` host) **must never unmount, recreate, or reset its backing surface**. Active video playback, IME text composition focus, WebRTC streams, and DevTools sessions must survive uninterrupted while only outer navigation chrome anchors re-layout around it.
- **Zero Content-Jump Horizontal Swipe**: During horizontal tab panning, **translate the live active WebView container directly** as the current page so scroll offsets and live animations never jump to a stale screenshot. Neighboring (`Prev` / `Next`) preview snapshots must refresh via debounced captures after scroll settle, viewport resize, and right before tab detach, and render strictly with aspect-preserving top-aligned cropping (`UniformToFill` / `aspectFill` top-left)—**never** `Stretch="Fill"` distortion.

### 3.2 First-Party Materials & Compositor Quirks
- **Windows (WinUI 3)**: Must host WebView2 via windowless **`CoreWebView2CompositionController`** (eliminating HWND Airspace occlusion) so the floating capsule and sidebar render true **In-App `AcrylicBrush`** (live-blurring the moving webpage underneath), clipped via `CompositionGeometricClip` (`CompositionRoundedRectangleGeometry`) for zero-aliasing DWM hardware rounded corners.
- **macOS & iOS (SwiftUI + AppKit/UIKit)**: Apply native **Liquid Glass (`.glassEffect()`)** strictly to floating chrome controls (capsule, sidebar overlay, drawers)—never wrap the WebView content layer itself in glass modifiers. **Verified macOS Anti-Flicker Redline**: Any `NSHostingView` hosting SwiftUI sidebar/chrome layers **must set `sizingOptions = []`** to prevent AppKit–SwiftUI intrinsic-size feedback loops that cause violent flickering during live sidebar divider resizing.
- **Android (Jetpack Compose)**: Standardize all spatial and deformative springs on **Material 3 Expressive** `MotionScheme.expressive()` with `graphicsLayer` transforms, and use M3 **tonal surfaces** for floating chrome—do not imitate glass with backdrop blur. Optional skins follow [07](./07-interaction-and-visual-design.md) §7.1.

### 3.3 Zero-Latency Native Scroll Coupling & Frozen WebView Height
- **Lethal Reflow Redline**: Neither webpage scroll-shrinking of the bottom capsule nor mobile soft-keyboard (`WindowInsets.ime`) transitions may **ever mutate the WebView's layout height frame-by-frame**. Resizing viewport height per frame triggers catastrophic CSS `100vh`/`100dvh` reflows, layout thrashing, and jank. The capsule must live purely as a floating GPU overlay driven strictly by transform matrices (`Translation`, `Scale`, `Alpha`).
- **Direct Native Scroll Sources (No Async JSON JS `onscroll` Bridges)**:
  - **iOS**: Observe `webView.scrollView` directly (`UIScrollViewDelegate` + `panGestureRecognizer`).
  - **macOS**: Hook WebKit's underlying `enclosingScrollView` bounds notifications + `NSEvent` scroll phase deltas.
  - **Android**: Subclass `WebView` as **`NestedScrollWebView : NestedScrollingChild3`**, pumping touch scroll deltas synchronously within the same frame into Compose's `NestedScrollConnection`.
  - **Windows**: Couple `CoreWebView2CompositionController` pointer/wheel input directly to `InteractionTracker` on the compositor thread, corrected by lightweight binary offset sync rather than asynchronous stringified JSON `PostWebMessage`.

### 3.4 Orthogonal Spatial Hit-Test Zones
To achieve zero gesture conflicts between `Wedged` chrome, OS system navigation, and web DOM content:
- Position bottom-anchored floating chrome strictly **above** the OS bottom Safe Area / Gesture Inset with breathing clearance.
- **Confine tab-scrubbing (horizontal) and panel-pulling (vertical) hit-test bounds to the capsule**. The scroll-minimized capsule keeps a full-size touch target that may exceed its visible outline, extended only **away** from the OS gesture area:
  - **Bottom-most screen edge**: Reserved 100% for the OS Home Indicator swipe-home / app-switcher gesture.
  - **Left & right screen edges (`24pt` inset) & Sidebar Pull-Out Override Rule**: Across all four platforms, **whenever a sidebar interaction mode exists, pulling out the sidebar from its physical edge handle segment must take priority over and override both OS system edge-back and webpage/WebView edge-back gestures** (covering Windows touch edge-back, Android Predictive Back `OnBackInvokedCallback`, and iOS/macOS WebKit interactive back swipe). Outside the handle segment—or when no sidebar mode exists—the `24pt` screen edges return 100% to OS and webpage edge-back gestures.
  - **Entire central webpage viewport**: Horizontal swipes pass 100% unintercepted to web DOM carousels, tables, canvases, and `<pre><code>` blocks.
