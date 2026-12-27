using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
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

        var services = new PlatformServiceRegistry(CoreService, Option("user-data-dir"));
        ConfigurePlatformServices(services);
        if (Option("pwa") is { } id && CoreService.ListPwaApps().FirstOrDefault(p => p.Id == id) is { } app)
        {
            var standalone = ((PwaService)services.Pwa).CreateWindow(app);
            MainWindowInstance = standalone;
            standalone.Activate();
            await standalone.StartAsync((WebView2HostService)services.WebViewHost);
            return;
        }

        if (Option("open-url") is { } url && Uri.TryCreate(url, UriKind.Absolute, out var target)
            && target.Scheme is "https" or "http" or "about") CoreService.OpenTab(url);

        var window = new MainWindow();
        MainWindowInstance = window;
        var host = services.WebViewHost;
        // The initial worktree has only a placeholder page. The responsive shell
        // owns mounting once its dedicated viewport slot is present.
        if (window.Content is Grid root && root.Children.OfType<Frame>().FirstOrDefault()?.Content is MainPage page
            && page.Content is Grid { Children.Count: 1 } grid && grid.Children[0] is TextBlock { Text: "Wedged" })
        {
            grid.Children.Add(host.PersistentViewportHost);
            host.NewTabRequested += async (address, parent) =>
            {
                var opened = CoreService.OpenTab(address, parentTabId: parent);
                await host.ActivateTabAsync(opened.Id, opened.Url);
            };
        }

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
            else
            {
                var vm = CoreService.GetViewModel();
                var active = vm.Spaces.SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs)).FirstOrDefault(t => t.Id == vm.ActiveTabId);
                if (active != null) await host.ActivateTabAsync(active.Id, active.Url);
            }
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            if (!closing) window.Title = $"Wedged — {ex.Message}";
        }
    }
}
