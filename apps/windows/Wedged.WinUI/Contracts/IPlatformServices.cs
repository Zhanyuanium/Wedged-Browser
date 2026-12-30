using Microsoft.UI.Xaml;

namespace Wedged.WinUI.Contracts;

/// <summary>
/// Manages the global CoreWebView2Environment, zero-teardown visual slot,
/// CoreWebView2CompositionController pool, 3-tier memory squeeze, and native scroll coupling.
/// </summary>
public interface IWebViewHostService : IAsyncDisposable
{
    /// <summary>
    /// Single persistent WinUI host element that MUST NEVER be torn down across wide/narrow breakpoint transitions.
    /// </summary>
    UIElement PersistentViewportHost { get; }

    /// <summary>
    /// Fired on UI/compositor updates when the active webpage scrolls vertically.
    /// (deltaY, scrollTopY). Drives floating bottom capsule continuous shrink without changing WebView height.
    /// </summary>
    event Action<double, double>? ActiveViewportScrollChanged;

    /// <summary>
    /// Fired when a webpage requests opening a popup / new tab.
    /// </summary>
    event Action<string, string?>? NewTabRequested;

    /// <summary>
    /// Fired when the active page exposes a Web App Manifest (PWA installable signal).
    /// </summary>
    event Action<string, PwaManifestCandidate?>? PwaManifestDetected;

    Task InitializeAsync(Window hostWindow);
    Task ActivateTabAsync(string tabId, string url);
    Task NavigateActiveAsync(string url);
    Task GoBackAsync();
    Task GoForwardAsync();
    Task<NavigationHistorySnapshot?> GetLiveNavigationHistoryAsync();
    Task<bool> NavigateToHistoryIndexAsync(int entryIndex);
    Task ReloadAsync();
    Task StopAsync();
    Task SuspendTabAsync(string tabId);
    Task DisposeTabAsync(string tabId);
    Task CloseTabAsync(string tabId);
    void SetViewportCornerRadius(float radiusDip);
    Task<PwaManifestCandidate?> ProbeActivePageManifestAsync();
    /// <summary>Explicit installs can also use the active HTTP(S) page without a manifest.</summary>
    Task<PwaManifestCandidate?> BuildInstallCandidateForActivePageAsync();
    Task<byte[]?> CaptureTabPreviewPngAsync(string tabId);
    byte[]? GetCachedTabPreviewPng(string tabId);
    string? GetDevToolsPortFilePath();
    string? GetActiveTabUrl();
    long GetEstimatedPrivateMemoryBytes();
    Task<int> FindInPageAsync(string query, bool forward = true, bool matchCase = false);
    Task ClearFindInPageAsync();
    void OpenDownloadsUi();
    /// <summary>Layout insets reserve document space. Fixed insets track the settled toolbar positions.</summary>
    Task SetChromeClearanceAsync(double topLayoutDip, double topFixedDip, double bottomLayoutDip, double bottomFixedDip);
    Task SetTopChromeClearanceAsync(double topClearanceDip);
    Task SetBottomChromeClearanceAsync(double bottomClearanceDip);
}

/// <summary>
/// Manages WebView2 native CRX3 extension loading, Prelude Shim real tabId routing, and Flyout Popup hosting.
/// </summary>
public interface IExtensionHostService
{
    Task<InstalledExtensionInfo?> PickAndInstallExtensionAsync(Window hostWindow);
    Task<InstalledExtensionInfo?> PickAndInstallExtensionFolderAsync(Window hostWindow);
    Task<InstalledExtensionInfo> InstallExtensionFromPathAsync(string packageOrFolderPath);
    Task SetExtensionEnabledAsync(string extensionId, bool enabled);
    Task RemoveExtensionAsync(string extensionId);
    Task<UIElement?> CreateExtensionPopupElementAsync(string extensionId, double width = 380, double height = 520);
    IReadOnlyDictionary<string, int> GetMappedChromiumTabIds();
}

/// <summary>
/// Split-pane embedded DevTools powered by loopback CDP (--remote-debugging-port=0).
/// NEVER uses OpenDevToolsWindow() + Win32 SetParent.
/// </summary>
public interface IDevToolsService
{
    UIElement DevToolsHostElement { get; }
    bool IsOpen { get; }
    event Action<bool>? OpenStateChanged;
    Task OpenForTabAsync(string tabId);
    Task CloseAsync();
}

/// <summary>
/// CORS-free local multi-file HTML project loader via SetVirtualHostNameToFolderMapping.
/// NEVER loads local projects via raw file://.
/// </summary>
public interface ILocalProjectService
{
    Task<LocalProjectInfo> MountAndOpenFolderAsync(string folderPath, string entryRelativePath = "index.html");
}

/// <summary>
/// Windows PWA installation (.ico + .lnk + AppUserModelID) and foreground native Toast bridge.
/// </summary>
public interface IPwaService
{
    Task<PwaAppInfo?> InstallCurrentPageAsPwaAsync(Window hostWindow);
    Task<PwaAppInfo> InstallPwaAsync(PwaManifestCandidate candidate);
    Task LaunchPwaWindowAsync(PwaAppInfo app);
    void ShowForegroundToast(string title, string body, string? originHost = null);
}

public interface IPlatformServiceRegistry
{
    IWebViewHostService WebViewHost { get; }
    IExtensionHostService Extensions { get; }
    IDevToolsService DevTools { get; }
    ILocalProjectService LocalProjects { get; }
    IPwaService Pwa { get; }
}
