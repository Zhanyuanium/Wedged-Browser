using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Wedged.WinUI.Bridge;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Services;

namespace Wedged.WinUI;

public partial class App : Application
{
    public static App CurrentApp => (App)Current;

    public IWedgedCoreService CoreService { get; private set; } = new InMemoryFallbackCoreService();
    public IPlatformServiceRegistry? PlatformServices { get; private set; }
    public Window? MainWindowInstance { get; private set; }

    public App()
    {
        InitializeComponent();
    }

    public void ConfigureCoreService(IWedgedCoreService service) => CoreService = service;
    public void ConfigurePlatformServices(IPlatformServiceRegistry registry) => PlatformServices = registry;

    protected override async void OnLaunched(LaunchActivatedEventArgs args)
    {
        var arguments = Environment.GetCommandLineArgs().Skip(1).ToArray();
        string? Option(string name)
        {
            var prefix = $"--{name}=";
            var value = arguments.LastOrDefault(arg => arg.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))?[prefix.Length..];
            return string.IsNullOrWhiteSpace(value) ? null : value;
        }

        var userDataDir = Option("user-data-dir");
        var dbPath = Option("db-path") ?? (userDataDir is not null
            ? Path.Combine(Path.GetFullPath(userDataDir), "wedged.db")
            : null);

        ConfigureCoreService(RustCoreBridge.CreateDefaultOrFallback(dbPath));

        var services = new PlatformServiceRegistry(CoreService, userDataDir);
        ConfigurePlatformServices(services);
        if (Option("pwa") is { } id && CoreService.ListPwaApps().FirstOrDefault(p => p.Id == id) is { } app)
        {
            var standalone = ((PwaService)services.Pwa).CreateWindow(app);
            MainWindowInstance = standalone;
            standalone.AppWindow.Closing += (_, _) => CoreService.Dispose();
            standalone.Activate();
            await standalone.StartAsync((WebView2HostService)services.WebViewHost);
            return;
        }

        if (Option("open-url") is { } url && Uri.TryCreate(url, UriKind.Absolute, out var target)
            && target.Scheme is "https" or "http" or "about") CoreService.OpenTab(url);

        var window = new MainWindow();
        MainWindowInstance = window;
        var host = services.WebViewHost;

        bool closing = false, closed = false;
        window.AppWindow.Closing += async (_, e) =>
        {
            if (closed) return;
            e.Cancel = true;
            if (closing) return;
            closing = true;
            try
            {
                await Task.Yield();
                await services.DevTools.CloseAsync();
                await host.DisposeAsync();
                CoreService.Dispose();
            }
            finally
            {
                closed = true;
                window.Close();
            }
        };
        window.Activate();
        try
        {
            await host.InitializeAsync(window);
            if (Option("open-local-folder") is { } folder)
                await services.LocalProjects.MountAndOpenFolderAsync(folder);
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            if (!closing) window.Title = $"Wedged — {ex.Message}";
        }
    }
}
