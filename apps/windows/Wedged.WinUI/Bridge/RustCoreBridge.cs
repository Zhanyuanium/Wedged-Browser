using System.Diagnostics;
using System.Text.Json;
using System.Text.Json.Serialization.Metadata;
using Wedged.WinUI.Bridge.Native;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Bridge;

public sealed class RustCoreBridge : IWedgedCoreService
{
    private sealed record LocalFileTabOverlay(
        string Url,
        string Title,
        string? FaviconUrl,
        bool IsLoading,
        bool CanGoBack,
        bool CanGoForward,
        bool IsAudible,
        string PlaceholderEngineUrl
    );

    private static WedgedJsonContext Json => WedgedJsonContext.Default;
    private readonly WedgedEngine _engine;
    private readonly object _localGate = new();
    private readonly Dictionary<string, LocalFileTabOverlay> _localFileTabs = new();
    private readonly Dictionary<string, NavigationHistorySnapshot> _localFileSnapshots = new();
    private readonly List<NavigationHistoryEntry> _localFileHistory = [];
    private string? _uiPrefsPath;
    private string _fallbackAddressBarStyle = AddressBarSettings.StyleIndependent;
    private string _fallbackAddressBarPosition = AddressBarSettings.PositionBottom;

    public RustCoreBridge(string? dbPath = null, string? deviceNodeId = null)
    {
        dbPath ??= Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Wedged", "wedged.db");
        if (dbPath != ":memory:")
        {
            dbPath = Path.GetFullPath(dbPath);
            Directory.CreateDirectory(Path.GetDirectoryName(dbPath)!);
            _uiPrefsPath = dbPath + ".ui-prefs";
            try
            {
                if (File.Exists(_uiPrefsPath) && File.ReadAllLines(_uiPrefsPath) is [var style, var position])
                {
                    _fallbackAddressBarStyle = AddressBarSettings.NormalizeValue(AddressBarSettings.StyleKey, style);
                    _fallbackAddressBarPosition = AddressBarSettings.NormalizeValue(AddressBarSettings.PositionKey, position);
                }
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                Trace.TraceWarning("Cannot read UI preferences. {0}", ex.Message);
            }
        }
        _engine = WedgedEngine.Open(dbPath, deviceNodeId);
    }

    public static IWedgedCoreService CreateDefaultOrFallback(string? dbPath = null)
    {
        try
        {
            return new RustCoreBridge(dbPath);
        }
        catch (Exception ex) when (ex.GetBaseException() is DllNotFoundException
            or EntryPointNotFoundException or BadImageFormatException)
        {
            Trace.TraceWarning("Unable to load wedged_ffi.dll. Using temporary in-memory storage. {0}", ex);
            return new InMemoryFallbackCoreService();
        }
    }

    public event Action<BrowserViewModel>? StateChanged;

    private static T Read<T>(byte[] bytes, JsonTypeInfo<T> type) where T : class =>
        JsonSerializer.Deserialize(bytes, type) ?? throw new JsonException("Missing Rust response.");

    private BrowserViewModel ApplyLocalOverlays(BrowserViewModel state)
    {
        lock (_localGate)
        {
            if (_localFileTabs.Count == 0)
            {
                return state;
            }

            var spaces = new List<SpaceSnapshot>(state.Spaces.Count);
            var anyChanged = false;
            foreach (var space in state.Spaces)
            {
                var pinnedChanged = false;
                var pinned = new List<TabNodeSnapshot>(space.PinnedTabs.Count);
                foreach (var tab in space.PinnedTabs)
                {
                    if (_localFileTabs.TryGetValue(tab.Id, out var overlay))
                    {
                        pinned.Add(ApplyTabOverlay(tab, overlay));
                        pinnedChanged = true;
                    }
                    else
                    {
                        pinned.Add(tab);
                    }
                }

                var treeChanged = false;
                var tree = new List<TabNodeSnapshot>(space.TreeTabs.Count);
                foreach (var tab in space.TreeTabs)
                {
                    if (_localFileTabs.TryGetValue(tab.Id, out var overlay))
                    {
                        tree.Add(ApplyTabOverlay(tab, overlay));
                        treeChanged = true;
                    }
                    else
                    {
                        tree.Add(tab);
                    }
                }

                if (pinnedChanged || treeChanged)
                {
                    spaces.Add(space with { PinnedTabs = pinned, TreeTabs = tree });
                    anyChanged = true;
                }
                else
                {
                    spaces.Add(space);
                }
            }

            return anyChanged ? state with { Spaces = spaces } : state;
        }
    }

    private static TabNodeSnapshot ApplyTabOverlay(TabNodeSnapshot tab, LocalFileTabOverlay overlay) =>
        tab with
        {
            Url = overlay.Url,
            Title = overlay.Title,
            FaviconUrl = overlay.FaviconUrl ?? tab.FaviconUrl,
            IsLoading = overlay.IsLoading,
            CanGoBack = overlay.CanGoBack,
            CanGoForward = overlay.CanGoForward,
            IsAudible = overlay.IsAudible,
            IsLocalProject = false,
            LocalOrigin = null,
        };

    private BrowserViewModel Publish(byte[] bytes)
    {
        var state = ApplyLocalOverlays(Read(bytes, Json.BrowserViewModel));
        StateChanged?.Invoke(state);
        return state;
    }

    // Commands returning a single record need a fresh projection only when observed.
    private T PublishRecord<T>(byte[] bytes, JsonTypeInfo<T> type) where T : class
    {
        var record = Read(bytes, type);
        StateChanged?.Invoke(GetViewModel());
        return record;
    }

    public BrowserViewModel GetViewModel() => ApplyLocalOverlays(Read(_engine.GetViewModel(), Json.BrowserViewModel));

    public BrowserViewModel CreateSpace(string name, string iconGlyph = "\uE774", string accentHex = "#4CC2FF") =>
        Publish(_engine.CreateSpace(name, iconGlyph, accentHex));

    public BrowserViewModel SwitchSpace(string spaceId) => Publish(_engine.SwitchSpace(spaceId));

    public BrowserViewModel DeleteSpace(string spaceId)
    {
        var state = Read(_engine.DeleteSpace(spaceId), Json.BrowserViewModel);
        PruneClosedTabOverlays(state);
        var projected = ApplyLocalOverlays(state);
        StateChanged?.Invoke(projected);
        return projected;
    }

    public TabNodeSnapshot OpenTab(string url, string? spaceId = null, string? parentTabId = null,
        bool activate = true, bool pinned = false)
    {
        var isLocalFile = LocalFileUri.TryNormalize(url, out var fileUri);
        var targetUrl = isLocalFile ? fileUri : url;
        var record = Read(_engine.OpenTab(targetUrl, spaceId, parentTabId, activate, pinned), Json.TabNodeSnapshot);
        if (isLocalFile && !LocalFileUri.IsFileUri(record.Url))
        {
            var initialTitle = LocalFileUri.GetDisplayTitle(fileUri);
            var overlay = new LocalFileTabOverlay(
                fileUri,
                initialTitle,
                record.FaviconUrl,
                record.IsLoading,
                record.CanGoBack,
                record.CanGoForward,
                record.IsAudible,
                record.Url);
            lock (_localGate)
            {
                _localFileTabs[record.Id] = overlay;
            }
            record = ApplyTabOverlay(record, overlay);
        }

        StateChanged?.Invoke(GetViewModel());
        return record;
    }

    public BrowserViewModel ActivateTab(string tabId) => Publish(_engine.ActivateTab(tabId));

    public BrowserViewModel CloseTab(string tabId)
    {
        lock (_localGate)
        {
            _localFileTabs.Remove(tabId);
            _localFileSnapshots.Remove(tabId);
        }
        return Publish(_engine.CloseTab(tabId));
    }

    public BrowserViewModel TogglePinTab(string tabId) => Publish(_engine.TogglePinTab(tabId));

    public BrowserViewModel MoveTab(string tabId, string targetSpaceId, string? newParentTabId, int targetIndex) =>
        Publish(_engine.MoveTab(tabId, targetSpaceId, newParentTabId, targetIndex));

    public BrowserViewModel UpdateTabNavigation(string tabId, string url, string title, string? faviconUrl,
        bool isLoading, bool canGoBack, bool canGoForward, bool isAudible = false)
    {
        if (LocalFileUri.TryNormalize(url, out var fileUri))
        {
            var resolvedTitle = string.IsNullOrWhiteSpace(title)
                ? LocalFileUri.GetDisplayTitle(fileUri)
                : title;
            try
            {
                var bytes = _engine.UpdateTabNavigation(
                    tabId, fileUri, resolvedTitle, faviconUrl, isLoading, canGoBack, canGoForward, isAudible);
                lock (_localGate)
                {
                    _localFileTabs.Remove(tabId);
                }
                return Publish(bytes);
            }
            catch (WedgedFfiException.Core)
            {
                lock (_localGate)
                {
                    var previous = _localFileTabs.GetValueOrDefault(tabId);
                    var recordVisit = !isLoading &&
                        (previous is null || previous.Url != fileUri || previous.IsLoading || previous.Title == previous.Url);
                    _localFileTabs[tabId] = new LocalFileTabOverlay(
                        fileUri,
                        resolvedTitle,
                        faviconUrl ?? previous?.FaviconUrl,
                        isLoading,
                        canGoBack,
                        canGoForward,
                        isAudible,
                        previous?.PlaceholderEngineUrl ?? string.Empty);
                    if (recordVisit)
                    {
                        _localFileHistory.RemoveAll(h => string.Equals(h.Url, fileUri, StringComparison.Ordinal));
                        _localFileHistory.Insert(0, new NavigationHistoryEntry(fileUri, resolvedTitle));
                    }
                }

                var projected = GetViewModel();
                StateChanged?.Invoke(projected);
                return projected;
            }
        }

        lock (_localGate)
        {
            _localFileTabs.Remove(tabId);
        }
        return Publish(_engine.UpdateTabNavigation(tabId, url, title, faviconUrl, isLoading, canGoBack, canGoForward, isAudible));
    }

    public BrowserViewModel SetTabMemoryTier(string tabId, TabMemoryTier tier) =>
        Publish(_engine.SetTabMemoryTier(tabId, (int)tier));

    public void SaveTabHistorySnapshot(string tabId, NavigationHistorySnapshot snapshot)
    {
        var hasFileEntries = snapshot.Entries.Any(e => LocalFileUri.IsFileUri(e.Url));
        if (!hasFileEntries)
        {
            lock (_localGate)
            {
                _localFileSnapshots.Remove(tabId);
            }
            _engine.SaveTabHistorySnapshot(tabId, JsonSerializer.SerializeToUtf8Bytes(snapshot, Json.NavigationHistorySnapshot));
            StateChanged?.Invoke(GetViewModel());
            return;
        }

        try
        {
            _engine.SaveTabHistorySnapshot(tabId, JsonSerializer.SerializeToUtf8Bytes(snapshot, Json.NavigationHistorySnapshot));
            lock (_localGate)
            {
                _localFileSnapshots.Remove(tabId);
            }
        }
        catch (WedgedFfiException.Core)
        {
            lock (_localGate)
            {
                _localFileSnapshots[tabId] = snapshot;
            }
        }
        StateChanged?.Invoke(GetViewModel());
    }

    public NavigationHistorySnapshot? GetTabHistorySnapshot(string tabId)
    {
        lock (_localGate)
        {
            if (_localFileSnapshots.TryGetValue(tabId, out var localSnapshot))
            {
                return localSnapshot;
            }
        }
        return JsonSerializer.Deserialize(_engine.GetTabHistorySnapshot(tabId), Json.NavigationHistorySnapshot);
    }

    public IReadOnlyList<(string TabId, TabMemoryTier TargetTier)> EvaluateMemoryPolicyTick(long nowUnixMs)
    {
        // Core returns [ [tabId, numericTier], ... ]. ValueTuple isn't a registered record.
        var reader = new Utf8JsonReader(_engine.EvaluateMemoryPolicyTick(nowUnixMs));
        List<(string, TabMemoryTier)> changes = [];
        Expect(ref reader, JsonTokenType.StartArray);
        while (reader.Read() && reader.TokenType == JsonTokenType.StartArray)
        {
            Expect(ref reader, JsonTokenType.String);
            var id = JsonSerializer.Deserialize(ref reader, Json.String) ?? throw new JsonException("Missing tab ID.");
            Expect(ref reader, JsonTokenType.Number);
            var tier = JsonSerializer.Deserialize(ref reader, Json.TabMemoryTier);
            Expect(ref reader, JsonTokenType.EndArray);
            changes.Add((id, tier));
        }
        if (reader.TokenType != JsonTokenType.EndArray || reader.Read()) throw new JsonException("Invalid memory policy.");
        return changes;

        static void Expect(ref Utf8JsonReader reader, JsonTokenType token)
        {
            if (!reader.Read() || reader.TokenType != token) throw new JsonException("Invalid memory policy.");
        }
    }

    public IReadOnlyList<OmniBarSuggestion> QueryOmniBar(string query, int limit = 10)
    {
        var engineResults = Read(_engine.QueryOmniBar(query, limit), Json.IReadOnlyListOmniBarSuggestion);
        var trimmed = query.Trim();
        if (string.IsNullOrEmpty(trimmed) || limit <= 0)
        {
            return engineResults;
        }

        var hasLocalNav = LocalFileUri.TryNormalize(trimmed, out var fileUri);
        List<OmniBarSuggestion>? localMatches = null;
        HashSet<string>? overriddenTabIds = null;

        lock (_localGate)
        {
            if (!hasLocalNav && _localFileTabs.Count == 0 && _localFileHistory.Count == 0)
            {
                return engineResults;
            }

            localMatches = new List<OmniBarSuggestion>();
            if (hasLocalNav && !engineResults.Any(r => r.Kind == OmniBarSuggestionKind.NavigateUrl &&
                string.Equals(r.UrlOrAction, fileUri, StringComparison.OrdinalIgnoreCase)))
            {
                localMatches.Add(new OmniBarSuggestion(
                    "nav",
                    OmniBarSuggestionKind.NavigateUrl,
                    fileUri,
                    LocalFileUri.GetDisplayTitle(fileUri),
                    fileUri,
                    100));
            }

            if (_localFileTabs.Count > 0)
            {
                overriddenTabIds = new HashSet<string>(_localFileTabs.Keys, StringComparer.Ordinal);
                foreach (var (tabId, overlay) in _localFileTabs)
                {
                    if (overlay.Title.Contains(trimmed, StringComparison.OrdinalIgnoreCase) ||
                        overlay.Url.Contains(trimmed, StringComparison.OrdinalIgnoreCase))
                    {
                        var boost = string.Equals(overlay.Title, trimmed, StringComparison.OrdinalIgnoreCase) ? 4
                            : overlay.Title.StartsWith(trimmed, StringComparison.OrdinalIgnoreCase) ? 2 : 0;
                        localMatches.Add(new OmniBarSuggestion(
                            $"tabs_fts:{tabId}",
                            OmniBarSuggestionKind.OpenTab,
                            overlay.Title,
                            overlay.Url,
                            overlay.Url,
                            90 + boost,
                            tabId));
                    }
                }
            }

            for (var i = 0; i < _localFileHistory.Count; i++)
            {
                var entry = _localFileHistory[i];
                if (entry.Title.Contains(trimmed, StringComparison.OrdinalIgnoreCase) ||
                    entry.Url.Contains(trimmed, StringComparison.OrdinalIgnoreCase))
                {
                    var boost = string.Equals(entry.Title, trimmed, StringComparison.OrdinalIgnoreCase) ? 4
                        : entry.Title.StartsWith(trimmed, StringComparison.OrdinalIgnoreCase) ? 2 : 0;
                    localMatches.Add(new OmniBarSuggestion(
                        $"local_history:{i}",
                        OmniBarSuggestionKind.History,
                        entry.Title,
                        entry.Url,
                        entry.Url,
                        70 + boost));
                }
            }
        }

        if (localMatches.Count == 0 && overriddenTabIds is null)
        {
            return engineResults;
        }

        foreach (var item in engineResults)
        {
            if (item.Kind == OmniBarSuggestionKind.OpenTab &&
                item.TabId is not null &&
                overriddenTabIds?.Contains(item.TabId) == true)
            {
                continue;
            }
            localMatches.Add(item);
        }

        return localMatches
            .OrderByDescending(r => r.Score)
            .Take(limit)
            .ToList();
    }

    public IReadOnlyList<SettingDescriptor> GetSettings()
    {
        var list = Read(_engine.GetSettings(), Json.IReadOnlyListSettingDescriptor);
        var hasStyle = false;
        var hasPos = false;
        for (var i = 0; i < list.Count; i++)
        {
            if (string.Equals(list[i].Key, AddressBarSettings.StyleKey, StringComparison.Ordinal))
            {
                hasStyle = true;
            }
            else if (string.Equals(list[i].Key, AddressBarSettings.PositionKey, StringComparison.Ordinal))
            {
                hasPos = true;
            }
        }

        if (hasStyle && hasPos)
        {
            lock (_localGate) _uiPrefsPath = null;
            return list;
        }

        string styleVal;
        string posVal;
        lock (_localGate)
        {
            styleVal = _fallbackAddressBarStyle;
            posVal = _fallbackAddressBarPosition;
        }

        var augmented = new List<SettingDescriptor>(list.Count + 2);
        if (!hasStyle)
        {
            augmented.Add(new SettingDescriptor(
                AddressBarSettings.StyleKey,
                "Interface",
                "Address bar style",
                "Keep the address bar separate or merge it into the active tab row.",
                SettingItemKind.Choice,
                false,
                styleVal,
                new[] { AddressBarSettings.StyleIndependent, AddressBarSettings.StyleIntegrated }));
        }
        if (!hasPos)
        {
            augmented.Add(new SettingDescriptor(
                AddressBarSettings.PositionKey,
                "Interface",
                "Address bar position",
                "Place the address bar at the bottom or top while keeping the horizontal toolbar at the bottom.",
                SettingItemKind.Choice,
                false,
                posVal,
                new[] { AddressBarSettings.PositionBottom, AddressBarSettings.PositionTop }));
        }
        augmented.AddRange(list);
        return augmented;
    }

    public BrowserViewModel UpdateSetting(string key, string value)
    {
        var normalized = AddressBarSettings.NormalizeValue(key, value);
        var isAddressPref = string.Equals(key, AddressBarSettings.StyleKey, StringComparison.Ordinal) ||
                            string.Equals(key, AddressBarSettings.PositionKey, StringComparison.Ordinal);
        if (isAddressPref)
        {
            lock (_localGate)
            {
                if (string.Equals(key, AddressBarSettings.StyleKey, StringComparison.Ordinal))
                {
                    _fallbackAddressBarStyle = normalized;
                }
                else
                {
                    _fallbackAddressBarPosition = normalized;
                }
                if (_uiPrefsPath is not null)
                {
                    try
                    {
                        File.WriteAllLines(_uiPrefsPath, new[] { _fallbackAddressBarStyle, _fallbackAddressBarPosition });
                    }
                    catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                    {
                        Trace.TraceWarning("Cannot save UI preferences. {0}", ex.Message);
                    }
                }
            }
        }

        try
        {
            return Publish(_engine.UpdateSetting(key, normalized));
        }
        catch (WedgedFfiException.Core) when (isAddressPref)
        {
            var projected = GetViewModel();
            StateChanged?.Invoke(projected);
            return projected;
        }
    }

    public IReadOnlyList<ContextMenuItem> GetTabContextMenu(string tabId) =>
        Read(_engine.GetTabContextMenu(tabId), Json.IReadOnlyListContextMenuItem);

    public AdblockCheckResult CheckAdblockUrl(string requestUrl, string sourceUrl, string resourceType) =>
        Read(_engine.CheckAdblockUrl(requestUrl, sourceUrl, resourceType), Json.AdblockCheckResult);

    public CosmeticFilterResult GetCosmeticFilters(string pageUrl) =>
        Read(_engine.GetCosmeticFilters(pageUrl), Json.CosmeticFilterResult);

    public BrowserViewModel RecordBlockedRequest(string tabId, string pageUrl) =>
        Publish(_engine.RecordBlockedRequest(tabId, pageUrl));

    public BrowserViewModel ToggleSiteAllowlist(string host) => Publish(_engine.ToggleSiteAllowlist(host));
    public BrowserViewModel SetAdblockEnabled(bool enabled) => Publish(_engine.SetAdblockEnabled(enabled));

    public InstalledExtensionInfo InstallExtensionPackage(string sourcePath, string extensionsRootDir) =>
        PublishRecord(_engine.InstallExtensionPackage(sourcePath, extensionsRootDir), Json.InstalledExtensionInfo);

    public BrowserViewModel SetExtensionEnabled(string extensionId, bool enabled) =>
        Publish(_engine.SetExtensionEnabled(extensionId, enabled));

    public BrowserViewModel RemoveExtension(string extensionId) => Publish(_engine.RemoveExtension(extensionId));

    public LocalProjectInfo RegisterLocalProject(string folderPath, string entryRelativePath = "index.html") =>
        PublishRecord(_engine.RegisterLocalProject(folderPath, entryRelativePath), Json.LocalProjectInfo);

    public PwaAppInfo PreparePwaInstall(PwaManifestCandidate candidate, string iconsRootDir) =>
        PublishRecord(_engine.PreparePwaInstall(JsonSerializer.SerializeToUtf8Bytes(candidate, Json.PwaManifestCandidate),
            iconsRootDir), Json.PwaAppInfo);

    public BrowserViewModel UpdatePwaShortcutPath(string pwaId, string shortcutPath) =>
        Publish(_engine.UpdatePwaShortcutPath(pwaId, shortcutPath));

    public IReadOnlyList<PwaAppInfo> ListPwaApps() => Read(_engine.ListPwaApps(), Json.IReadOnlyListPwaAppInfo);
    public string GetSyncStatusJson() => _engine.GetSyncStatusJson();
    public void Dispose() => _engine.Dispose();

    private void PruneClosedTabOverlays(BrowserViewModel state)
    {
        lock (_localGate)
        {
            if (_localFileTabs.Count == 0 && _localFileSnapshots.Count == 0)
            {
                return;
            }

            var liveIds = state.Spaces
                .SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs))
                .Select(t => t.Id)
                .ToHashSet(StringComparer.Ordinal);
            foreach (var key in _localFileTabs.Keys.Where(k => !liveIds.Contains(k)).ToList())
            {
                _localFileTabs.Remove(key);
            }
            foreach (var key in _localFileSnapshots.Keys.Where(k => !liveIds.Contains(k)).ToList())
            {
                _localFileSnapshots.Remove(key);
            }
        }
    }
}
