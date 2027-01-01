namespace Wedged.WinUI.Contracts;

/// <summary>
/// Headless Rust Core facade consumed by the WinUI 3 thin shell and WebView2 service layer.
/// Never invoke any method here inside a 120Hz animation/gesture frame callback; emit discrete
/// CommitEvents only once gestures settle.
/// </summary>
public interface IWedgedCoreService : IDisposable
{
    event Action<BrowserViewModel>? StateChanged;

    BrowserViewModel GetViewModel();

    // Spaces
    BrowserViewModel CreateSpace(string name, string iconGlyph = "\uE774", string accentHex = "#4CC2FF");
    BrowserViewModel SwitchSpace(string spaceId);
    BrowserViewModel DeleteSpace(string spaceId);

    // Tabs (Isomorphic Tree + Pinned Grid)
    TabNodeSnapshot OpenTab(string url, string? spaceId = null, string? parentTabId = null, bool activate = true, bool pinned = false);
    BrowserViewModel ActivateTab(string tabId);
    BrowserViewModel CloseTab(string tabId);
    BrowserViewModel TogglePinTab(string tabId);
    BrowserViewModel MoveTab(string tabId, string targetSpaceId, string? newParentTabId, int targetIndex);
    BrowserViewModel UpdateTabNavigation(
        string tabId,
        string url,
        string title,
        string? faviconUrl,
        bool isLoading,
        bool canGoBack,
        bool canGoForward,
        bool isAudible = false
    );

    // 3-Tier Memory Squeeze Policy
    BrowserViewModel SetTabMemoryTier(string tabId, TabMemoryTier tier);
    void SaveTabHistorySnapshot(string tabId, NavigationHistorySnapshot snapshot);
    NavigationHistorySnapshot? GetTabHistorySnapshot(string tabId);
    IReadOnlyList<(string TabId, TabMemoryTier TargetTier)> EvaluateMemoryPolicyTick(long nowUnixMs);

    // Neutral Semantic UI Projections
    IReadOnlyList<OmniBarSuggestion> QueryOmniBar(string query, int limit = 10);
    ChromeMenus GetChromeMenus(ChromeContext context);
    string? ReadFavicon(string url);
    string? ResolveFavicon(string url, string[] candidates);
    string? SaveFavicon(string url, byte[] bytes, string? source);
    IReadOnlyList<SettingDescriptor> GetSettings();
    BrowserViewModel UpdateSetting(string key, string value);
    IReadOnlyList<ContextMenuItem> GetTabContextMenu(string tabId);

    // Native adblock-rust
    AdblockCheckResult CheckAdblockUrl(string requestUrl, string sourceUrl, string resourceType);
    CosmeticFilterResult GetCosmeticFilters(string pageUrl);
    BrowserViewModel RecordBlockedRequest(string tabId, string pageUrl);
    BrowserViewModel ToggleSiteAllowlist(string host);
    BrowserViewModel SetAdblockEnabled(bool enabled);

    // Extensions (Rust CRX3 Unpack & Sanitize)
    InstalledExtensionInfo InstallExtensionPackage(string sourcePath, string extensionsRootDir);
    BrowserViewModel SetExtensionEnabled(string extensionId, bool enabled);
    BrowserViewModel RemoveExtension(string extensionId);

    // Virtual origins for local files
    LocalProjectInfo RegisterLocalProject(string folderPath, string entryRelativePath = "index.html");

    // PWA Manifest & Icon Synthesis
    PwaAppInfo PreparePwaInstall(PwaManifestCandidate candidate, string iconsRootDir);
    BrowserViewModel UpdatePwaShortcutPath(string pwaId, string shortcutPath);
    IReadOnlyList<PwaAppInfo> ListPwaApps();

    // Sync Diagnostics
    string GetSyncStatusJson();
}

public static class WedgedCoreServiceSettingsExtensions
{
    public static (AddressBarStyle Style, AddressBarPosition Position) GetAddressBarPreferences(this IWedgedCoreService service) =>
        AddressBarSettings.ReadFrom(service.GetSettings());
}

/// <summary>
/// Canonical local file path and <c>file://</c> URI parser shared across the shell,
/// single-instance activation router, and core bridges (pure .NET, Native AOT safe).
/// </summary>
public static class LocalFileUri
{
    public static bool IsFileUri(string? url) =>
        !string.IsNullOrWhiteSpace(url) &&
        Uri.TryCreate(url, UriKind.Absolute, out var uri) &&
        uri.IsFile;

    public static bool TryNormalize(string? rawInput, out string fileUri)
    {
        fileUri = string.Empty;
        if (string.IsNullOrWhiteSpace(rawInput))
        {
            return false;
        }

        var trimmed = StripMatchingQuotes(rawInput.Trim());
        if (trimmed.Length == 0)
        {
            return false;
        }

        if (trimmed[0] == '%' && trimmed.IndexOf('%', 1) > 1)
        {
            var expanded = Environment.ExpandEnvironmentVariables(trimmed);
            if (!string.Equals(expanded, trimmed, StringComparison.Ordinal))
            {
                trimmed = expanded;
            }
        }

        if (trimmed.StartsWith("file:", StringComparison.OrdinalIgnoreCase))
        {
            var candidate = trimmed;
            if (candidate.Length >= 9 &&
                candidate.StartsWith("file://", StringComparison.OrdinalIgnoreCase) &&
                char.IsAsciiLetter(candidate[7]) &&
                candidate[8] == ':')
            {
                candidate = "file:///" + candidate[7..];
            }

            if (Uri.TryCreate(candidate, UriKind.Absolute, out var parsed) &&
                parsed.IsFile &&
                !string.IsNullOrWhiteSpace(parsed.LocalPath))
            {
                fileUri = parsed.AbsoluteUri;
                return true;
            }

            return false;
        }

        var isDrivePath = trimmed.Length >= 2 &&
                          char.IsAsciiLetter(trimmed[0]) &&
                          trimmed[1] == ':' &&
                          (trimmed.Length == 2 || trimmed[2] is '\\' or '/');
        var isUncPath = trimmed.StartsWith(@"\\", StringComparison.Ordinal) &&
                        trimmed.Length > 2 &&
                        trimmed[2] != '\\';

        if (!isDrivePath && !isUncPath)
        {
            return false;
        }

        if (isDrivePath && trimmed.Length == 2)
        {
            trimmed += '\\';
        }

        var suffix = string.Empty;
        var pathPart = trimmed;
        if (!File.Exists(trimmed) && !Directory.Exists(trimmed))
        {
            var suffixIndex = trimmed.IndexOfAny(['?', '#']);
            if (suffixIndex > 2)
            {
                pathPart = trimmed[..suffixIndex];
                suffix = trimmed[suffixIndex..];
            }
        }

        try
        {
            var fullPath = Path.GetFullPath(pathPart);
            if (Directory.Exists(fullPath) && !Path.EndsInDirectorySeparator(fullPath))
            {
                fullPath += Path.DirectorySeparatorChar;
            }

            var uri = new Uri(fullPath);
            if (!uri.IsFile)
            {
                return false;
            }

            fileUri = string.IsNullOrEmpty(suffix) ? uri.AbsoluteUri : uri.AbsoluteUri + suffix;
            return true;
        }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException or UriFormatException)
        {
            return false;
        }
    }

    public static string GetDisplayTitle(string? url)
    {
        if (string.IsNullOrWhiteSpace(url))
        {
            return Controls.WedgedStrings.Get("file.openLocal");
        }

        if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.IsFile)
        {
            var localPath = uri.LocalPath;
            var trimmed = Path.TrimEndingDirectorySeparator(localPath);
            var name = Path.GetFileName(trimmed);
            if (!string.IsNullOrWhiteSpace(name))
            {
                return name;
            }

            if (!string.IsNullOrWhiteSpace(localPath))
            {
                return localPath;
            }
        }

        return url;
    }

    private static string StripMatchingQuotes(string value)
    {
        if (value.Length >= 2 &&
            ((value[0] == '"' && value[^1] == '"') ||
             (value[0] == '\'' && value[^1] == '\'')))
        {
            return value[1..^1].Trim();
        }

        return value;
    }
}
