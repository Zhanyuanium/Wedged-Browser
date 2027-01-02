> **Language**: English | [简体中文](./zh-CN/07-interaction-and-visual-design.md) · [Docs Index](./00-index.md)

# 07 — Interaction & Visual Design Standard

This is the frozen design of the browser chrome on all four platforms. It defines structure, behavior and acceptance. Physics, scroll coupling and compositing rules stay in [03](./03-responsive-ux-and-motion.md).

**Reference prototype**: [`design/one-panel-prototype.html`](./design/one-panel-prototype.html). Open it in any browser; it needs no network. It is normative for structure, gesture meaning and motion choreography. Its colors, blur and exact pixel values are web approximations: build the real thing from native controls and tokens.

---

## 1. One Panel, Two Poses

The sidebar and the tab list are **the same object**: same content, same order, same row design, same gestures. It has two poses, and only one instance may ever exist.

| | Docked | Lifted |
| :--- | :--- | :--- |
| **Where** | Wide layout only, at the side | Narrow layout, and the wide layout while the sidebar is closed |
| **Opens by** | Edge handle, shortcut or menu | Pulling the address capsule away from its screen edge, or scrolling on it with two fingers |
| **Page while open** | Beside the panel | Still visible around the panel |
| **Closes by** | Edge handle, shortcut or menu | Tapping the visible page, dragging the panel handle back, dragging the merged address row back, or choosing a tab |

- **A wide window without its sidebar behaves exactly like the narrow layout**: same Back · address · More group, same capsule, same swipes, same scroll-minimizing. The group is centered with a limited width (reference: 420), and so is the lifted panel, which rises around it. Back and More do not move while the panel is pulled.
- **Never build a second panel for the wide layout, nor fork top vs. bottom chrome.** Wide/narrow poses and top/bottom address bar placements vary **only** in geometric anchors and layout direction—never duplicate render trees, edge-dissolve masks, scroll-minimize state machines, or menu logic. Any "works on one side, broken on the other" defect is an architectural violation. Showing the sidebar while the panel is lifted moves the same object to the side, keeping its Space, scroll position and running velocity. **If the sidebar is wide enough for the rail, the panel lands directly in the rail layout**: moving, making room and turning the toolbar share one progress. Landing first and turning afterwards is not acceptable.
- **Lifted height** follows one rule in wide and narrow layouts, portrait and landscape. Even on a phone in landscape, the open panel must fully show the address bar, toolbar, one row of pinned tabs and at least three regular tab rows. When height permits, it opens at the **low stop** for one-handed use, about 2/5 of screen height but never below this minimum. Drag farther from the originating edge to the **high stop** near the opposite safe-area boundary. Travel between stops must be smooth in both directions. Where the two would nearly coincide, as on a phone in landscape, only the high stop remains.
- The lifted panel **must never cover the whole page**, and closing it must never require a drag that starts at a screen edge.
- The panel has no top button row and no shield button. Its only parts are the address bar, pinned tiles, tab tree, New Tab row and toolbar.
- Pinned tiles sit next to the address bar. With the address bar at the bottom, the list also gravitates to the bottom; tab order never reverses.

## 2. Address Bar

### 2.1 Two user preferences
Both are stored in the shared core settings and apply to wide and narrow alike.

| Preference | Values |
| :--- | :--- |
| **Address bar style** | **Separate** (default) · **Merged into tab** |
| **Address bar position** | **Bottom** (default) · **Top**. The horizontal toolbar stays at the bottom in both cases, including the wide layout without its sidebar |

- **Separate**: the address bar shows only the address; the list shows only titles, with the active row highlighted.
- **Merged into tab**: the active row *is* the address bar and shows title plus address on two lines. It docks to the list edge instead of scrolling out of view, and **while docked it is the scrolling edge**: rows dissolve before they reach it and never show through it. **Overscroll elastic coupling**: whenever the tab list (in the sidebar or Lifted panel) scrolls to its boundary or has insufficient content height to scroll and enters rubber-band overscroll, **the Merged active tab row must slide elastically in lockstep with the other tab rows**—never remaining frozen or detaching. When the panel is closed, the same object becomes the address capsule.
- **Pinned tabs in Merged style**: a pinned tile has no row, so opening one unfolds a temporary active row next to its tile. The row disappears when the user returns to a normal tab. In Separate style the tile is simply highlighted.

### 2.2 One object in every state
- Height, corner radius and material stay constant between resting, docked and editing. Only position and width change. The two exceptions are the scroll-minimized capsule and the two-line merged row.
- **Short-address display & harmonious alignment invariant**: Outside editing, tabs and the address bar always display a concise **short address** (host/concise origin rather than the full URL; the full URL expands only while editing). In **Separate** style, the address is centered and tab-list titles are leading-aligned. In **Merged into tab** style, **the title and the short address share one harmonious leading alignment axis** inside the active two-line row—never pair a leading-aligned title with a centered address line. While editing, text aligns to the leading edge.
- **Constant font size on width constraint**: When a sidebar, top, or bottom address bar runs short of horizontal width in its normal state, **keep the font size strictly unchanged and apply width truncation / edge fade only**—never dynamically shrink type size to fit narrow width. Type size shrinks **exclusively** in the scroll-minimized capsule state.
- Reload is inside the bar at its trailing end and becomes Clear/Cancel while editing.
- An insecure site turns the address red **and** replaces the site icon with a warning mark, so the state never depends on color alone.
- **Editing expands in place** toward the page. The bar never flies to the center of the window. Bar and suggestions move together, by the smallest distance that keeps both clear of the keyboard and safe areas.

### 2.3 Capsule motion
- **Tab swipe**: page and capsule share one progress value but not one distance. The page travels a full page width; capsules travel only the width of their own slot and never leave it. Neighboring capsules squash against the slot edges, and their contents stay centered, cropping evenly on both sides. Back and More stay still.
- Swiping past the last tab creates a new tab. An active pinned tab sits at the head of the swipe sequence; other pinned tabs are not part of it.
- **Scroll-minimized**: flanking buttons disappear and the capsule shrinks to a quiet address label. **Only this state reduces the type size**; it displays the exact same short address as the resting state and never further shortens or rewrites the address text.

## 3. Toolbar

| Form | When | Layout |
| :--- | :--- | :--- |
| **Horizontal: capsules** | Default | Back · Spaces · More, floating along the bottom of the panel |
| **Vertical: rail** | The user drags the sidebar wide, or the device reserves a side strip (iPhone Duo) | A full-height rail: Back · Forward · Spaces · More. A wide window becomes three clean columns: toolbar, list, page |

- All four platforms must use one margin value for both address bar positions and orientations. In narrow or portrait layouts, the bottom floating bar (bottom address bar or toolbar with a top address bar) must have **equal left, right and bottom margins**. In landscape or wide layouts with the sidebar collapsed, keep that same bottom margin. Never define separate values per state.
- **Capsules float, the rail is part of the structure.** The rail itself carries the material. **Back, Forward and More keep a visible button shape**, drawn as a light fill without their own blur or shadow. **The Space strip has no shell**: only the selected Space keeps a background, and a pointer reveals one on hover.
- The rail runs the full height of the panel and shares its outer corners. Items are centered in it and wide enough for short Space names (reference: rail 72–84, item 60–68).
- The switch is automatic, with hysteresis so it cannot flicker (reference: vertical from 350, back to horizontal below 325). It is not a user setting.
- **Forward** is a separate button in the vertical toolbar, present only while forward navigation is possible. **Its arrival never moves the Spaces**: only the top edge of the strip gives way, and the selected Space stays at the height it has without Forward. In the horizontal toolbar it is in Back's long-press / right-click menu, which also lists history.
- **Transformation, never a cross-fade**: Back rises first; the Spaces strip folds from right to left into the selected Space while More follows its edge; the same square then unfolds from bottom to top while the strip's shell dissolves into the rail, and the address bar settles last. The sequence is one interruptible progress value and runs exactly in reverse.
- **The sidebar is one continuous surface**: its outer edge never moves during the transformation. The rail is a zone inside it that the list makes room for, not a second panel appearing beside it. List content travels in **one direction only** from its old position to its new one, even though both ends of the list move.
- **iPhone Duo**: the whole system side strip is the rail, with the camera and status area at its head. It lies over the page rather than inside a sidebar, so the page background continues beneath it and its inner edge dissolves progressively instead of ending in a line. The address capsule has the page edge to itself. Follow the system safe area for the side; never hard-code left or right.

## 4. Space Switcher

- The selected Space stays in a fixed central lens and the strip moves beneath it, so any number of Spaces fits without squeezing.
- The strip and the tab list are bound to the same progress: dragging either one moves both. **Content follows the finger** in both places.
- A horizontal list swipe pages continuously through **Prev / Current / Next**. Each Space owns its pinned tabs, scroll position, regular list and, in Merged mode, its edge-docked active row. Entire pages slide in and out 1:1 with the finger. The active row must never stay behind or jump on settle.
- A drag on the strip may cross several Spaces; a swipe on the list moves one at a time. The last item creates a Space.
- **Pointer input is mandatory in both orientations**: a precision touchpad scrubs continuously and settles when the gesture ends; a notched wheel moves exactly one Space per notch.
- The vertical strip shows full names when all of them fit. Otherwise the entire strip switches to Space icons or initials; it never truncates a name.

## 5. Gesture Meaning

| Gesture | Panel closed | Panel open |
| :--- | :--- | :--- |
| Horizontal swipe on the address bar | Switch tab | Switch Space |
| Horizontal swipe on the list | — | Switch Space |
| Vertical drag, or two-finger scroll, on the address bar (not while docked) | Open the lifted panel | Close the lifted panel |
| Tap on the address bar | Edit (restore first if minimized) | Edit |
| Long press / right-click on the address bar | Page menu | Page menu |

- **Sidebar pull-out overrides all back gestures**: Across all four platforms, **whenever a sidebar interaction mode exists, pulling out the sidebar from its physical edge handle segment must take priority over and override both OS edge-back and webpage/WebView edge-back gestures** (Windows touch, Android Predictive Back, iOS/macOS WebKit back swipe); edge-back gestures return outside the handle segment or when no sidebar mode exists.
- **The sidebar never moves the window**, blank areas included. A horizontal drag or swipe there switches Spaces with every kind of input. Windows are moved by the window island only (§7.2).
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
| **Windows** | Fluent Design. Mica for the panel, Acrylic for floating chrome, standard list selection with the accent indicator, Fluent corner radii. The rail uses the same selection style as the tab list, with the indicator in the Space color. **The address bar is a rounded rectangle in every state, not a capsule.** Window controls follow §7.2 |
| **macOS** | Liquid Glass. The sidebar floats and the page background continues beneath it. Its corners are concentric with the window. A hairline separates the rail from the list. Window controls are the **native traffic lights at the top left**, as far from the panel's side as from its top: beside a top address bar, on their own row otherwise, and centered at the head of the rail. **They stay on the same pixel while the toolbar transforms.** With the sidebar hidden they are hidden too, and return in that corner as the window island (§7.2) |
| **iOS / iPadOS** | Liquid Glass capsules with a top progressive blur. The wide iPad layout follows macOS, without the traffic lights |
| **Android** | Material 3 Expressive with the official components. **Expressive must be visible**: several tonal roles, connected list shapes, and shape changes on selection and press. One gray, one corner radius and outlines everywhere do not meet this standard. The rail follows the Material navigation rail and is set apart by tone, not by a line. Do not imitate glass. Other looks are optional skins (§7.1) |

- **One spacing unit, corners from the outside in.** Everything inside a panel or rail uses one unit for its margins and gaps (reference: 8); chrome floating over the page uses two (16), so a control sits on the same line whether docked or floating. A container's radius = the radius of what surrounds it − the margin. The window's own radius belongs to the system and changes between versions, so read it or use the platform's concentric shapes, never a fixed number. Capsules are not part of this chain: their radius is always half their height. A lifted panel touches no window corner, so its radius = capsule radius + margin.
- **Items in a rail share one width and one center line**: buttons, the selected Space and, on macOS, the traffic lights. Left, right, top and bottom margins are equal, and a divider is not counted as margin.
- Use platform icon sets and controls. Text characters must not stand in for icons.
- **Page background extends, page content avoids**: beneath the macOS sidebar and the iPhone Duo side strip, the page background fills to the window edge while content respects the inset. Where the web engine cannot extend it, extend the page edge outward by mirroring and blurring. This is an engine fallback that should look the same, not a design option. Never leave an empty band.
- **Scrolling edges dissolve**: wherever chrome content scrolls or pages past a boundary (tab lists, the sidebar, both Space strips, long menus), it fades out progressively and is never cut by a hard line. The effect appears only on sides that still have content and grows with the distance scrolled, so a list at its end is fully legible. Each platform chooses its own treatment, such as a progressive blur or an alpha fade (reference depth: 24).
- **The window control island never covers a top address bar**: the bar gives way on that side and stays centered whenever there is room.
- In landscape, apply only the safe inset on the sidebar’s own side for a notch, Dynamic Island or camera cutout. A right-side camera leaves the left sidebar at its normal margin. Whenever a sidebar interaction mode exists and is collapsed, pulling from its physical edge handle segment overrides both system and WebView edge-back gestures (§5).
- **Transparent Edge-to-Edge** requires the web page to reach both physical screen edges, top and bottom, and scroll behind the floating capsule and status bar. Never shorten or clip the WebView viewport to create solid safe-area bands.
- The page's own bottom controls must stay clear of the chrome. Update that clearance once per settled state, never per frame.

### 7.1 Android skins

Material 3 Expressive (M3E) is the default. Users may choose another skin in Android settings; other platforms have none.

- **A skin is data, not code**: color, shape, type, material, motion, press feedback and component styling. It adds no vendor UI library and cannot change layout, gestures, menus or wording.
- **M3E is never reduced to a common minimum.** It keeps rendering with the official Material components; other skins restyle the same set of roles: button, switch, choice group, menu, dialog, list row, text field, slider, progress and card.
- Chrome code reads colors, radii and motion only from the active skin. Raw values and per-skin branches in screens are prohibited.
- **Start with M3E and one HyperOS-style skin.** Add others only after both work through the same abstraction without exceptions.
- Loadable skins are configuration files only. An invalid or incompatible file falls back to M3E.
- Skin names must not imply that a vendor made or endorsed them. Do not bundle vendor fonts, icons or other assets without a license.
- Background blur is allowed only where a skin declares it, with an opaque or tonal fallback on devices that cannot render it.

### 7.2 Window island (Windows and macOS)

One floating island holds the window controls and is **the only place that moves the window**. There is no title bar, no extra sidebar row and no other drag region. It is hidden at rest, with one exception below; when it appears and hides is defined in [03](./03-responsive-ux-and-motion.md) §1.

- **The whole island drags, buttons included**: press and move to drag, press and release to click. Buttons respond only once the island has settled. A short handle marks the free part. A finger that pulls the island out and keeps pulling carries the window in the same gesture.
- **Windows: always at the top right**, in the native order Minimize · Maximize · Close with Close outermost, whether the sidebar is open, closed or shows the rail. **It never enters the sidebar, and the sidebar never reacts to it.**
- **macOS: around the traffic lights at the top left.** With the sidebar open the lights stay visible and never move; they stand on the panel itself, **without a second shell**. On approach only the handle appears, and the draggable area is the lights' row, the space beside a top address bar, or the head of the rail. With the sidebar closed the island has its own shell, a capsule concentric with the lights.
- **Standalone web app windows use the same island in the same corner**, with the app name, Back and Reload added.
- Only what the island would cover gives way: a top address bar, or Back in the macOS rail. The selected Space, the tab list, the bottom controls and the page stay still.
- **Exception: a narrow window with a top address bar.** There the top edge already belongs to the address bar, so revealing the island from it would cause mis-hits and clash with pulling the bar down. The controls are instead **a permanent capsule beside the bar**, on the same side and in the same order as the island and without a handle; all of it still drags. The bar gives up exactly that width. The capsule stays in place while the panel is open, leaves with the bar when scrolling minimizes it, returns with it (also when a pointer reaches the edge of that corner), and steps aside while the address is edited. In Merged style the address joins the list when the panel opens, so **the capsule widens to fill the row it leaves**: the controls do not move, all the added space drags the window, and the handle appears in it. Bar and capsule never touch on the way. With a bottom address bar, and in web app windows, the hidden island applies.
- Keep native window behavior: Snap Layouts on Maximize, the system window menu, and double-clicking the free part.

## 8. Acceptance

Verify on real devices via the [Pilot Preflight Checklist](./verification/preflight-checklist.md), in addition to the gates in [06](./06-packaging-assets-and-verification.md):

1. All four combinations of address bar style and position work in both wide and narrow layouts, including an active pinned tab.
2. Frame-by-frame video of the toolbar transformation shows no cross-fade, no jump at the hand-over and no overlap with the address bar, in both directions and when interrupted. The sidebar's outer edge and the macOS traffic lights stay on the same pixel throughout, and list rows never reverse direction.
3. During a tab swipe, no capsule leaves its slot, and its contents stay centered in every frame.
4. In wide and narrow layouts, portrait and landscape, open the lifted panel with one pinned row. The address bar, toolbar and at least three regular rows must be fully visible immediately. Where height permits, verify the default low stop (~2/5, subject to the minimum) and smooth travel to the high stop and back. Close one-handed without starting at a screen edge.
5. With the keyboard open, the address bar and all visible suggestions are unobstructed.
6. With 10 or more Spaces, both strips work by touch, touchpad and notched wheel.
7. Every scrolling region dissolves at an edge that has more content and is crisp at an edge that does not, including during a Space swipe.
8. The window island works by pointer and by touch pull in browser and web app windows, with the sidebar open, closed and showing the rail, and stays hidden otherwise (the macOS lights remain while the sidebar is open). Dragging from a button moves the window without triggering it. On Windows no sidebar element moves when the island appears. In a narrow window with a top address bar, the capsule never overlaps the bar down to the minimum window width, and pulling the bar down opens the panel without moving the window.
9. Switching between touch and pointer on the same device updates close buttons immediately.
10. With the wide sidebar closed, pulling the capsule opens the panel, docking it moves the same panel to the side without a jump and, if the sidebar is wide enough, arrives in the rail layout in one uninterrupted motion. Only one panel exists in the view tree.
11. In Merged style, no row is visible through the active row while it is docked to either edge of the list; when the tab list (sidebar or Lifted panel) overscrolls at either boundary or has too little content to scroll, the Merged active row moves elastically in lockstep with the other tabs and never freezes or detaches.
12. On iPhone Duo, both displays show no empty side band, and page content never sits beneath the rail.
13. When Forward appears or disappears, the selected Space in the rail stays on the same pixel.
14. Narrowing a sidebar or top/bottom address bar keeps type size constant with clean width truncation (shrinking type size solely in the scroll-minimized capsule with identical short-address content), tabs show short addresses rather than raw full URLs, and Merged two-line rows align title and short address harmoniously along the same leading axis.
15. Every Android skin passes the items above in light and dark. Switching skins takes effect immediately, without recreating the WebView or the panel.
