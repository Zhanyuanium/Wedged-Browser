> **Language**: English | [简体中文](./zh-CN/02-architecture-and-sync-core.md) · [Docs Index](./00-index.md)

# 02 — Core Architecture, Real-Time Sync Readiness & WebView Lifecycle

## 1. Headless Rust Core (~65%) + Native Thin Shells (~35%)

`Wedged` enforces a strict `Crux`-style **Side-Effect-Free Core** architecture. The Rust core owns all deterministic state transitions, storage, indexing, extension unpacking, content-blocking rules, and neutral semantic UI projections; it never performs raw platform UI rendering or unmediated OS side effects.

```mermaid
flowchart TD
    Shell["Native Thin Shell (~35%: WinUI 3 / SwiftUI+AppKit+UIKit / Compose)"]
    Pool["Native WebView Pool & 120Hz Spring Compositor (Zero FFI in Frame Loop)"]
    Bridge["Zero-Reflection FFI Bridge: facet Byte Models + UniFFI ([LibraryImport] / Swift 6 / K2)"]
    Core["Headless Rust Core (~65%: Crux-Style Pure Reducer)"]
    Store["Local-First Engine: SQLite (WAL + FTS5) + OpLog/CRDT + adblock-rust + CRX Unpacker"]

    Shell <-->|"120Hz Native Direct"| Pool
    Shell -->|"Discrete CommitEvent / Capabilities"| Bridge
    Bridge -->|"ViewModel & Effect Requests"| Shell
    Bridge <--> Core
    Core <--> Store
```

### FFI & Serialization Standards
- **Model Transport (`facet`)**: High-frequency view models, tab-tree snapshots, and omni-bar completions cross FFI as compact, deterministic byte buffers generated via `facet`—zero runtime reflection.
- **Control Plane (`UniFFI`)**: Lifecycle commands and typed capability callbacks use `UniFFI`. On Windows, `uniffi-bindgen-cs` **must** emit modern `[LibraryImport]` P/Invoke stubs so `.NET 11` Native AOT (`PublishAot=true`) links cleanly with zero dynamic marshaling reflection.

---

## 2. Neutral Semantic UI Schema: Golden Zone vs. Forbidden Zone

To share ~65% of logic without degrading into a sluggish cross-platform UI toolkit, agents must respect a razor-sharp boundary:

| Golden Abstraction Zone (Must Share in Rust) | Absolute Forbidden Zone (Hard Redlines) |
| :--- | :--- |
| **Isomorphic Workspace & Tab Tree**: Single canonical `Space -> Pinned Grid -> Hierarchical Tab Node` model driving both wide sidebars and narrow pull-up drawers. | **No Pixel / Layout / Animation DSLs**: Never define `FlexRow`, `Padding`, `CornerRadius`, colors, or `SpringCurve` structs in Rust. Shells map semantic nodes to authentic native controls. |
| **Declarative Settings Schema**: Typed hierarchical setting descriptors (toggles, enums, keybindings, extension options) rendered natively per OS. | **Zero FFI Inside 120Hz Frame Loops**: Dragging, scrubbing, scrolling, and spring settling run 100% on native UI/compositor threads. Shells emit **one** discrete `CommitEvent` to Rust only after a gesture settles. |
| **Context Menu & Command Palette Trees**: Semantic action IDs, accelerator hints, and enabled/checked states. | **No Synchronous Blocking SQLite Calls on UI Thread**: Mutations enqueue asynchronously or write via lock-free WAL pipelines without stalling 8.33ms frame budgets. |
| **Omni-Bar Ranked Suggestions**: FTS5 history, bookmarks, open tabs, bangs, and search completions unified in one ranked stream. | |

---

## 3. Local-First & Real-Time E2EE Sync-Ready Data Mandate

Every user asset (Spaces, Pinned tab trees, active sessions, bookmarks, history, extension configs) writes locally to **`SQLite (WAL + FTS5)`** in 0ms while remaining **100% architecturally ready from Day 1** for real-time / near-real-time end-to-end encrypted (E2EE) streaming sync over WebSocket, WebTransport, or stateless relays:

1. **Globally Unique IDs Only (Zero `AUTOINCREMENT` PKs)**: Local auto-increment integer primary keys are **strictly forbidden** for user-owned entities. Every record must be minted with a **UUIDv7** or **ULID** at creation time.
2. **Hybrid Logical Clocks (HLC)**: Every state mutation records an HLC stamp `(physical_unix_ms, logical_counter, device_node_id)` to guarantee causal ordering across multi-device clock skew.
3. **CRDT / Idempotent OpLog Tree Ordering**: Parent-child tab tree moves and sibling ordering must use **Fractional Indexing** paired with **Move-Tree CRDT / LWW-Element-Set** semantics. Every mutation atomically appends an idempotent encrypted-ready delta to `sync_oplog` alongside materialized SQLite projection tables.
4. **Tombstone Soft Deletes**: Hard `DELETE FROM` on syncable user tables is forbidden. Deletions set `deleted_at_hlc` tombstones so out-of-order multi-device replicas converge without zombie resurrections; background compaction purges aged tombstones only past acknowledged watermarks.

---

## 4. 3-Tier WebView Memory Squeeze State Machine & Verified Redlines

Every tab progresses deterministically through three memory tiers orchestrated by Rust policy and executed by the native shell pool:
**`Active`** (visible / immediate MRU hot pool) $\rightarrow$ **`Suspended`** (timers/media frozen, working set trimmed) $\rightarrow$ **`Serialized / Disposed`** (viewport snapshot + navigation stack persisted to disk, native WebView completely destroyed; seamlessly hydrated on re-focus).

### Platform-Specific Verified Truths & Survival Redlines

- **Windows (`Edge WebView2`)**:
  - Must share a **single global `CoreWebView2Environment`** initialized with `--disable-features=SpareRenderer,SpareRendererForSitePerProcess,BackForwardCache` to eliminate hidden idle renderer bloat.
  - Transitioning to `Suspended` sets `MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Low` and awaits `TrySuspendAsync()`.
  - **Verified Truth**: WebView2 **lacks a native `SaveState` API**. Before disposing a WebView2 instance, the shell **must** invoke CDP `Page.getNavigationHistory` and persist the serialized back/forward stack + scroll offset into Rust SQLite.
- **macOS & iOS (`WKWebView`)**:
  - **Verified Truth**: **`WKProcessPool` is deprecated and completely inert** on modern WebKit—never instantiate or pass it. Process and storage boundaries are governed solely by **`WKWebsiteDataStore`** (default persistent, UUID-scoped profile stores, or `.nonPersistent()` private tabs).
  - Transitioning to `Disposed` captures `webView.interactionState` (`Data`) + snapshot into Rust storage and drops all strong references to `WKWebView`, forcing the OS to immediately reap its `WebContent` process.
- **Android (`System WebView`) — LETHAL SINGLE-PROCESS REDLINE**:
  - **Verified Truth**: All `WebView` instances under the same `Profile` share **one single sandboxed renderer process** (`sandboxed_process`). Keeping 10+ live `WebView` instances guarantees an OOM or OS Low-Memory-Killer strike that triggers `onRenderProcessGone` and kills **every open tab simultaneously**.
  - **Hard Cap Mandate**: The Android shell **must strictly cap live hot `WebView` instances in RAM to $\le 2\text{--}3$** (active tab + immediate previous tab). Every evicted tab must immediately capture a hardware bitmap thumbnail, call **`WebViewCompat.saveState()`** (with explicit byte-budget pruning enabled to stay strictly below Android's **1MB Binder/Bundle transaction crash ceiling**), detach from the view hierarchy, and call `webView.destroy()`.

---

## 5. Window Startup Activation, Clean Shutdown & Session Restoration Redlines

Verified across desktop packaging and real OS launcher flows:
1. **First-Millisecond Window Activation (Respect OS Foreground Handoff)**: Never execute heavy synchronous initialization (FFI library loading, DB migrations, shortcut repair, filter compilation) before showing and activating the initial window—delaying `Activate()` burns the OS launcher's foreground activation token. Never brute-force foreground focus via repeated `SetForegroundWindow` or lingering `TOPMOST` hacks (which trigger OS taskbar flashing and steal focus from user-switched apps); if a system launcher/search overlay (e.g., Windows `SearchHost`) is still completing its dismiss animation, wait politely within a short bounded window ($\le 500\text{ms}$) for clean handoff.
2. **Bounded Shutdown Budget (Zero Zombie Locks)**: Window closing (`Closing` / `Dispose`) **must never** perform unbounded cross-process async waits (such as serial CDP navigation-history fetches across open tabs). Cap shutdown cleanup strictly (e.g., $\le 500\text{ms}$ total budget), dispose native controllers immediately on timeout, and guarantee prompt process exit so zombie processes never lock `UserData` or SQLite profiles on reopen.
3. **Safe Session Hydration**: When restoring persisted tabs on relaunch, never allow an empty string or incomplete `about:blank` navigation snapshot to overwrite a valid persisted tab URL.
