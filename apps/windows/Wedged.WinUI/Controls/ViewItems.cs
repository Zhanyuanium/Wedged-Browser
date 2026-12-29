using System.Globalization;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Wedged.WinUI.Contracts;
using Windows.UI;

namespace Wedged.WinUI.Controls;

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

    public static string ExtractDisplayHost(string? url)
    {
        if (string.IsNullOrWhiteSpace(url))
        {
            return "New Tab";
        }

        if (Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            if (uri.IsFile)
            {
                return LocalFileUri.GetDisplayTitle(url);
            }

            if (uri.Host.EndsWith(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase))
            {
                var path = uri.AbsolutePath.Trim('/');
                return string.IsNullOrEmpty(path) ? "Local Project" : $"Local · {path}";
            }

            if (!string.IsNullOrEmpty(uri.Host))
            {
                return uri.Host.StartsWith("www.", StringComparison.OrdinalIgnoreCase)
                    ? uri.Host[4..]
                    : uri.Host;
            }
        }

        return url;
    }

    public static string ExtractMonogram(string? title, string? url)
    {
        var source = ExtractDisplayHost(url);
        if (string.IsNullOrWhiteSpace(source) || source == "New Tab")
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

    public static bool IsSecureUrl(string? url)
    {
        if (string.IsNullOrWhiteSpace(url))
        {
            return false;
        }

        return url.StartsWith("https://", StringComparison.OrdinalIgnoreCase);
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
        OmniBarSuggestionKind.NavigateUrl => "URL",
        OmniBarSuggestionKind.WebSearch => "Search",
        OmniBarSuggestionKind.OpenTab => "Switch Tab",
        OmniBarSuggestionKind.History => "History",
        OmniBarSuggestionKind.Bookmark => "Bookmark",
        OmniBarSuggestionKind.Command => "Command",
        OmniBarSuggestionKind.LocalProject => "Local",
        _ => "Open",
    };
}

public sealed class TabDisplayItem
{
    public TabDisplayItem(TabNodeSnapshot snapshot, Color spaceAccent)
    {
        Snapshot = snapshot;
        Id = snapshot.Id;
        Title = string.IsNullOrWhiteSpace(snapshot.Title)
            ? WedgedUiHelpers.ExtractDisplayHost(snapshot.Url)
            : snapshot.Title;
        Host = WedgedUiHelpers.ExtractDisplayHost(snapshot.Url);
        Monogram = WedgedUiHelpers.ExtractMonogram(snapshot.Title, snapshot.Url);
        IsActive = snapshot.IsActive;
        IsPinned = snapshot.IsPinned;
        IsLoading = snapshot.IsLoading;
        IsAudible = snapshot.IsAudible;
        IsMuted = snapshot.IsMuted;
        MemoryTier = snapshot.MemoryTier;
        IndentMargin = new Thickness(Math.Clamp(snapshot.Depth, 0, 5) * 14, 0, 0, 0);

        if (!string.IsNullOrWhiteSpace(snapshot.FaviconUrl) &&
            Uri.TryCreate(snapshot.FaviconUrl, UriKind.Absolute, out var favUri) &&
            (favUri.Scheme == Uri.UriSchemeHttp || favUri.Scheme == Uri.UriSchemeHttps || favUri.Scheme == "ms-appx"))
        {
            FaviconSource = new BitmapImage(favUri);
            HasFavicon = true;
        }

        AccentStrokeBrush = snapshot.IsActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 210))
            : new SolidColorBrush(Colors.Transparent);

        ActiveGlowBrush = snapshot.IsActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 42))
            : new SolidColorBrush(Colors.Transparent);

        AccentDotBrush = new SolidColorBrush(spaceAccent);

        MemoryDotVisibility = snapshot.MemoryTier == TabMemoryTier.Active
            ? Visibility.Collapsed
            : Visibility.Visible;

        MemoryDotBrush = snapshot.MemoryTier switch
        {
            TabMemoryTier.Suspended => new SolidColorBrush(Color.FromArgb(220, 245, 158, 11)),
            TabMemoryTier.Disposed => new SolidColorBrush(Color.FromArgb(180, 148, 163, 184)),
            _ => new SolidColorBrush(Colors.Transparent),
        };

        MemoryTierTooltip = snapshot.MemoryTier switch
        {
            TabMemoryTier.Suspended => "Suspended (Low RAM)",
            TabMemoryTier.Disposed => "Disposed (Snapshot Restorable)",
            _ => "Active",
        };

        TitleOpacity = snapshot.MemoryTier switch
        {
            TabMemoryTier.Suspended => 0.72,
            TabMemoryTier.Disposed => 0.54,
            _ => 1.0,
        };

        AudioVisibility = (snapshot.IsAudible || snapshot.IsMuted) ? Visibility.Visible : Visibility.Collapsed;
        AudioGlyph = snapshot.IsMuted ? "\uE74F" : "\uE767";
        LoadingVisibility = snapshot.IsLoading ? Visibility.Visible : Visibility.Collapsed;
        MonogramVisibility = (!snapshot.IsLoading && !HasFavicon) ? Visibility.Visible : Visibility.Collapsed;
        FaviconVisibility = (!snapshot.IsLoading && HasFavicon) ? Visibility.Visible : Visibility.Collapsed;
        ActiveIndicatorVisibility = snapshot.IsActive ? Visibility.Visible : Visibility.Collapsed;
        PinnedTileBackground = snapshot.IsActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(spaceAccent, 48))
            : new SolidColorBrush(Color.FromArgb(20, 128, 136, 150));
    }

    public TabNodeSnapshot Snapshot { get; }
    public string Id { get; }
    public string Title { get; }
    public string Host { get; }
    public string Monogram { get; }
    public bool IsActive { get; }
    public bool IsPinned { get; }
    public bool IsLoading { get; }
    public bool IsAudible { get; }
    public bool IsMuted { get; }
    public TabMemoryTier MemoryTier { get; }
    public Thickness IndentMargin { get; }
    public ImageSource? FaviconSource { get; }
    public bool HasFavicon { get; }
    public Brush AccentStrokeBrush { get; }
    public Brush ActiveGlowBrush { get; }
    public Brush AccentDotBrush { get; }
    public Brush PinnedTileBackground { get; }
    public Visibility MemoryDotVisibility { get; }
    public Brush MemoryDotBrush { get; }
    public string MemoryTierTooltip { get; }
    public double TitleOpacity { get; }
    public Visibility AudioVisibility { get; }
    public string AudioGlyph { get; }
    public Visibility LoadingVisibility { get; }
    public Visibility MonogramVisibility { get; }
    public Visibility FaviconVisibility { get; }
    public Visibility ActiveIndicatorVisibility { get; }
}

public sealed class SpaceDisplayItem
{
    public SpaceDisplayItem(SpaceSnapshot snapshot, bool isActive)
    {
        Snapshot = snapshot;
        Id = snapshot.Id;
        Name = snapshot.Name;
        IconGlyph = string.IsNullOrWhiteSpace(snapshot.IconGlyph) ? "\uE774" : snapshot.IconGlyph;
        IsActive = isActive;
        AccentColor = WedgedUiHelpers.ParseHexColor(snapshot.AccentHex, Color.FromArgb(255, 76, 194, 255));
        AccentBrush = new SolidColorBrush(AccentColor);
        PillBackground = isActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(AccentColor, 56))
            : new SolidColorBrush(Colors.Transparent);
        PillBorderBrush = isActive
            ? new SolidColorBrush(WedgedUiHelpers.WithAlpha(AccentColor, 170))
            : new SolidColorBrush(Colors.Transparent);
        TabCount = snapshot.PinnedTabs.Count + snapshot.TreeTabs.Count;
        IconOpacity = isActive ? 1.0 : 0.62;
    }

    public SpaceSnapshot Snapshot { get; }
    public string Id { get; }
    public string Name { get; }
    public string IconGlyph { get; }
    public bool IsActive { get; }
    public Color AccentColor { get; }
    public Brush AccentBrush { get; }
    public Brush PillBackground { get; }
    public Brush PillBorderBrush { get; }
    public int TabCount { get; }
    public double IconOpacity { get; }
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
}

public sealed class ExtensionDisplayItem
{
    public ExtensionDisplayItem(InstalledExtensionInfo info)
    {
        Info = info;
        ExtensionId = info.ExtensionId;
        Name = string.IsNullOrWhiteSpace(info.Name) ? info.ExtensionId : info.Name;
        Version = $"v{info.Version}";
        Description = string.IsNullOrWhiteSpace(info.Description) ? "MV3 Extension" : info.Description;
        Enabled = info.Enabled;
        HasPopup = !string.IsNullOrWhiteSpace(info.DefaultPopupPath);
        PopupVisibility = HasPopup ? Visibility.Visible : Visibility.Collapsed;
        Monogram = WedgedUiHelpers.ExtractMonogram(Name, null);
    }

    public InstalledExtensionInfo Info { get; }
    public string ExtensionId { get; }
    public string Name { get; }
    public string Version { get; }
    public string Description { get; }
    public bool Enabled { get; }
    public bool HasPopup { get; }
    public Visibility PopupVisibility { get; }
    public string Monogram { get; }
}
