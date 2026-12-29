> **Language**: English | [简体中文](./zh-CN/07-interaction-and-visual-design.md) · [Docs Index](./00-index.md)

# 07 — Interaction & Visual Design Standard

This is the frozen design of the browser chrome on all four platforms. It defines structure, behavior and acceptance. Physics, scroll coupling and compositing rules stay in [03](./03-responsive-ux-and-motion.md).

**Reference prototype**: [`design/one-panel-prototype.html`](./design/one-panel-prototype.html). Open it in any browser; it needs no network. It is normative for structure, gesture meaning and motion choreography. Its colors, blur and exact pixel values are web approximations: build the real thing from native controls and tokens.

---

## 1. One Panel, Two Widths

The wide sidebar and the narrow tab list are **the same object**: same content, same order, same row design, same gestures. Only the way it opens differs.

| | Wide | Narrow |
| :--- | :--- | :--- |
| **Opens by** | Sliding in from the side; the edge handle resizes, collapses and reopens it | Pulling the address capsule away from its screen edge |
| **Page while open** | Beside the panel | Still visible as a strip on the far side of the panel |
| **Closes by** | Edge handle, shortcut or menu | Tapping the visible page, dragging the panel handle back, dragging the merged address row back, or choosing a tab |

- The narrow panel **must never cover the whole page**, and closing it must never require a drag that starts at a screen edge.
- The panel has no top button row and no shield button. Its only parts are the address bar, pinned tiles, tab tree, New Tab row and toolbar.
- Pinned tiles sit next to the address bar. With the address bar at the bottom, the list also gravitates to the bottom; tab order never reverses.

## 2. Address Bar

### 2.1 Two user preferences
Both are stored in the shared core settings and apply to wide and narrow alike.

| Preference | Values |
| :--- | :--- |
| **Address bar style** | **Separate** (default) · **Merged into tab** |
| **Address bar position** | **Bottom** (default) · **Top**. The horizontal toolbar stays at the bottom in both cases |

- **Separate**: the address bar shows only the address; the list shows only titles, with the active row highlighted.
- **Merged into tab**: the active row *is* the address bar and shows title plus address on two lines. It docks to the list edge instead of scrolling out of view. When the panel is closed, the same object becomes the address capsule.
- **Pinned tabs in Merged style**: a pinned tile has no row, so opening one unfolds a temporary active row next to its tile. The row disappears when the user returns to a normal tab. In Separate style the tile is simply highlighted.

### 2.2 One object in every state
- Height, corner radius and material stay constant between resting, docked and editing. Only position and width change. The two exceptions are the scroll-minimized capsule and the two-line merged row.
- An **address is centered; a title is leading-aligned**. While editing, the text moves to the leading edge.
- Reload is inside the bar at its trailing end and becomes Clear/Cancel while editing.
- An insecure site turns the address red **and** replaces the site icon with a warning mark, so the state never depends on color alone.
- **Editing expands in place** toward the page. The bar never flies to the center of the window. Bar and suggestions move together, by the smallest distance that keeps both clear of the keyboard and safe areas.

### 2.3 Capsule motion
- **Tab swipe**: page and capsule share one progress value but not one distance. The page travels a full page width; capsules travel only the width of their own slot and never leave it. Neighboring capsules squash against the slot edges, and their contents stay centered, cropping evenly on both sides. Back and More stay still.
- Swiping past the last tab creates a new tab. An active pinned tab sits at the head of the swipe sequence; other pinned tabs are not part of it.
- **Scroll-minimized**: flanking buttons disappear and the capsule shrinks to a quiet address label. Reduce the type size; do not shorten the address.

## 3. Toolbar

| Form | When | Layout |
| :--- | :--- | :--- |
| **Horizontal** | Default | Back · Spaces · More, along the bottom of the panel |
| **Vertical** | The user drags the sidebar wide, or the device reserves a side strip (iPhone Duo) | A full-height column: Back · Forward · Spaces · More. A wide window becomes three clean columns: toolbar, list, page |

- The switch is automatic, with hysteresis so it cannot flicker (reference: vertical from 350, back to horizontal below 325). It is not a user setting.
- **Forward** is a separate button in the vertical toolbar, present only while forward navigation is possible. In the horizontal toolbar it is in Back's long-press / right-click menu, which also lists history.
- **Transformation, never a cross-fade**: Back rises first; the Spaces strip folds from right to left into the selected Space while More follows its edge; the same square then unfolds from bottom to top, and the address bar settles last. The sequence is one interruptible progress value and runs exactly in reverse.
- **The sidebar is one continuous surface**: its outer edge never moves during the transformation. The vertical toolbar is a zone inside it that the list makes room for, not a second panel appearing beside it.
- **iPhone Duo**: the vertical toolbar lives in the system side strip below the camera and status area, and the address capsule has the page edge to itself. Follow the system safe area for the side; never hard-code left or right.

## 4. Space Switcher

- The selected Space stays in a fixed central lens and the strip moves beneath it, so any number of Spaces fits without squeezing.
- The strip and the tab list are bound to the same progress: dragging either one moves both. **Content follows the finger** in both places.
- A drag on the strip may cross several Spaces; a swipe on the list moves one at a time. The last item creates a Space.
- **Pointer input is mandatory in both orientations**: a precision touchpad scrubs continuously and settles when the gesture ends; a notched wheel moves exactly one Space per notch.
- The vertical strip shows full names when all of them fit. Otherwise the entire strip switches to Space icons or initials; it never truncates a name.

## 5. Gesture Meaning

| Gesture | Panel closed | Panel open |
| :--- | :--- | :--- |
| Horizontal swipe on the address bar | Switch tab | Switch Space |
| Horizontal swipe on the list | — | Switch Space |
| Vertical drag on the address bar (narrow) | Open the panel | Close the panel |
| Tap on the address bar | Edit (restore first if minimized) | Edit |
| Long press / right-click on the address bar | Page menu | Page menu |

- **Blank sidebar area is divided by input, not by region**: mouse drag moves the window; touch and precision touchpad swipes switch Spaces. If a platform's native caption region cannot pass touchpad input through, limit Space swipes there to the list and strip.
- **Close buttons follow the current input, not the platform**: always visible for touch, revealed on hover for a pointer. The latest input decides, because Macs can have touch and iPads can have mice.
- The minimized capsule keeps a full-size touch target, extended away from the system gesture area.

## 6. Menus

One rule decides placement: **actions on this page belong to the address bar; actions on the browser belong to More.** An action has one home.

| Menu | Shared trunk |
| :--- | :--- |
| **Page menu** (address bar) | Share · Copy Link · Pin Tab ▏ Find in Page · Content Blocking · Extensions · Install as Web App ▏ Developer Tools |
| **More** | This Page › ▏ Private Window · History · Downloads ▏ Open / Close Tab List · Settings |

- **This Page ›** opens the page menu, so nothing depends on discovering a long press.
- Platform tails are allowed only for actions that exist on that platform, such as New Window on desktop.
- Unavailable actions are omitted or disabled according to platform convention. Never ship an entry that does nothing.

## 7. Platform Appearance

Structure is shared; material, shape, type, icons and controls are native.

| Platform | Standard |
| :--- | :--- |
| **Windows** | Fluent Design. Mica for the panel, Acrylic for floating chrome, standard list selection with the accent indicator, Fluent corner radii. **The address bar is a rounded rectangle in every state, not a capsule.** Caption buttons follow [03](./03-responsive-ux-and-motion.md) §1 |
| **macOS** | Liquid Glass. The sidebar floats and the page background continues beneath it. Window controls are the **native traffic lights at the top left**: beside a top address bar, on their own row otherwise, and at the head of the vertical toolbar. **They stay on the same pixel while the toolbar transforms.** With the sidebar hidden they are hidden too, and return as a floating glass island at that same spot, mirroring the Windows caption island ([03](./03-responsive-ux-and-motion.md) §1) |
| **iOS / iPadOS** | Liquid Glass capsules with a top progressive blur |
| **Android** | Material 3 Expressive tonal surfaces, shapes and motion. Do not imitate glass |

- Use platform icon sets and controls. Text characters must not stand in for icons.
- **Page background extends, page content avoids**: beneath the macOS sidebar and the iPhone Duo side strip, the page background fills to the window edge while content respects the inset. Where the web engine cannot extend it, extend the page edge outward by mirroring and blurring. Never leave an empty band.
- **Scrolling edges dissolve**: wherever chrome content scrolls or pages past a boundary (tab lists, the sidebar, both Space strips, long menus), it fades out progressively and is never cut by a hard line. The effect appears only on sides that still have content and grows with the distance scrolled, so a list at its end is fully legible. Each platform chooses its own treatment, such as a progressive blur or an alpha fade (reference depth: 24).
- **The window control island never covers a top address bar**: the bar gives way on that side and stays centered whenever there is room.
- The page's own bottom controls must stay clear of the chrome. Update that clearance once per settled state, never per frame.

## 8. Acceptance

Verify on real devices, in addition to the gates in [06](./06-packaging-assets-and-verification.md):

1. All four combinations of address bar style and position work in both wide and narrow layouts, including an active pinned tab.
2. Frame-by-frame video of the toolbar transformation shows no cross-fade, no jump at the hand-over and no overlap with the address bar, in both directions and when interrupted. The sidebar's outer edge and the macOS traffic lights stay on the same pixel throughout.
3. During a tab swipe, no capsule leaves its slot, and its contents stay centered in every frame.
4. The narrow panel can be closed one-handed without starting at a screen edge.
5. With the keyboard open, the address bar and all visible suggestions are unobstructed.
6. With 10 or more Spaces, both strips work by touch, touchpad and notched wheel.
7. Every scrolling region dissolves at an edge that has more content and is crisp at an edge that does not, including during a Space swipe.
8. The window control island on Windows and macOS works by pointer and by touch pull, and stays hidden otherwise.
9. Switching between touch and pointer on the same device updates close buttons immediately.
10. On iPhone Duo, both displays show no empty side band, and page content never sits beneath the toolbar.
