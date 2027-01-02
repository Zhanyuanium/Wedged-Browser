> [!WARNING]
> **ARCHIVED HISTORICAL MVP CONTRACT — SUPERSEDED BY CONSTITUTION [`00`](../00-index.md)–[`07`](../07-interaction-and-visual-design.md)**
> This document is retained strictly as an archive of the initial parallel-worktree MVP split. It has been **superseded by the active Constitution ([`00-index.md`](../00-index.md) through [`07-interaction-and-visual-design.md`](../07-interaction-and-visual-design.md)) and [`verification/preflight-checklist.md`](../verification/preflight-checklist.md)**. **Do NOT implement retired clauses** from this file—such as banning direct `file://` navigation or forcing `ILocalProjectService` / `Authorize Local Project Folder` virtual-host detours onto basic local-file opening (see [`05-devtools-local-files-and-pwa.md`](../05-devtools-local-files-and-pwa.md) §2).

# Windows MVP Parallel Worktree Ownership & Interface Contract

This internal contract coordinates parallel git worktrees for the initial Rust Core + Windows 11 26H2+ MVP.

## Strict File Ownership Boundaries (Zero-Conflict Merge Rules)

1. **`feat/rust-core-sync`** -> Owns `crates/wedged-core/**` ONLY.
2. **`feat/rust-ext-adblock-pwa`** -> Owns `crates/wedged-adblock/**`, `crates/wedged-extensions/**`, `crates/wedged-pwa/**` ONLY.
3. **`feat/winui-responsive-ux`** -> Owns `apps/windows/Wedged.WinUI/Motion/**`, `Controls/**`, `Themes/**`, `MainWindow.xaml(.cs)`, `MainPage.xaml(.cs)`, `App.xaml` ONLY. Do NOT edit `Services/**`, `Windows/**`, `Contracts/**`, or `App.xaml.cs`.
4. **`feat/winui-webview2-pro`** -> Owns `apps/windows/Wedged.WinUI/Services/**`, `Windows/**`, `App.xaml.cs` (startup bootstrap & `--pwa=<id>` routing) ONLY. Do NOT edit `Motion/**`, `Controls/**`, `MainWindow.*`, `MainPage.*`, or `Contracts/**`.
5. **Integration Lead (Main Branch)** -> Owns `Cargo.toml`, `crates/wedged-ffi/**`, `apps/windows/Wedged.WinUI/Bridge/**`, `Contracts/**`, `Wedged.WinUI.csproj`, and final integration + GUI acceptance.

## Frozen Shared Contracts

- C# UI & Services communicate strictly through `apps/windows/Wedged.WinUI/Contracts/`:
  - `CoreModels.cs` (zero-reflection records + `WedgedJsonContext`)
  - `IWedgedCoreService.cs`
  - `IPlatformServices.cs` (`IWebViewHostService`, `IExtensionHostService`, `IDevToolsService`, `ILocalProjectService`, `IPwaService`, `IPlatformServiceRegistry`)
- Rust crates expose clean pure-Rust public APIs consumed by `crates/wedged-ffi` (UniFFI `0.32.2` + `uniffi-bindgen-cs v0.12.1+v0.32.2`).
- Every worktree must obey all hard redlines in `docs/00-index.md` through `docs/05-devtools-local-files-and-pwa.md`:
  - Zero `AUTOINCREMENT` PKs (UUIDv7 + HLC + Fractional Indexing + `sync_oplog` + Tombstone soft deletes).
  - Zero FFI inside 120Hz frame loops; true `InteractionTracker` + spring velocity projection (no threshold-triggered fake animations).
  - Zero WebView2 teardown across wide/narrow breakpoint changes; never change WebView2 layout height per scroll frame.
  - Windows DevTools strictly via `--remote-debugging-port=0` loopback split WebView2 (never `OpenDevToolsWindow()` + `SetParent`, never `--remote-allow-origins=*`).
  - Local projects strictly via `SetVirtualHostNameToFolderMapping` to `https://<folder-hash>.local.wedged.invalid/` (never raw `file://`).
  - Zero runtime reflection in C# (`{x:Bind}`, `[LibraryImport]`, `JsonSerializerContext`) for `.NET 11` Native AOT (`PublishAot=true`).
