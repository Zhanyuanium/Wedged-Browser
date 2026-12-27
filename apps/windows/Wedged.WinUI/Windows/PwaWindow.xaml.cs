using System.Text.Json;
using Microsoft.UI.Xaml;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Services;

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
        SetTitleBar(DragStrip);
        Title = app.Name;
        try { PwaShell.StampWindow(WinRT.Interop.WindowNative.GetWindowHandle(this), app, userDataFolder); }
        catch (FileNotFoundException) { } // In-app launch still works with the alias disabled.
        if (File.Exists(app.IconPath)) AppWindow.SetIcon(app.IconPath);
        Activated += (_, args) => _foreground = args.WindowActivationState != WindowActivationState.Deactivated;
        Closed += (_, _) => Browser.Close();
    }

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
