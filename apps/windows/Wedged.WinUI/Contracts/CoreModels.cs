using System.Text.Json.Serialization;

namespace Wedged.WinUI.Contracts;

public enum TabMemoryTier
{
    Active = 0,
    Suspended = 1,
    Disposed = 2,
}

public enum OmniBarSuggestionKind
{
    NavigateUrl = 0,
    WebSearch = 1,
    OpenTab = 2,
    History = 3,
    Bookmark = 4,
    Command = 5,
    LocalProject = 6,
}

public enum SettingItemKind
{
    Section = 0,
    Toggle = 1,
    Choice = 2,
    Text = 3,
    Action = 4,
}

public sealed record NavigationHistoryEntry(
    string Url,
    string Title
);

public sealed record NavigationHistorySnapshot(
    int CurrentIndex,
    IReadOnlyList<NavigationHistoryEntry> Entries,
    double ScrollX,
    double ScrollY
);

public sealed record TabNodeSnapshot(
    string Id,
    string SpaceId,
    string? ParentTabId,
    string OrderKey,
    string Title,
    string Url,
    string? FaviconUrl,
    bool IsPinned,
    bool IsActive,
    bool IsLoading,
    bool CanGoBack,
    bool CanGoForward,
    bool IsMuted,
    bool IsAudible,
    TabMemoryTier MemoryTier,
    int BlockedCount,
    bool IsLocalProject,
    string? LocalOrigin,
    long LastActiveUnixMs,
    int Depth
);

public sealed record SpaceSnapshot(
    string Id,
    string Name,
    string IconGlyph,
    string AccentHex,
    string OrderKey,
    IReadOnlyList<TabNodeSnapshot> PinnedTabs,
    IReadOnlyList<TabNodeSnapshot> TreeTabs
);

public sealed record OmniBarSuggestion(
    string Id,
    OmniBarSuggestionKind Kind,
    string Title,
    string Subtitle,
    string UrlOrAction,
    int Score,
    string? TabId = null
);

public sealed record SettingDescriptor(
    string Key,
    string Section,
    string Title,
    string Description,
    SettingItemKind Kind,
    bool BoolValue,
    string StringValue,
    IReadOnlyList<string> Choices
);

public sealed record ContextMenuItem(
    string ActionId,
    string Label,
    string? Accelerator,
    string? IconGlyph,
    bool IsEnabled,
    bool IsChecked,
    bool IsSeparator,
    IReadOnlyList<ContextMenuItem> Children
);

public sealed record InstalledExtensionInfo(
    string ExtensionId,
    string Name,
    string Version,
    string Description,
    bool Enabled,
    string UnpackedDir,
    string? DefaultPopupPath,
    string? IconPath,
    bool HasBackground,
    string TargetProfile
);

public sealed record PwaAppInfo(
    string Id,
    string Name,
    string StartUrl,
    string Scope,
    string? ThemeColor,
    string IconPath,
    string? ShortcutPath,
    string Aumid
);

public sealed record LocalProjectInfo(
    string Id,
    string FolderPath,
    string FolderHash,
    string VirtualHost,
    string EntryUrl,
    string DisplayName
);

public sealed record AdblockSummary(
    bool Enabled,
    long TotalBlockedCount,
    int RuleCount,
    bool CurrentSiteAllowlisted
);

public sealed record BrowserViewModel(
    string ActiveSpaceId,
    string? ActiveTabId,
    IReadOnlyList<SpaceSnapshot> Spaces,
    AdblockSummary Adblock,
    IReadOnlyList<InstalledExtensionInfo> Extensions,
    IReadOnlyList<PwaAppInfo> PwaApps,
    IReadOnlyList<LocalProjectInfo> LocalProjects,
    long SyncPendingOpCount,
    string DeviceNodeId
);

public sealed record AdblockCheckResult(
    bool Blocked,
    string? MatchedRule,
    string? RedirectAsset
);

public sealed record CosmeticFilterResult(
    IReadOnlyList<string> HideSelectors,
    string InjectedScript
);

public sealed record PwaManifestCandidate(
    string Name,
    string StartUrl,
    string Scope,
    string? ThemeColor,
    string? IconUrl,
    byte[]? IconPngBytes
);

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase, WriteIndented = false)]
[JsonSerializable(typeof(BrowserViewModel))]
[JsonSerializable(typeof(NavigationHistorySnapshot))]
[JsonSerializable(typeof(IReadOnlyList<OmniBarSuggestion>))]
[JsonSerializable(typeof(List<OmniBarSuggestion>))]
[JsonSerializable(typeof(IReadOnlyList<SettingDescriptor>))]
[JsonSerializable(typeof(List<SettingDescriptor>))]
[JsonSerializable(typeof(IReadOnlyList<ContextMenuItem>))]
[JsonSerializable(typeof(List<ContextMenuItem>))]
[JsonSerializable(typeof(InstalledExtensionInfo))]
[JsonSerializable(typeof(PwaAppInfo))]
[JsonSerializable(typeof(LocalProjectInfo))]
[JsonSerializable(typeof(AdblockCheckResult))]
[JsonSerializable(typeof(CosmeticFilterResult))]
[JsonSerializable(typeof(PwaManifestCandidate))]
public sealed partial class WedgedJsonContext : JsonSerializerContext
{
}
