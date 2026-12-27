using System.Diagnostics;
using System.Text.Json;
using System.Text.Json.Serialization.Metadata;
using Wedged.WinUI.Bridge.Native;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Bridge;

public sealed class RustCoreBridge : IWedgedCoreService
{
    private static WedgedJsonContext Json => WedgedJsonContext.Default;
    private readonly WedgedEngine _engine;

    public RustCoreBridge(string? dbPath = null, string? deviceNodeId = null)
    {
        dbPath ??= Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Wedged", "wedged.db");
        if (dbPath != ":memory:")
        {
            dbPath = Path.GetFullPath(dbPath);
            Directory.CreateDirectory(Path.GetDirectoryName(dbPath)!);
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

    private BrowserViewModel Publish(byte[] bytes)
    {
        var state = Read(bytes, Json.BrowserViewModel);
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

    public BrowserViewModel GetViewModel() => Read(_engine.GetViewModel(), Json.BrowserViewModel);

    public BrowserViewModel CreateSpace(string name, string iconGlyph = "\uE774", string accentHex = "#4CC2FF") =>
        Publish(_engine.CreateSpace(name, iconGlyph, accentHex));

    public BrowserViewModel SwitchSpace(string spaceId) => Publish(_engine.SwitchSpace(spaceId));
    public BrowserViewModel DeleteSpace(string spaceId) => Publish(_engine.DeleteSpace(spaceId));

    public TabNodeSnapshot OpenTab(string url, string? spaceId = null, string? parentTabId = null,
        bool activate = true, bool pinned = false) =>
        PublishRecord(_engine.OpenTab(url, spaceId, parentTabId, activate, pinned), Json.TabNodeSnapshot);

    public BrowserViewModel ActivateTab(string tabId) => Publish(_engine.ActivateTab(tabId));
    public BrowserViewModel CloseTab(string tabId) => Publish(_engine.CloseTab(tabId));
    public BrowserViewModel TogglePinTab(string tabId) => Publish(_engine.TogglePinTab(tabId));

    public BrowserViewModel MoveTab(string tabId, string targetSpaceId, string? newParentTabId, int targetIndex) =>
        Publish(_engine.MoveTab(tabId, targetSpaceId, newParentTabId, targetIndex));

    public BrowserViewModel UpdateTabNavigation(string tabId, string url, string title, string? faviconUrl,
        bool isLoading, bool canGoBack, bool canGoForward, bool isAudible = false) =>
        Publish(_engine.UpdateTabNavigation(tabId, url, title, faviconUrl, isLoading, canGoBack, canGoForward, isAudible));

    public BrowserViewModel SetTabMemoryTier(string tabId, TabMemoryTier tier) =>
        Publish(_engine.SetTabMemoryTier(tabId, (int)tier));

    public void SaveTabHistorySnapshot(string tabId, NavigationHistorySnapshot snapshot)
    {
        _engine.SaveTabHistorySnapshot(tabId, JsonSerializer.SerializeToUtf8Bytes(snapshot, Json.NavigationHistorySnapshot));
        StateChanged?.Invoke(GetViewModel());
    }

    public NavigationHistorySnapshot? GetTabHistorySnapshot(string tabId) =>
        JsonSerializer.Deserialize(_engine.GetTabHistorySnapshot(tabId), Json.NavigationHistorySnapshot);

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

    public IReadOnlyList<OmniBarSuggestion> QueryOmniBar(string query, int limit = 10) =>
        Read(_engine.QueryOmniBar(query, limit), Json.IReadOnlyListOmniBarSuggestion);

    public IReadOnlyList<SettingDescriptor> GetSettings() =>
        Read(_engine.GetSettings(), Json.IReadOnlyListSettingDescriptor);

    public BrowserViewModel UpdateSetting(string key, string value) => Publish(_engine.UpdateSetting(key, value));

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
}
