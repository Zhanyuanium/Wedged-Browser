using System.Text.Json;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Services;
using Windows.Graphics;

namespace Wedged.WinUI.Windows;

public sealed partial class PwaWindow : Window
{
    private readonly PwaAppInfo _app;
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
        catch (Exception ex) when (ex is FileNotFoundException or System.Runtime.InteropServices.COMException)
        {
            // Some desktop hosts cannot register relaunch properties on the HWND.
            System.Diagnostics.Debug.WriteLine(ex);
        }
        if (File.Exists(app.IconPath)) AppWindow.SetIcon(app.IconPath);
        Activated += (_, args) => _foreground = args.WindowActivationState != WindowActivationState.Deactivated;

        Island.AttachWindow(this);
        Island.ConfigureApp(app.Name, Browser);
        Closed += (_, _) => Browser.Close();
    }

    internal async Task StartAsync(WebView2HostService host)
    {
        await Browser.EnsureCoreWebView2Async(await host.EnvironmentAsync());
        var page = Browser.CoreWebView2;
        host.ApplyMappings(page);
        page.NavigationStarting += (_, e) => e.Cancel = !Uri.TryCreate(e.Uri, UriKind.Absolute, out var target)
            || target.Scheme is not ("https" or "http");
        page.NavigationCompleted += (_, args) => PageError.Update(page, args.WebErrorStatus);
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
}
