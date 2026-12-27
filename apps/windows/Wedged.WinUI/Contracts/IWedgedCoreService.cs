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

    // Local Projects (CORS-free folder-hash virtual origins)
    LocalProjectInfo RegisterLocalProject(string folderPath, string entryRelativePath = "index.html");

    // PWA Manifest & Icon Synthesis
    PwaAppInfo PreparePwaInstall(PwaManifestCandidate candidate, string iconsRootDir);
    BrowserViewModel UpdatePwaShortcutPath(string pwaId, string shortcutPath);
    IReadOnlyList<PwaAppInfo> ListPwaApps();

    // Sync Diagnostics
    string GetSyncStatusJson();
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
    private readonly Dictionary<string, string> _settings = new()
    {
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
        var mainSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Personal", "\uE774", "#4CC2FF", "a0");
        var workSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Work", "\uE821", "#A855F7", "a1");
        var devSpace = new SpaceMutable(Guid.NewGuid().ToString("D"), "Labs", "\uE943", "#10B981", "a2");
        _spaces.Add(mainSpace);
        _spaces.Add(workSpace);
        _spaces.Add(devSpace);
        _activeSpaceId = mainSpace.Id;

        var first = CreateTabInternal(mainSpace, "https://example.com", "Example Domain", null, true, false);
        CreateTabInternal(mainSpace, "https://www.bing.com", "Bing", null, false, true);
        CreateTabInternal(workSpace, "https://github.com", "GitHub", null, false, false);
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
                var candidate = space.Tabs.FirstOrDefault(t => t.Id == _activeTabId) ?? space.Tabs.FirstOrDefault();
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
            var tab = CreateTabInternal(space, normalized, normalized, parentTabId, activate, pinned);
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
            TabMutable? moving = null;
            foreach (var s in _spaces)
            {
                var idx = s.Tabs.FindIndex(t => t.Id == tabId);
                if (idx >= 0)
                {
                    moving = s.Tabs[idx];
                    s.Tabs.RemoveAt(idx);
                    break;
                }
            }
            var dest = _spaces.FirstOrDefault(s => s.Id == targetSpaceId);
            if (moving is not null && dest is not null)
            {
                moving.SpaceId = dest.Id;
                moving.ParentTabId = newParentTabId;
                dest.Tabs.Insert(Math.Clamp(targetIndex, 0, dest.Tabs.Count), moving);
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
                tab.Url = url;
                tab.Title = string.IsNullOrWhiteSpace(title) ? url : title;
                if (faviconUrl is not null) tab.FaviconUrl = faviconUrl;
                tab.IsLoading = isLoading;
                tab.CanGoBack = canGoBack;
                tab.CanGoForward = canGoForward;
                tab.IsAudible = isAudible;
                tab.IsLocalProject = url.Contains(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase);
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
        if (string.IsNullOrEmpty(trimmed)) return results;

        if (trimmed.Contains('.') && !trimmed.Contains(' '))
        {
            var normalized = NormalizeUrl(trimmed);
            results.Add(new("nav", OmniBarSuggestionKind.NavigateUrl, normalized, "Open URL", normalized, 100));
        }
        results.Add(new("search", OmniBarSuggestionKind.WebSearch, $"Search \"{trimmed}\"", "Web Search",
            $"https://www.bing.com/search?q={Uri.EscapeDataString(trimmed)}", 80));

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
        }
        return results.OrderByDescending(r => r.Score).Take(limit).ToList();
    }

    public IReadOnlyList<SettingDescriptor> GetSettings()
    {
        lock (_gate)
        {
            return new SettingDescriptor[]
            {
                new("adblock.enabled", "Privacy & Shield", "Built-in Ad & Tracker Blocker", "Native adblock-rust filtering with zero JS overhead.", SettingItemKind.Toggle, _settings["adblock.enabled"] == "true", _settings["adblock.enabled"], Array.Empty<string>()),
                new("memory.suspendAfterSeconds", "Memory Squeeze", "Suspend idle tabs (seconds)", "Move background WebView2 tabs into low-memory suspended state.", SettingItemKind.Choice, false, _settings["memory.suspendAfterSeconds"], new[] { "60", "300", "900", "1800" }),
                new("ux.sidebarCollapsible", "Interface", "Auto-hide wide sidebar", "Allow collapsing the left sidebar to maximize web canvas.", SettingItemKind.Toggle, _settings["ux.sidebarCollapsible"] == "true", _settings["ux.sidebarCollapsible"], Array.Empty<string>()),
                new("sync.enabled", "Sync (E2EE Ready)", "Real-time encrypted sync", "CRDT OpLog & UUIDv7 HLC storage is active locally; relay sync ready.", SettingItemKind.Toggle, _settings["sync.enabled"] == "true", _settings["sync.enabled"], Array.Empty<string>()),
            };
        }
    }

    public BrowserViewModel UpdateSetting(string key, string value)
    {
        BrowserViewModel vm;
        lock (_gate)
        {
            _settings[key] = value;
            _opCounter++;
            vm = BuildViewModelLocked();
        }
        StateChanged?.Invoke(vm);
        return vm;
    }

    public IReadOnlyList<ContextMenuItem> GetTabContextMenu(string tabId) => new ContextMenuItem[]
    {
        new("tab.pin", "Pin / Unpin Tab", "Ctrl+Shift+P", "\uE718", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.duplicate", "Duplicate Tab", null, "\uE8C8", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.suspend", "Suspend Tab Now (Free RAM)", null, "\uE708", true, false, false, Array.Empty<ContextMenuItem>()),
        new("sep1", "", null, null, false, false, true, Array.Empty<ContextMenuItem>()),
        new("tab.devtools", "Inspect in Split DevTools", "F12", "\uEC7A", true, false, false, Array.Empty<ContextMenuItem>()),
        new("tab.close", "Close Tab", "Ctrl+W", "\uE711", true, false, false, Array.Empty<ContextMenuItem>()),
    };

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
