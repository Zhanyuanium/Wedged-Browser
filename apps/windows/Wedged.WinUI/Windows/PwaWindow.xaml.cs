using System.Numerics;
using System.Text.Json;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Wedged.WinUI.Services;
using Windows.Graphics;

namespace Wedged.WinUI.Windows;

public sealed partial class PwaWindow : Window
{
    private static readonly Vector3 HiddenOffset = new(0, -24, 0);
    private readonly PwaAppInfo _app;
    private readonly InputNonClientPointerSource _nonClient;
    private readonly DispatcherTimer _hideTimer = new();
    private bool _foreground;

    internal PwaWindow(PwaAppInfo app, string? userDataFolder)
    {
        InitializeComponent();
        _app = app;
        ExtendsContentIntoTitleBar = true;
        AppWindow.TitleBar.ExtendsContentIntoTitleBar = true;
        AppWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Collapsed;
        var work = DisplayArea.GetFromWindowId(AppWindow.Id, DisplayAreaFallback.Primary).WorkArea;
        var width = (int)(work.Width * 0.70);
        var height = (int)(work.Height * 0.80);
        AppWindow.MoveAndResize(new RectInt32(work.X + (work.Width - width) / 2,
            work.Y + (work.Height - height) / 2, width, height));
        Title = app.Name;
        try { PwaShell.StampWindow(WinRT.Interop.WindowNative.GetWindowHandle(this), app, userDataFolder); }
        catch (FileNotFoundException) { } // In-app launch still works with the alias disabled.
        if (File.Exists(app.IconPath)) AppWindow.SetIcon(app.IconPath);
        Activated += (_, args) => _foreground = args.WindowActivationState != WindowActivationState.Deactivated;

        ElementCompositionPreview.SetIsTranslationEnabled(PwaCaptionOverlay, true);
        ElementCompositionPreview.GetElementVisual(PwaCaptionOverlay).Properties.InsertVector3("Translation", HiddenOffset);
        var clip = ResponsiveMotionController.ApplyHardwareRoundedClip(PwaCaptionOverlay, 12);
        _hideTimer.Tick += (_, _) => ShowCaption(false);
        Browser.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, _) => ShowCaption(false)), true);
        _nonClient = InputNonClientPointerSource.GetForWindowId(AppWindow.Id);
        _nonClient.PointerEntered += CaptionEntered;
        _nonClient.PointerExited += CaptionExited;
        Root.SizeChanged += (_, _) => UpdateDragRegion();
        PwaCaptionOverlay.SizeChanged += (_, _) => UpdateDragRegion();
        AppWindow.Changed += WindowChanged;
        Closed += (_, _) =>
        {
            _hideTimer.Stop();
            _nonClient.PointerEntered -= CaptionEntered;
            _nonClient.PointerExited -= CaptionExited;
            AppWindow.Changed -= WindowChanged;
            clip.Dispose();
            Browser.Close();
        };
    }

    private void HoverEntered(object sender, PointerRoutedEventArgs args)
    {
        if (args.Pointer.PointerDeviceType == PointerDeviceType.Mouse) ShowCaption(true);
    }

    private void HoverExited(object sender, PointerRoutedEventArgs args)
    {
        if (args.Pointer.PointerDeviceType == PointerDeviceType.Mouse) HideAfter(350);
    }

    // The native drag handle receives non-client events instead of XAML hover events.
    private void CaptionEntered(InputNonClientPointerSource sender, NonClientPointerEventArgs args)
    {
        if (args.RegionKind == NonClientRegionKind.Caption && args.PointerDeviceType == PointerDeviceType.Mouse)
            _hideTimer.Stop();
    }

    private void CaptionExited(InputNonClientPointerSource sender, NonClientPointerEventArgs args)
    {
        if (args.RegionKind == NonClientRegionKind.Caption && args.PointerDeviceType == PointerDeviceType.Mouse)
            HideAfter(350);
    }

    private void EdgeSwipe(object sender, ManipulationDeltaRoutedEventArgs args)
    {
        if (args.PointerDeviceType is PointerDeviceType.Touch or PointerDeviceType.Pen &&
            args.Cumulative.Translation.Y >= 16)
        {
            ShowCaption(true);
            HideAfter(3000);
            args.Complete();
        }
    }

    private void HideAfter(int milliseconds)
    {
        _hideTimer.Stop();
        _hideTimer.Interval = TimeSpan.FromMilliseconds(milliseconds);
        _hideTimer.Start();
    }

    private void ShowCaption(bool visible)
    {
        _hideTimer.Stop();
        if (PwaCaptionOverlay.IsHitTestVisible == visible) return;
        PwaCaptionOverlay.IsHitTestVisible = visible;
        PwaCaptionOverlay.Opacity = visible ? 1 : 0;
        UpdateDragRegion();

        var visual = ElementCompositionPreview.GetElementVisual(PwaCaptionOverlay);
        var slide = visual.Compositor.CreateSpringVector3Animation();
        slide.DampingRatio = 0.85f;
        slide.Period = TimeSpan.FromMilliseconds(65);
        slide.FinalValue = visible ? Vector3.Zero : HiddenOffset;
        visual.StartAnimation("Translation", slide);
        var fade = visual.Compositor.CreateScalarKeyFrameAnimation();
        fade.Duration = TimeSpan.FromMilliseconds(140);
        fade.InsertKeyFrame(1, visible ? 1 : 0);
        visual.StartAnimation("Opacity", fade);
    }

    private void UpdateDragRegion()
    {
        if (!PwaCaptionOverlay.IsHitTestVisible)
        {
            _nonClient.ClearRegionRects(NonClientRegionKind.Caption);
            return;
        }
        var scale = Root.XamlRoot.RasterizationScale;
        // Register the final layout position, independent of the reveal animation.
        var offset = PwaCaptionOverlay.ActualOffset;
        var origin = DragHandle.TransformToVisual(PwaCaptionOverlay).TransformPoint(default);
        _nonClient.SetRegionRects(NonClientRegionKind.Caption, [new RectInt32(
            (int)Math.Round((offset.X + origin.X) * scale), (int)Math.Round((offset.Y + origin.Y) * scale),
            (int)Math.Round(DragHandle.ActualWidth * scale), (int)Math.Round(DragHandle.ActualHeight * scale))]);
    }

    private void WindowChanged(AppWindow sender, AppWindowChangedEventArgs args)
    {
        if (!args.DidPresenterChange && !args.DidSizeChange) return;
        var maximized = sender.Presenter is OverlappedPresenter { State: OverlappedPresenterState.Maximized };
        MaximizeIcon.Glyph = maximized ? "\uE923" : "\uE922";
        var label = maximized ? "Restore" : "Maximize";
        AutomationProperties.SetName(MaximizeButton, label);
        ToolTipService.SetToolTip(MaximizeButton, label);
    }

    private void MinimizeClicked(object sender, RoutedEventArgs args)
    {
        ShowCaption(false);
        if (AppWindow.Presenter is OverlappedPresenter presenter) presenter.Minimize();
    }

    private void MaximizeClicked(object sender, RoutedEventArgs args)
    {
        if (AppWindow.Presenter is not OverlappedPresenter presenter) return;
        if (presenter.State == OverlappedPresenterState.Maximized) presenter.Restore();
        else presenter.Maximize();
    }

    private void CloseClicked(object sender, RoutedEventArgs args) => Close();

    internal async Task StartAsync(WebView2HostService host)
    {
        await Browser.EnsureCoreWebView2Async(await host.EnvironmentAsync());
        var page = Browser.CoreWebView2;
        host.ApplyMappings(page);
        page.HistoryChanged += (_, _) => Back.IsEnabled = page.CanGoBack;
        page.SourceChanged += (_, _) =>
        {
            if (Uri.TryCreate(page.Source, UriKind.Absolute, out var uri))
                Origin.Text = uri.GetLeftPart(UriPartial.Authority);
        };
        page.NavigationStarting += (_, e) => e.Cancel = !Uri.TryCreate(e.Uri, UriKind.Absolute, out var target)
            || target.Scheme is not ("https" or "http");
        var token = Guid.NewGuid().ToString("N");
        page.WebMessageReceived += (_, args) =>
        {
            if (!_foreground || !Uri.TryCreate(args.Source, UriKind.Absolute, out var origin) || origin.Scheme != "https") return;
            try
            {
                using var message = JsonDocument.Parse(args.WebMessageAsJson);
                var data = message.RootElement;
                if (data.ValueKind == JsonValueKind.Object && data.TryGetProperty("wedged", out var key) &&
                    key.ValueKind == JsonValueKind.String && key.ValueEquals(token)) host.ForwardToast(data, origin);
            }
            catch (JsonException) { }
        };
        await page.AddScriptToExecuteOnDocumentCreatedAsync(WebView2HostService.PageScript(token));
        page.Navigate(_app.StartUrl);
    }

    private void BackClicked(object sender, RoutedEventArgs args)
    {
        if (Browser.CanGoBack) Browser.GoBack();
    }

    private void ReloadClicked(object sender, RoutedEventArgs args) => Browser.CoreWebView2?.Reload();
}
