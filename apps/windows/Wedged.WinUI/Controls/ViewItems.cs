using System.Diagnostics.CodeAnalysis;
using System.Globalization;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Wedged.WinUI.Contracts;
using Windows.UI;
using Colors = Microsoft.UI.Colors;

namespace Wedged.WinUI.Controls;

public enum ChromeInputMode
{
    Pointer = 0,
    Touch = 1,
}

/// <summary>
/// Clean UI localization helper (Chinese on zh-* OS UI culture, English otherwise).
/// AutomationIds remain invariant English identifiers across all locales.
/// </summary>
public static class WedgedStrings
{
    public static bool IsChinese =>
        string.Equals(CultureInfo.CurrentUICulture.TwoLetterISOLanguageName, "zh", StringComparison.OrdinalIgnoreCase);

    public static string Pick(string zh, string en) => IsChinese ? zh : en;

    public static string NewTab => Pick("新建标签页", "New Tab");
    public static string NewSpace => Pick("新空间", "New Space");
    public static string CreateSpace => Pick("创建空间", "Create Space");
    public static string Create => Pick("创建", "Create");
    public static string SearchOrEnterAddress => Pick("输入网址或搜索", "Search or enter address");
    public static string Back => Pick("返回", "Back");
    public static string Forward => Pick("前进", "Forward");
    public static string Reload => Pick("刷新", "Reload");
    public static string ClearOrCancel => Pick("清除或取消", "Clear or cancel");
    public static string More => Pick("更多", "More");
    public static string CloseTab => Pick("关闭标签页", "Close Tab");
    public static string NoMoreHistory => Pick("没有更多历史", "No more history");

    // 07 §6 Page Menu (Address Bar)
    public static string Share => Pick("分享", "Share");
    public static string CopyLink => Pick("复制链接", "Copy Link");
    public static string PinTab => Pick("固定标签页", "Pin Tab");
    public static string UnpinTab => Pick("取消固定标签页", "Unpin Tab");
    public static string FindInPage => Pick("在页面中查找", "Find in Page");
    public static string ContentBlocking => Pick("内容拦截", "Content Blocking");
    public static string Extensions => Pick("扩展", "Extensions");
    public static string InstallAsWebApp => Pick("安装为 Web App", "Install as Web App");
    public static string DeveloperTools => Pick("开发者工具", "Developer Tools");

    // 07 §6 More Menu
    public static string ThisPage => Pick("此页面", "This Page");
    public static string PrivateWindow => Pick("无痕窗口", "Private Window");
    public static string History => Pick("历史记录", "History");
    public static string Downloads => Pick("下载内容", "Downloads");
    public static string NewWindow => Pick("新建窗口", "New Window");
    public static string OpenTabList => Pick("展开标签页", "Open Tab List");
    public static string CloseTabList => Pick("收起标签页", "Close Tab List");
    public static string OpenSidebar => Pick("打开侧边栏", "Open Sidebar");
    public static string CloseSidebar => Pick("收起侧边栏", "Close Sidebar");
    public static string OpenOrCloseTabList => Pick("展开 / 收起标签页", "Open / Close Tab List");
    public static string Settings => Pick("设置", "Settings");

    // Settings Readable Labels
    public static string StyleSeparate => Pick("独立（默认）", "Separate (default)");
    public static string StyleMerged => Pick("融入标签页", "Merged into tab");
    public static string PositionBottom => Pick("底部（默认）", "Bottom (default)");
    public static string PositionTop => Pick("顶部", "Top");
}

/// <summary>
/// Zero-reflection, Native AOT friendly display helpers and view items for {x:Bind}.
/// </summary>
public static class WedgedUiHelpers
{
    public static Color ParseHexColor(string? hex, Color fallback)
    {
        if (string.IsNullOrWhiteSpace(hex))
        {
            return fallback;
        }

        var span = hex.AsSpan().Trim();
        if (span.StartsWith("#"))
        {
            span = span[1..];
        }

        if (span.Length == 6 &&
            byte.TryParse(span[0..2], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var r) &&
            byte.TryParse(span[2..4], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var g) &&
            byte.TryParse(span[4..6], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var b))
        {
            return Color.FromArgb(255, r, g, b);
        }

        if (span.Length == 8 &&
            byte.TryParse(span[0..2], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var a) &&
            byte.TryParse(span[2..4], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var r8) &&
            byte.TryParse(span[4..6], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var g8) &&
            byte.TryParse(span[6..8], NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var b8))
        {
            return Color.FromArgb(a, r8, g8, b8);
        }

        return fallback;
    }

    public static Color WithAlpha(Color color, byte alpha) =>
        Color.FromArgb(alpha, color.R, color.G, color.B);

    public static string ExtractDisplayHost(string? url) => ExtractDisplayAddress(url);

    public static string ExtractDisplayAddress(string? url)
    {
        if (IsBlankOrNewTabUrl(url))
        {
            return WedgedStrings.SearchOrEnterAddress;
        }

        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            return WedgedStrings.SearchOrEnterAddress;
        }

        if (uri.IsFile)
        {
            return LocalFileUri.GetDisplayTitle(url);
        }

        var host = uri.Host;
        if (host.EndsWith(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase))
        {
            return "Local";
        }

        if (host.Length == 0) return $"{uri.Scheme}:";
        if (host.Length > 4 && host.StartsWith("www.", StringComparison.OrdinalIgnoreCase))
            host = host[4..];
        return uri.IsDefaultPort ? host : $"{host}:{uri.Port}";
    }

    public static string DisplayPageTitle(string? title, string? url)
    {
        if (IsBlankOrNewTabUrl(url)) return WedgedStrings.NewTab;
        return string.IsNullOrWhiteSpace(title) || title == url ? ExtractDisplayAddress(url) : title;
    }

    public static string ExtractMonogram(string? title, string? url)
    {
        var source = ExtractDisplayHost(url);
        if (source == WedgedStrings.SearchOrEnterAddress)
        {
            source = string.IsNullOrWhiteSpace(title) ? "W" : title.Trim();
        }

        foreach (var ch in source)
        {
            if (char.IsLetterOrDigit(ch))
            {
                return char.ToUpperInvariant(ch).ToString();
            }
        }

        return "W";
    }

    public static string ExtractSpaceInitial(string? name)
    {
        if (string.IsNullOrWhiteSpace(name))
        {
            return "S";
        }

        var trimmed = name.Trim();
        var info = new StringInfo(trimmed);
        return info.LengthInTextElements > 0 ? info.SubstringByTextElements(0, 1).ToUpperInvariant() : "S";
    }

    /// <summary>
    /// Returns true for plaintext HTTP remote sites (07 §2.2: insecure sites turn the address red
    /// AND replace the site icon with a warning mark). Blank/new-tab/local/HTTPS URLs are not flagged.
    /// </summary>
    public static bool IsInsecureWebUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url) || !Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            return false;
        }

        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttp, StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        if (uri.IsLoopback || uri.Host.EndsWith(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        return true;
    }

    public static bool IsBlankOrNewTabUrl([NotNullWhen(false)] string? url) =>
        string.IsNullOrWhiteSpace(url) ||
        string.Equals(url, "about:blank", StringComparison.OrdinalIgnoreCase) ||
        string.Equals(url, "about:newtab", StringComparison.OrdinalIgnoreCase);

    public static Brush TryGetThemeBrush(string key, Color fallback)
    {
        if (Application.Current?.Resources.TryGetValue(key, out var val) == true && val is Brush brush)
        {
            return brush;
        }
        return new SolidColorBrush(fallback);
    }

    public static string FormatBytes(long bytes)
    {
        if (bytes <= 0)
        {
            return "—";
        }

        const double kb = 1024.0;
        const double mb = kb * 1024.0;
        const double gb = mb * 1024.0;

        if (bytes >= gb)
        {
            return $"{bytes / gb:F2} GB";
        }

        if (bytes >= mb)
        {
            return $"{bytes / mb:F1} MB";
        }

        return $"{bytes / kb:F0} KB";
    }

    public static string GetSuggestionGlyph(OmniBarSuggestionKind kind) => kind switch
    {
        OmniBarSuggestionKind.NavigateUrl => "\uE774",
        OmniBarSuggestionKind.WebSearch => "\uE721",
        OmniBarSuggestionKind.OpenTab => "\uE737",
        OmniBarSuggestionKind.History => "\uE81C",
        OmniBarSuggestionKind.Bookmark => "\uE734",
        OmniBarSuggestionKind.Command => "\uE756",
        OmniBarSuggestionKind.LocalProject => "\uE8B7",
        _ => "\uE774",
    };

    public static string GetSuggestionKindLabel(OmniBarSuggestionKind kind) => kind switch
    {
        OmniBarSuggestionKind.NavigateUrl => WedgedStrings.Pick("打开网址", "Continue"),
        OmniBarSuggestionKind.WebSearch => WedgedStrings.Pick("搜索", "Search"),
        OmniBarSuggestionKind.OpenTab => WedgedStrings.Pick("已打开的标签页", "Open tab"),
        OmniBarSuggestionKind.History => WedgedStrings.Pick("历史", "History"),
        OmniBarSuggestionKind.Bookmark => WedgedStrings.Pick("书签", "Bookmark"),
        OmniBarSuggestionKind.Command => WedgedStrings.Pick("命令", "Command"),
        OmniBarSuggestionKind.LocalProject => WedgedStrings.Pick("本地文件", "Local"),
        _ => WedgedStrings.Pick("打开", "Open"),
    };
}

public sealed class TabDisplayItem
{
    public TabDisplayItem(
        TabNodeSnapshot snapshot,
        Color spaceAccent,
        bool merged = false)
    {
        Id = snapshot.Id;
        Title = WedgedUiHelpers.DisplayPageTitle(snapshot.Title, snapshot.Url);
        IsInsecure = WedgedUiHelpers.IsInsecureWebUrl(snapshot.Url);
        Monogram = WedgedUiHelpers.ExtractMonogram(snapshot.Title, snapshot.Url);
        IsLoading = snapshot.IsLoading;
        RowHeight = merged ? 52.0 : 38.0;
        IndentMargin = new Thickness(Math.Clamp(snapshot.Depth, 0, 5) * 16, 0, 0, 0);

        if (!IsInsecure &&
            !string.IsNullOrWhiteSpace(snapshot.FaviconUrl) &&
            Uri.TryCreate(snapshot.FaviconUrl, UriKind.Absolute, out var favUri) &&
            (favUri.Scheme == Uri.UriSchemeHttp || favUri.Scheme == Uri.UriSchemeHttps || favUri.Scheme == "ms-appx"))
        {
            FaviconSource = new BitmapImage(favUri);
            HasFavicon = true;
        }

        RowBackground = snapshot.IsActive
            ? WedgedUiHelpers.TryGetThemeBrush("WedgedRowSelectedBrush", Color.FromArgb(22, 255, 255, 255))
            : new SolidColorBrush(Colors.Transparent);

        PinnedTileBackground = snapshot.IsActive
            ? WedgedUiHelpers.TryGetThemeBrush("WedgedPinnedTileSelectedBrush", WedgedUiHelpers.WithAlpha(spaceAccent, 52))
            : WedgedUiHelpers.TryGetThemeBrush("WedgedPinnedTileFillBrush", Color.FromArgb(18, 128, 136, 150));

        MonogramBadgeBackground = IsInsecure
            ? new SolidColorBrush(Color.FromArgb(44, 229, 72, 77))
            : new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 44));

        ReloadGlyph = snapshot.IsLoading ? "\uE711" : "\uE72C";

        MemoryDotVisibility = snapshot.MemoryTier == TabMemoryTier.Active
            ? Visibility.Collapsed
            : Visibility.Visible;

        MemoryDotBrush = snapshot.MemoryTier switch
        {
            TabMemoryTier.Suspended => new SolidColorBrush(Color.FromArgb(220, 245, 158, 11)),
            TabMemoryTier.Disposed => new SolidColorBrush(Color.FromArgb(180, 148, 163, 184)),
            _ => new SolidColorBrush(Colors.Transparent),
        };

        TitleOpacity = snapshot.MemoryTier switch
        {
            TabMemoryTier.Suspended => 0.75,
            TabMemoryTier.Disposed => 0.56,
            _ => 1.0,
        };

        AudioVisibility = (snapshot.IsAudible || snapshot.IsMuted) ? Visibility.Visible : Visibility.Collapsed;
        AudioGlyph = snapshot.IsMuted ? "\uE74F" : "\uE767";
        LoadingVisibility = snapshot.IsLoading ? Visibility.Visible : Visibility.Collapsed;
        InsecureIconVisibility = (!snapshot.IsLoading && IsInsecure) ? Visibility.Visible : Visibility.Collapsed;
        FaviconVisibility = (!snapshot.IsLoading && !IsInsecure && HasFavicon) ? Visibility.Visible : Visibility.Collapsed;
        MonogramVisibility = (!snapshot.IsLoading && !IsInsecure && !HasFavicon) ? Visibility.Visible : Visibility.Collapsed;
        ActiveIndicatorVisibility = snapshot.IsActive ? Visibility.Visible : Visibility.Collapsed;
    }

    public string Id { get; }
    public string Title { get; }
    public bool IsInsecure { get; }
    public string Monogram { get; }
    public bool IsLoading { get; }
    public double RowHeight { get; }
    public Thickness IndentMargin { get; }
    public ImageSource? FaviconSource { get; }
    public bool HasFavicon { get; }
    public Brush RowBackground { get; }
    public Brush PinnedTileBackground { get; }
    public Brush MonogramBadgeBackground { get; }
    public string ReloadGlyph { get; }
    public Visibility MemoryDotVisibility { get; }
    public Brush MemoryDotBrush { get; }
    public double TitleOpacity { get; }
    public Visibility AudioVisibility { get; }
    public string AudioGlyph { get; }
    public Visibility LoadingVisibility { get; }
    public Visibility InsecureIconVisibility { get; }
    public Visibility MonogramVisibility { get; }
    public Visibility FaviconVisibility { get; }
    public Visibility ActiveIndicatorVisibility { get; }
}

public sealed class OmniBarDisplayItem
{
    public OmniBarDisplayItem(OmniBarSuggestion suggestion)
    {
        Suggestion = suggestion;
        Title = suggestion.Title;
        Subtitle = suggestion.Subtitle;
        Glyph = WedgedUiHelpers.GetSuggestionGlyph(suggestion.Kind);
        KindBadge = WedgedUiHelpers.GetSuggestionKindLabel(suggestion.Kind);
    }

    public OmniBarSuggestion Suggestion { get; }
    public string Title { get; }
    public string Subtitle { get; }
    public string Glyph { get; }
    public string KindBadge { get; }
    public Visibility OpenTabVisibility => Suggestion.Kind == OmniBarSuggestionKind.OpenTab
        ? Visibility.Visible : Visibility.Collapsed;
    public string OpenTabLabel => WedgedStrings.Pick("已打开", "Open");
}

public sealed class ExtensionDisplayItem
{
    public ExtensionDisplayItem(InstalledExtensionInfo info)
    {
        ExtensionId = info.ExtensionId;
        Name = string.IsNullOrWhiteSpace(info.Name) ? info.ExtensionId : info.Name;
        Version = $"v{info.Version}";
        Description = string.IsNullOrWhiteSpace(info.Description) ? "MV3 Extension" : info.Description;
        Enabled = info.Enabled;
        Monogram = WedgedUiHelpers.ExtractMonogram(Name, null);
    }

    public string ExtensionId { get; }
    public string Name { get; }
    public string Version { get; }
    public string Description { get; }
    public bool Enabled { get; }
    public string Monogram { get; }
}
