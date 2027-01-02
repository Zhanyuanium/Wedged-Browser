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

public static class WedgedStrings
{
    private static Dictionary<string, string> _strings = [];
    internal static event Action? Changed;

    internal static void Update(Dictionary<string, string> strings)
    {
        _strings = strings;
        Changed?.Invoke();
    }

    internal static void Localize(FrameworkElement element, Action refresh)
    {
        element.Loaded += (_, _) =>
        {
            Changed += refresh;
            refresh();
        };
        element.Unloaded += (_, _) => Changed -= refresh;
    }

    public static string Get(string key) => _strings[key];

    public static string Format(string key, string argument, string value) =>
        Get(key).Replace("{" + argument + "}", value);

    public static string NewTab => Get("tab.new");
    public static string NewSpace => Get("space.new");
    public static string CreateSpace => Get("space.create");
    public static string Create => Get("common.create");
    public static string SearchOrEnterAddress => Get("address.placeholder");
    public static string Back => Get("nav.back");
    public static string Forward => Get("nav.forward");
    public static string Reload => Get("nav.reload");
    public static string ClearOrCancel => Get("address.clearOrCancel");
    public static string More => Get("menu.more");
    public static string CloseTab => Get("tab.close");
    public static string FindInPage => Get("page.find");
    public static string Extensions => Get("page.extensions");
    public static string InstallAsWebApp => Get("page.installPwa");
    public static string DeveloperTools => Get("page.devtools");
    public static string History => Get("more.history");
    public static string OpenOrCloseTabList => Get("a11y.toggleTabList");
    public static string Settings => Get("more.settings");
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
            return uri.Host;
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

    public static bool IsLightTheme(ElementTheme requestedTheme = ElementTheme.Default)
    {
        if (requestedTheme == ElementTheme.Light) return true;
        if (requestedTheme == ElementTheme.Dark) return false;
        if (App.CurrentApp?.MainWindowInstance?.Content is FrameworkElement root &&
            root.ActualTheme != ElementTheme.Default)
        {
            return root.ActualTheme == ElementTheme.Light;
        }
        return Application.Current?.RequestedTheme == ApplicationTheme.Light;
    }

    public static Brush TryGetThemeBrush(string key, Color fallback, ElementTheme requestedTheme = ElementTheme.Default)
    {
        if (Application.Current?.Resources is { } resources)
        {
            var themeKey = IsLightTheme(requestedTheme) ? "Light" : "Dark";
            if (TryLookupBrush(resources, key, themeKey, out var resolved) && resolved is not null)
            {
                return resolved;
            }
        }
        return new SolidColorBrush(fallback);
    }

    private static bool TryLookupBrush(ResourceDictionary dict, string key, string themeKey, out Brush? brush)
    {
        if (dict.ThemeDictionaries.TryGetValue(themeKey, out var themedObj) &&
            themedObj is ResourceDictionary themedDict &&
            themedDict.TryGetValue(key, out var themedVal) &&
            themedVal is Brush tb)
        {
            brush = tb;
            return true;
        }

        if (dict.ThemeDictionaries.TryGetValue("Default", out var defaultObj) &&
            defaultObj is ResourceDictionary defaultDict &&
            defaultDict.TryGetValue(key, out var defaultVal) &&
            defaultVal is Brush db)
        {
            brush = db;
            return true;
        }

        for (var i = dict.MergedDictionaries.Count - 1; i >= 0; i--)
        {
            if (TryLookupBrush(dict.MergedDictionaries[i], key, themeKey, out brush))
            {
                return true;
            }
        }

        if (dict.TryGetValue(key, out var directVal) && directVal is Brush directBrush)
        {
            brush = directBrush;
            return true;
        }

        brush = null;
        return false;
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
        OmniBarSuggestionKind.NavigateUrl => WedgedStrings.Get("address.go"),
        OmniBarSuggestionKind.WebSearch => WedgedStrings.Get("address.search"),
        OmniBarSuggestionKind.OpenTab => WedgedStrings.Get("tab.tabs"),
        OmniBarSuggestionKind.History => WedgedStrings.Get("more.history"),
        OmniBarSuggestionKind.Bookmark => WedgedStrings.Get("common.open"),
        OmniBarSuggestionKind.Command => WedgedStrings.Get("common.open"),
        OmniBarSuggestionKind.LocalProject => WedgedStrings.Get("file.openLocal"),
        _ => WedgedStrings.Get("common.open"),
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

        IconPage = IsInsecure || IsLoading ? null : snapshot.Url;

        var isLight = WedgedUiHelpers.IsLightTheme();

        RowBackground = snapshot.IsActive
            ? WedgedUiHelpers.TryGetThemeBrush("WedgedRowSelectedBrush", Color.FromArgb(26, 255, 255, 255))
            : new SolidColorBrush(Colors.Transparent);

        RowBorderBrush = snapshot.IsActive
            ? WedgedUiHelpers.TryGetThemeBrush("WedgedActiveRowStrokeBrush", Color.FromArgb(36, 255, 255, 255))
            : new SolidColorBrush(Colors.Transparent);

        PinnedTileBackground = snapshot.IsActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, isLight ? (byte)42 : (byte)60))
            : WedgedUiHelpers.TryGetThemeBrush("WedgedPinnedTileFillBrush", Color.FromArgb(20, 128, 136, 150));

        PinnedTileBorderBrush = snapshot.IsActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, isLight ? (byte)96 : (byte)116))
            : WedgedUiHelpers.TryGetThemeBrush("WedgedPinnedTileStrokeBrush", Color.FromArgb(28, 255, 255, 255));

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
        MonogramVisibility = (!snapshot.IsLoading && !IsInsecure) ? Visibility.Visible : Visibility.Collapsed;
        ActiveIndicatorVisibility = snapshot.IsActive ? Visibility.Visible : Visibility.Collapsed;
    }

    public string Id { get; }
    public string Title { get; }
    public string? IconPage { get; }
    public bool IsInsecure { get; }
    public string Monogram { get; }
    public bool IsLoading { get; }
    public double RowHeight { get; }
    public Thickness IndentMargin { get; }
    public Brush RowBackground { get; }
    public Brush RowBorderBrush { get; }
    public Brush PinnedTileBackground { get; }
    public Brush PinnedTileBorderBrush { get; }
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
    public string OpenTabLabel => WedgedStrings.Get("common.open");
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
