using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Foundation;
using Windows.UI;

namespace Wedged.WinUI.Controls;

/// <summary>One clipped, variable-width frame around a full-slot layout.</summary>
public sealed partial class CapsuleFace : UserControl
{
    private HardwareRoundedClipHandle? _clip;
    private TabNodeSnapshot? _tab;
    private Color _accent;
    private bool _bound;
    private double _textWidth;
    private double _textHeight;

    internal event Action? ReloadRequested;
    internal event Action? CloseRequested;

    public CapsuleFace()
    {
        InitializeComponent();
        Address.TextTrimming = TextTrimming.CharacterEllipsis;
        Address.UseLayoutRounding = false;
        Label(CloseTab, WedgedStrings.CloseTab);
        AutomationProperties.SetName(Warning, WedgedStrings.Pick("连接不安全", "Not secure"));
        Loaded += (_, _) => _clip ??= ResponsiveMotionController.ApplyHardwareRoundedClip(Shell, (float)Shell.CornerRadius.TopLeft);
        Unloaded += (_, _) =>
        {
            _clip?.Dispose();
            _clip = null;
        };
        ActualThemeChanged += (_, _) => UpdateAddressBrush();
    }

    private static void Label(Button button, string name)
    {
        AutomationProperties.SetName(button, name);
        ToolTipService.SetToolTip(button, name);
    }

    internal static string DisplayAddress(TabNodeSnapshot? tab) =>
        WedgedUiHelpers.IsBlankOrNewTabUrl(tab?.Url)
            ? WedgedStrings.SearchOrEnterAddress
            : WedgedUiHelpers.ExtractDisplayAddress(tab!.Url);

    internal void Bind(TabNodeSnapshot? tab, Color accent)
    {
        if (_bound && _tab == tab && _accent == accent) return;
        _bound = true;
        _tab = tab;
        _accent = accent;
        var item = tab is null ? null : new TabDisplayItem(tab, accent);
        var insecure = item?.IsInsecure == true;
        PageTitle.Text = item?.Title ?? WedgedStrings.NewTab;
        Address.Text = DisplayAddress(tab);
        UpdateAddressBrush();
        Address.Width = double.NaN;
        Address.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
        _textWidth = Math.Ceiling(Address.DesiredSize.Width);
        _textHeight = Address.DesiredSize.Height;

        Initial.Text = item?.Monogram ?? string.Empty;
        Badge.Background = item?.MonogramBadgeBackground;
        Badge.Visibility = item is { IsInsecure: false, HasFavicon: false } ? Visibility.Visible : Visibility.Collapsed;
        Warning.Visibility = insecure ? Visibility.Visible : Visibility.Collapsed;
        Plus.Visibility = tab is null ? Visibility.Visible : Visibility.Collapsed;
        Favicon.Visibility = item?.HasFavicon == true ? Visibility.Visible : Visibility.Collapsed;
        Favicon.Source = item?.FaviconSource;
        ReloadIcon.Glyph = item?.ReloadGlyph ?? "\uE72C";
        Label(Reload, tab?.IsLoading == true ? WedgedStrings.Pick("停止", "Stop") : WedgedStrings.Reload);
    }

    private void UpdateAddressBrush() => Address.Foreground = WedgedUiHelpers.IsInsecureWebUrl(_tab?.Url)
        ? Warning.Foreground : PageTitle.Foreground;

    private void OnFaviconFailed(object sender, ExceptionRoutedEventArgs e)
    {
        if (Favicon.Source is null || Warning.Visibility == Visibility.Visible) return;
        Favicon.Visibility = Visibility.Collapsed;
        Badge.Visibility = Visibility.Visible;
    }

    internal void Place(in AddressBarLayoutFrame frame, double left, double visibleWidth,
        bool active, ChromeInputMode inputMode, bool overList, float? embeddedBlend = null)
    {
        var w = frame.SlotBounds.Width;
        var h = frame.SlotBounds.Height;
        var edit = Math.Clamp(frame.EditBlend, 0, 1);
        var row = Math.Clamp(frame.MergedRowBlend, 0, 1);
        var mini = Math.Clamp(frame.MinimizedBlend, 0, 1 - row);
        Canvas.SetLeft(this, left);
        Width = visibleWidth;
        Height = InnerLayer.Height = h;
        InnerLayer.Width = w;
        Canvas.SetLeft(InnerLayer, (visibleWidth - w) * 0.5);
        var radius = frame.CornerRadius is >= 4 and <= 8 ? frame.CornerRadius : 8 - 4 * row - 2 * mini;
        radius = Math.Min(radius, (float)Math.Min(visibleWidth, h) / 2);
        if (Shell.CornerRadius.TopLeft != radius)
        {
            Shell.CornerRadius = Floating.CornerRadius = Docked.CornerRadius = Selected.CornerRadius = new CornerRadius(radius);
            _clip?.UpdateCornerRadius(radius);
        }
        var embedded = embeddedBlend ?? (frame.IsEmbeddedFlat ? 1f : 0f);
        var floatingOpacity = 1 - Math.Max(embedded, row);
        Floating.Opacity = floatingOpacity;
        Docked.Opacity = embedded * (1 - row);
        // Reveal the acrylic backdrop only in the last tenth of the transition.
        Selected.Opacity = overList ? Math.Clamp((1 - floatingOpacity) / 0.1, 0, 1) : 0;
        var middle = h / 2;
        Canvas.SetTop(Indicator, middle - 8);
        Canvas.SetTop(Site, middle - 9);
        Canvas.SetTop(PageTitle, middle - 20);
        PageTitle.Width = Math.Max(0, w - 118);
        Indicator.Opacity = row;
        var textFade = Math.Clamp(1.0 - edit / 0.38, 0.0, 1.0);
        PageTitle.Opacity = row * textFade;

        // Trim in text coordinates before scaling so the last glyph is always whole.
        var scale = 1 - (1 - OnePanelGeometry.MiniScale) * mini - (1 - 11.5 / 14) * row;
        var inset = double.Lerp(42, 10, mini);
        var leading = double.Lerp(inset, 38, row);
        var trailing = double.Lerp(inset, 80, row);
        var available = Math.Max(0, w - leading - trailing) / scale;
        if (mini > 0) available = Math.Min(available, Math.Max(0, frame.RestWidth - 84));
        var textWidth = Math.Min(_textWidth, available);
        Address.Width = textWidth;
        AddressScale.ScaleX = AddressScale.ScaleY = scale;
        var center = (w - textWidth * scale) / 2;
        var textLeft = double.Lerp(double.Lerp(center, 38, row), 38, edit);
        Canvas.SetLeft(Address, Math.Clamp(textLeft, leading, Math.Max(leading, w - trailing - textWidth * scale)));
        Canvas.SetTop(Address, middle - _textHeight * scale / 2 + 10 * row);
        Address.Opacity = textWidth < Math.Min(_textWidth, Address.FontSize) ? 0 : textFade;

        var side = Math.Clamp(1 - 1.5 * mini, 0, 1);
        Site.Opacity = side;
        Reload.Opacity = _tab is null ? 0 : side * (1 - edit);
        CloseTab.Opacity = row;
        Canvas.SetLeft(Reload, w - 36 - 36 * row);
        Canvas.SetLeft(CloseTab, w - 36);
        Canvas.SetTop(Reload, middle - 16);
        Canvas.SetTop(CloseTab, middle - 16);
        var interactive = active && edit == 0 && _tab is not null;
        Reload.IsTabStop = Reload.IsHitTestVisible = interactive && Reload.Opacity > 0.5;
        CloseTab.IsTabStop = CloseTab.IsHitTestVisible = interactive &&
            row > (inputMode == ChromeInputMode.Touch ? 0.5 : 0.9);
    }

    private void OnReload(object sender, RoutedEventArgs e) => ReloadRequested?.Invoke();
    private void OnCloseTab(object sender, RoutedEventArgs e) => CloseRequested?.Invoke();
}
