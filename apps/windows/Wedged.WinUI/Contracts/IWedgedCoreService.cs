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
            return "Local File";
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

/// <summary>
/// Lightweight deterministic in-memory fallback used before wedged_ffi.dll is bound
/// so UI/Motion worktrees can run and verify independently.
/// </summary>
public sealed class InMemoryFallbackCoreService : IWedgedCoreService
{
    private readonly object _gate = new();
    private readonly List<SpaceMutable> _spaces = [];
    private readonly Dictionary<string, NavigationHistorySnapshot> _snapshots = new();
    private readonly HashSet<string> _allowlist = new(StringComparer.OrdinalIgnoreCase);
    private readonly List<InstalledExtensionInfo> _extensions = [];
    private readonly List<PwaAppInfo> _pwas = [];
    private readonly List<LocalProjectInfo> _localProjects = [];
    private readonly List<NavigationHistoryEntry> _history = [];
    private readonly Dictionary<string, string> _settings = new()
    {
        [AddressBarSettings.StyleKey] = AddressBarSettings.StyleIndependent,
        [AddressBarSettings.PositionKey] = AddressBarSettings.PositionBottom,
        ["adblock.enabled"] = "true",
        ["memory.suspendAfterSeconds"] = "300",
        ["memory.disposeAfterSeconds"] = "1800",
        ["ux.sidebarCollapsible"] = "true",
        ["ux.searchEngine"] = "https://www.bing.com/search?q={query}",
        ["sync.enabled"] = "false",
    };

    private string _activeSpaceId;
    private string? _activeTabId;
    private long _totalBlocked;
    private long _opCounter;
    private readonly string _deviceNodeId = $"win-{Guid.NewGuid().ToString("N")[..8]}";

    public event Action<BrowserViewModel>? StateChanged;

    public InMemoryFallbackCoreService()
    {
        var mainSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Personal", "\uE774", "#3B82F6", "a0");
        var workSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Work", "\uE821", "#10B981", "a1");
        var devSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Research", "\uE943", "#D97706", "a2");
        var readSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Reading", "\uE736", "#8B5CF6", "a3");
        _spaces.Add(mainSpace);
        _spaces.Add(workSpace);
        _spaces.Add(devSpace);
        _spaces.Add(readSpace);
        _activeSpaceId = mainSpace.Id;

        CreateTabInternal(mainSpace, "https://www.bing.com", "Bing", null, false, true);
        CreateTabInternal(mainSpace, "https://github.com", "GitHub", null, false, true);
        var first = CreateTabInternal(mainSpace, "https://example.com", "Example Domain", null, true, false);
        CreateTabInternal(mainSpace, "https://learn.microsoft.com/en-us/windows/apps/design/", "Fluent Design System", first.Id, false, false);
        CreateTabInternal(mainSpace, "http://neverssl.com", "NeverSSL (Not Secure)", null, false, false);
        CreateTabInternal(workSpace, "https://github.com/microsoft/microsoft-ui-xaml", "WinUI 3 Repository", null, false, false);
        CreateTabInternal(devSpace, "https://www.rust-lang.org", "Rust Programming Language", null, false, false);
        CreateTabInternal(readSpace, "https://en.wikipedia.org", "Wikipedia", null, false, false);
        _activeTabId = first.Id;
    }

    public BrowserViewModel GetViewModel()
    {
        lock (_gate)
        {
            return BuildViewModelLocked();
        }
    }

    public BrowserViewModel CreateSpace(string name, string iconGlyph = "\uE774", string accentHex = "#4CC2FF")
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var space = new SpaceMutable(Guid.NewGuid().ToString("D"), name, iconGlyph, accentHex, $"a{_spaces.Count}");
            _spaces.Add(space);
            _activeSpaceId = space.Id;
            _activeTabId = null;
            _opCounter++;
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel SwitchSpace(string spaceId)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var space = _spaces.FirstOrDefault(s => s.Id == spaceId);
            if (space is not null)
            {
                _activeSpaceId = space.Id;
                var candidate = space.Tabs.FirstOrDefault(t => t.Id == space.LastActiveId) ?? space.Tabs.MaxBy(t => t.LastActiveUnixMs);
                _activeTabId = candidate?.Id;
                _opCounter++;
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel DeleteSpace(string spaceId)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            if (_spaces.Count > 1)
            {
                _spaces.RemoveAll(s => s.Id == spaceId);
                if (_activeSpaceId == spaceId)
                {
                    _activeSpaceId = _spaces[0].Id;
                    _activeTabId = _spaces[0].Tabs.FirstOrDefault()?.Id;
                }
                _opCounter++;
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public TabNodeSnapshot OpenTab(string url, string? spaceId = null, string? parentTabId = null, bool activate = true, bool pinned = false)
    {
        TabNodeSnapshot created;
        BrowserViewModel vm;
        lock (_gate)
        {
            var space = _spaces.FirstOrDefault(s => s.Id == (spaceId ?? _activeSpaceId)) ?? _spaces[0];
            var normalized = NormalizeUrl(url);
            var initialTitle = LocalFileUri.IsFileUri(normalized)
                ? LocalFileUri.GetDisplayTitle(normalized)
                : normalized;
            var tab = CreateTabInternal(space, normalized, initialTitle, parentTabId, activate, pinned);
            if (activate)
            {
                _activeSpaceId = space.Id;
                _activeTabId = tab.Id;
            }
            _opCounter++;
            vm = BuildViewModelLocked();
            created = FindTabSnapshot(vm, tab.Id)!;
        }
        StateChanged?.Invoke(vm);
        return created;
    }

    public BrowserViewModel ActivateTab(string tabId)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            foreach (var s in _spaces)
            {
                var found = s.Tabs.FirstOrDefault(t => t.Id == tabId);
                if (found is not null)
                {
                    _activeSpaceId = s.Id;
                    _activeTabId = found.Id;
                    found.MemoryTier = TabMemoryTier.Active;
                    found.LastActiveUnixMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    break;
                }
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel CloseTab(string tabId)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            foreach (var s in _spaces)
            {
                var idx = s.Tabs.FindIndex(t => t.Id == tabId);
                if (idx >= 0)
                {
                    s.Tabs.RemoveAt(idx);
                    if (_activeTabId == tabId)
                    {
                        _activeTabId = s.Tabs.Count > 0
                            ? s.Tabs[Math.Clamp(idx - 1, 0, s.Tabs.Count - 1)].Id
                            : null;
                    }
                    _opCounter++;
                    break;
                }
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel TogglePinTab(string tabId)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var tab = _spaces.SelectMany(s => s.Tabs).FirstOrDefault(t => t.Id == tabId);
            if (tab is not null)
            {
                tab.IsPinned = !tab.IsPinned;
                _opCounter++;
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel MoveTab(string tabId, string targetSpaceId, string? newParentTabId, int targetIndex)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var dest = _spaces.FirstOrDefault(s => s.Id == targetSpaceId);
            var source = _spaces.FirstOrDefault(s => s.Tabs.Any(t => t.Id == tabId));
            if (dest is not null && source is not null)
            {
                var moving = source.Tabs.First(t => t.Id == tabId);
                source.Tabs.Remove(moving);
                moving.SpaceId = dest.Id;
                moving.ParentTabId = newParentTabId;
                dest.Tabs.Insert(Math.Clamp(targetIndex, 0, dest.Tabs.Count), moving);
                if (_activeTabId == tabId) _activeSpaceId = dest.Id;
                _opCounter++;
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel UpdateTabNavigation(
        string tabId, string url, string title, string? faviconUrl,
        bool isLoading, bool canGoBack, bool canGoForward, bool isAudible = false)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var tab = _spaces.SelectMany(s => s.Tabs).FirstOrDefault(t => t.Id == tabId);
            if (tab is not null)
            {
                var resolvedTitle = string.IsNullOrWhiteSpace(title)
                    ? (LocalFileUri.IsFileUri(url) ? LocalFileUri.GetDisplayTitle(url) : url)
                    : title;
                var recordVisit = !isLoading && (tab.Url != url || tab.IsLoading || tab.Title == tab.Url);
                tab.Url = url;
                tab.Title = resolvedTitle;
                if (faviconUrl is not null) tab.FaviconUrl = faviconUrl;
                tab.IsLoading = isLoading;
                tab.CanGoBack = canGoBack;
                tab.CanGoForward = canGoForward;
                tab.IsAudible = isAudible;
                tab.IsLocalProject = url.Contains(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase);
                if (recordVisit && !string.Equals(url, "about:blank", StringComparison.OrdinalIgnoreCase))
                {
                    _history.RemoveAll(h => string.Equals(h.Url, url, StringComparison.Ordinal));
                    _history.Insert(0, new NavigationHistoryEntry(url, resolvedTitle));
                }
            }
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel SetTabMemoryTier(string tabId, TabMemoryTier tier)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var tab = _spaces.SelectMany(s => s.Tabs).FirstOrDefault(t => t.Id == tabId);
            if (tab is not null) tab.MemoryTier = tier;
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public void SaveTabHistorySnapshot(string tabId, NavigationHistorySnapshot snapshot)
    {
        lock (_gate) { _snapshots[tabId] = snapshot; }
    }

    public NavigationHistorySnapshot? GetTabHistorySnapshot(string tabId)
    {
        lock (_gate) { return _snapshots.TryGetValue(tabId, out var snap) ? snap : null; }
    }

    public IReadOnlyList<(string TabId, TabMemoryTier TargetTier)> EvaluateMemoryPolicyTick(long nowUnixMs) => [];

    public IReadOnlyList<OmniBarSuggestion> QueryOmniBar(string query, int limit = 10)
    {
        var results = new List<OmniBarSuggestion>();
        var trimmed = query.Trim();
        if (string.IsNullOrEmpty(trimmed) || limit <= 0) return results;

        if (LocalFileUri.TryNormalize(trimmed, out var fileUri))
        {
            results.Add(new("nav", OmniBarSuggestionKind.NavigateUrl, fileUri,
                LocalFileUri.GetDisplayTitle(fileUri), fileUri, 100));
        }
        else if (trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                 trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
                 trimmed.StartsWith("about:", StringComparison.OrdinalIgnoreCase) ||
                 (trimmed.Contains('.') && !trimmed.Contains(' ')))
        {
            var normalized = NormalizeUrl(trimmed);
            results.Add(new("nav", OmniBarSuggestionKind.NavigateUrl, normalized, "Open URL", normalized, 100));
        }
        results.Add(new("search", OmniBarSuggestionKind.WebSearch, $"Search \"{trimmed}\"", "Web Search",
            $"https://www.bing.com/search?q={Uri.EscapeDataString(trimmed)}", 50));

        lock (_gate)
        {
            foreach (var tab in _spaces.SelectMany(s => s.Tabs))
            {
                if (tab.Title.Contains(trimmed, StringComparison.OrdinalIgnoreCase) ||
                    tab.Url.Contains(trimmed, StringComparison.OrdinalIgnoreCase))
                {
                    results.Add(new($"tab:{tab.Id}", OmniBarSuggestionKind.OpenTab, tab.Title, tab.Url, tab.Url, 90, tab.Id));
                }
            }
            foreach (var project in _localProjects)
            {
                if (project.DisplayName.Contains(trimmed, StringComparison.OrdinalIgnoreCase) ||
                    project.EntryUrl.Contains(trimmed, StringComparison.OrdinalIgnoreCase))
                {
                    results.Add(new($"project:{project.Id}", OmniBarSuggestionKind.LocalProject,
                        project.DisplayName, project.EntryUrl, project.EntryUrl, 85));
                }
            }
            for (var i = 0; i < _history.Count; i++)
            {
                var entry = _history[i];
                if (entry.Title.Contains(trimmed, StringComparison.OrdinalIgnoreCase) ||
                    entry.Url.Contains(trimmed, StringComparison.OrdinalIgnoreCase))
                {
                    results.Add(new($"history:{i}", OmniBarSuggestionKind.History,
                        entry.Title, entry.Url, entry.Url, 70));
                }
            }
        }
        return results.OrderByDescending(r => r.Score).Take(limit).ToList();
    }

    public IReadOnlyList<SettingDescriptor> GetSettings()
    {
        lock (_gate)
        {
            var styleVal = _settings.GetValueOrDefault(AddressBarSettings.StyleKey, AddressBarSettings.StyleIndependent);
            var posVal = _settings.GetValueOrDefault(AddressBarSettings.PositionKey, AddressBarSettings.PositionBottom);
            return new SettingDescriptor[]
            {
                new(AddressBarSettings.StyleKey, "Interface", "Address bar style", "Keep the address bar separate or merge it into the active tab row.", SettingItemKind.Choice, false, styleVal, new[] { AddressBarSettings.StyleIndependent, AddressBarSettings.StyleIntegrated }),
                new(AddressBarSettings.PositionKey, "Interface", "Address bar position", "Place the address bar at the bottom or top while keeping the horizontal toolbar at the bottom.", SettingItemKind.Choice, false, posVal, new[] { AddressBarSettings.PositionBottom, AddressBarSettings.PositionTop }),
                new("ux.sidebarCollapsible", "Interface", "Auto-hide wide sidebar", "Allow collapsing the left sidebar to maximize web canvas.", SettingItemKind.Toggle, _settings["ux.sidebarCollapsible"] == "true", _settings["ux.sidebarCollapsible"], Array.Empty<string>()),
                new("adblock.enabled", "Privacy & Shield", "Built-in Ad & Tracker Blocker", "Native adblock-rust filtering with zero JS overhead.", SettingItemKind.Toggle, _settings["adblock.enabled"] == "true", _settings["adblock.enabled"], Array.Empty<string>()),
                new("memory.suspendAfterSeconds", "Memory Squeeze", "Suspend idle tabs (seconds)", "Move background WebView2 tabs into low-memory suspended state.", SettingItemKind.Choice, false, _settings["memory.suspendAfterSeconds"], new[] { "60", "300", "900", "1800" }),
                new("sync.enabled", "Sync (E2EE Ready)", "Real-time encrypted sync", "CRDT OpLog & UUIDv7 HLC storage is active locally; relay sync ready.", SettingItemKind.Toggle, _settings["sync.enabled"] == "true", _settings["sync.enabled"], Array.Empty<string>()),
            };
        }
    }

    public BrowserViewModel UpdateSetting(string key, string value)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            _settings[key] = AddressBarSettings.NormalizeValue(key, value);
            _opCounter++;
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public IReadOnlyList<ContextMenuItem> GetTabContextMenu(string tabId) => new ContextMenuItem[]
    {
        new("tab.pin", "Pin / Unpin Tab", "Ctrl+Shift+P", "\uE718", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.move", "Move to Space", null, null, true, false, false, GetMoveTargets(tabId)),
        new("tab.duplicate", "Duplicate Tab", null, "\uE8C8", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.suspend", "Suspend Tab Now (Free RAM)", null, "\uE708", true, false, false, Array.Empty<ContextMenuItem>()),
        new("sep1", "", null, null, false, false, true, Array.Empty<ContextMenuItem>()),
        new("tab.devtools", "Inspect in Split DevTools", "F12", "\uEC7A", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.close", "Close Tab", "Ctrl+W", "\uE711", true, false, false, Array.Empty<ContextMenuItem>()),
    };

    private ContextMenuItem[] GetMoveTargets(string tabId)
    {
        lock (_gate)
        {
            return _spaces.Where(s => s.Tabs.All(t => t.Id != tabId))
                .Select(s => new ContextMenuItem($"tab.move:{s.Id}", s.Name, null, s.IconGlyph,
                    true, false, false, Array.Empty<ContextMenuItem>()))
                .ToArray();
        }
    }

    public AdblockCheckResult CheckAdblockUrl(string requestUrl, string sourceUrl, string resourceType) => new(false, null, null);
    public CosmeticFilterResult GetCosmeticFilters(string pageUrl) => new([], string.Empty);

    public BrowserViewModel RecordBlockedRequest(string tabId, string pageUrl)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            _totalBlocked++;
            var tab = _spaces.SelectMany(s => s.Tabs).FirstOrDefault(t => t.Id == tabId);
            if (tab is not null) tab.BlockedCount++;
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel ToggleSiteAllowlist(string host)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            if (!_allowlist.Add(host)) _allowlist.Remove(host);
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel SetAdblockEnabled(bool enabled) => UpdateSetting("adblock.enabled", enabled ? "true" : "false");

    public InstalledExtensionInfo InstallExtensionPackage(string sourcePath, string extensionsRootDir)
    {
        var ext = new InstalledExtensionInfo(
            Guid.NewGuid().ToString("N")[..32], Path.GetFileNameWithoutExtension(sourcePath),
            "0.1.0", "Fallback unpacked extension", true, sourcePath, null, null, false, "WinWebView2");
        BrowserViewModel vm;
        lock (_gate) { _extensions.Add(ext); vm = BuildViewModelLocked(); }
        StateChanged?.Invoke(vm);
        return ext;
    }

    public BrowserViewModel SetExtensionEnabled(string extensionId, bool enabled)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var idx = _extensions.FindIndex(e => e.ExtensionId == extensionId);
            if (idx >= 0) _extensions[idx] = _extensions[idx] with { Enabled = enabled };
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public BrowserViewModel RemoveExtension(string extensionId)
    {
        BrowserViewModel vm;
        lock (_gate) { _extensions.RemoveAll(e => e.ExtensionId == extensionId); vm = BuildViewModelLocked(); }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public LocalProjectInfo RegisterLocalProject(string folderPath, string entryRelativePath = "index.html")
    {
        var hash = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(folderPath.ToLowerInvariant())))[..12].ToLowerInvariant();
        var host = $"{hash}.local.wedged.invalid";
        var info = new LocalProjectInfo(Guid.NewGuid().ToString("D"), folderPath, hash, host, $"https://{host}/{entryRelativePath.TrimStart('/')}", Path.GetFileName(folderPath));
        BrowserViewModel vm;
        lock (_gate)
        {
            _localProjects.RemoveAll(p => p.FolderHash == hash);
            _localProjects.Add(info);
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return info;
    }

    public PwaAppInfo PreparePwaInstall(PwaManifestCandidate candidate, string iconsRootDir)
    {
        var id = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(candidate.StartUrl)))[..12].ToLowerInvariant();
        var info = new PwaAppInfo(id, candidate.Name, candidate.StartUrl, candidate.Scope, candidate.ThemeColor,
            Path.Combine(iconsRootDir, $"{id}.ico"), null, $"app.doubao.wedged.pwa.{id}");
        BrowserViewModel vm;
        lock (_gate)
        {
            _pwas.RemoveAll(p => p.Id == id);
            _pwas.Add(info);
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return info;
    }

    public BrowserViewModel UpdatePwaShortcutPath(string pwaId, string shortcutPath)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            var idx = _pwas.FindIndex(p => p.Id == pwaId);
            if (idx >= 0) _pwas[idx] = _pwas[idx] with { ShortcutPath = shortcutPath };
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public IReadOnlyList<PwaAppInfo> ListPwaApps()
    {
        lock (_gate) { return _pwas.ToList(); }
    }

    public string GetSyncStatusJson() => $"{{\"deviceNodeId\":\"{_deviceNodeId}\",\"pendingOps\":{_opCounter}}}";
    public void Dispose() { }

    private TabMutable CreateTabInternal(SpaceMutable space, string url, string title, string? parentId, bool activate, bool pinned)
    {
        var tab = new TabMutable
        {
            Id = Guid.NewGuid().ToString("D"),
            SpaceId = space.Id,
            ParentTabId = parentId,
            OrderKey = $"a{space.Tabs.Count:D4}",
            Url = url,
            Title = title,
            IsPinned = pinned,
            MemoryTier = TabMemoryTier.Active,
            LastActiveUnixMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
        };
        space.Tabs.Add(tab);
        if (activate) _activeTabId = tab.Id;
        return tab;
    }

    private BrowserViewModel BuildViewModelLocked()
    {
        var activeTab = _spaces.SelectMany(s => s.Tabs).FirstOrDefault(t => t.Id == _activeTabId);
        var activeHost = activeTab is not null && Uri.TryCreate(activeTab.Url, UriKind.Absolute, out var u) ? u.Host : string.Empty;
        var spaces = _spaces.Select(s =>
        {
            if (s.Id == _activeSpaceId) s.LastActiveId = _activeTabId;
            var pinned = s.Tabs.Where(t => t.IsPinned).Select(t => ToSnap(t, 0)).ToList();
            var tree = s.Tabs.Where(t => !t.IsPinned).Select(t => ToSnap(t, t.ParentTabId is null ? 0 : 1)).ToList();
            return new SpaceSnapshot(s.Id, s.Name, s.IconGlyph, s.AccentHex, s.OrderKey, pinned, tree);
        }).ToList();

        return new BrowserViewModel(
            _activeSpaceId,
            _activeTabId,
            spaces,
            new AdblockSummary(_settings["adblock.enabled"] == "true", _totalBlocked, 0, !string.IsNullOrEmpty(activeHost) && _allowlist.Contains(activeHost)),
            _extensions.ToList(),
            _pwas.ToList(),
            _localProjects.ToList(),
            _opCounter,
            _deviceNodeId
        );
    }

    private TabNodeSnapshot ToSnap(TabMutable t, int depth) => new(
        t.Id, t.SpaceId, t.ParentTabId, t.OrderKey, t.Title, t.Url, t.FaviconUrl,
        t.IsPinned, t.Id == _activeTabId, t.IsLoading, t.CanGoBack, t.CanGoForward,
        t.IsMuted, t.IsAudible, t.MemoryTier, t.BlockedCount, t.IsLocalProject,
        null, t.LastActiveUnixMs, depth);

    private static TabNodeSnapshot? FindTabSnapshot(BrowserViewModel vm, string id) =>
        vm.Spaces.SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs)).FirstOrDefault(t => t.Id == id);

    private static string NormalizeUrl(string input)
    {
        if (LocalFileUri.TryNormalize(input, out var fileUri))
            return fileUri;
        var trimmed = input.Trim();
        if (trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
            trimmed.StartsWith("about:", StringComparison.OrdinalIgnoreCase))
            return trimmed;
        if (trimmed.Contains('.') && !trimmed.Contains(' '))
            return "https://" + trimmed;
        return $"https://www.bing.com/search?q={Uri.EscapeDataString(trimmed)}";
    }

    private sealed record SpaceMutable(string Id, string Name, string IconGlyph, string AccentHex, string OrderKey)
    {
        public List<TabMutable> Tabs { get; } = [];
        public string? LastActiveId { get; set; }
    }

    private sealed class TabMutable
    {
        public required string Id { get; init; }
        public required string SpaceId { get; set; }
        public string? ParentTabId { get; set; }
        public required string OrderKey { get; set; }
        public required string Url { get; set; }
        public required string Title { get; set; }
        public string? FaviconUrl { get; set; }
        public bool IsPinned { get; set; }
        public bool IsLoading { get; set; }
        public bool CanGoBack { get; set; }
        public bool CanGoForward { get; set; }
        public bool IsMuted { get; set; }
        public bool IsAudible { get; set; }
        public TabMemoryTier MemoryTier { get; set; }
        public int BlockedCount { get; set; }
        public bool IsLocalProject { get; set; }
        public long LastActiveUnixMs { get; set; }
    }
}
