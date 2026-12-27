using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Wedged.WinUI.Bridge;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Services;
using Wedged.WinUI.Windows;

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

    [LibraryImport("user32.dll")]
    private static partial nint GetForegroundWindow();

    [LibraryImport("user32.dll")]
    private static partial uint GetWindowThreadProcessId(nint hwnd, out int processId);

    private static bool IsStartOrSearch(nint hwnd)
    {
        if (hwnd == 0 || GetWindowThreadProcessId(hwnd, out var pid) == 0) return false;
        try
        {
            using var owner = Process.GetProcessById(pid);
            return owner.ProcessName is "StartMenuExperienceHost" or "SearchHost";
        }
        catch (Exception ex) when (ex is ArgumentException or InvalidOperationException or System.ComponentModel.Win32Exception)
        {
            // The foreground process may have exited during the lookup.
            return false;
        }
    }

    private static async Task ActivateAtStartupAsync(Window window)
    {
        // Start can return focus to the previous app at the end of its dismissal
        // animation. Let that handoff finish before the first (and only) activation.
        var foreground = GetForegroundWindow();
        if (IsStartOrSearch(foreground))
        {
            var start = Stopwatch.GetTimestamp();
            while (Stopwatch.GetElapsedTime(start).TotalMilliseconds < 500)
            {
                var current = GetForegroundWindow();
                if (current != 0 && current != foreground && !IsStartOrSearch(current)) break;
                await Task.Delay(15);
            }
        }
        window.Activate();
    }

    private Timer? _exitFallback;

    private void ArmExitFallback(int milliseconds)
    {
        // A synchronous native Close can also stall the UI dispatcher.
        _exitFallback ??= new Timer(_ => Environment.Exit(0), null, milliseconds, Timeout.Infinite);
    }

    private void ExitAfterLastWindow()
    {
        ArmExitFallback(300);
        Exit();
    }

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
        var customDb = Option("db-path");
        PlatformServiceRegistry InitializeServices()
        {
            var dbPath = customDb ?? Path.Combine(userDataDir ?? AppPaths.DefaultProfile, "wedged.db");
            ConfigureCoreService(RustCoreBridge.CreateDefaultOrFallback(dbPath));
            var registry = new PlatformServiceRegistry(CoreService, userDataDir);
            ConfigurePlatformServices(registry);
            return registry;
        }

        // Only a PWA launch needs the profile to pick and stamp its window.
        var pwaId = Option("pwa");
        var services = pwaId == null ? null : InitializeServices();
        Window window = services != null && CoreService.ListPwaApps().FirstOrDefault(p => p.Id == pwaId) is { } app
            ? ((PwaService)services.Pwa).CreateWindow(app)
            : new MainWindow();
        MainWindowInstance = window;
        var activation = ActivateAtStartupAsync(window);
        services ??= InitializeServices();
        var pwas = (PwaService)services.Pwa;
        await activation;

        if (userDataDir == null && customDb == null)
        {
            // Keep shell COM and the profile on the UI thread, off the first frame.
            window.DispatcherQueue.TryEnqueue(DispatcherQueuePriority.Low, () =>
            {
                if (MainWindowInstance != window) return;
                try { pwas.RepairVirtualizedShortcuts(); }
                catch (Exception ex) { Debug.WriteLine(ex); }
            });
        }

        if (window is PwaWindow standalone)
        {
            standalone.Closed += (_, _) =>
            {
                MainWindowInstance = null;
                CoreService.Dispose();
                ExitAfterLastWindow();
            };
            try { await standalone.StartAsync((WebView2HostService)services.WebViewHost); }
            catch (Exception ex) { Debug.WriteLine(ex); }
            return;
        }

        if (Option("open-url") is { } url && Uri.TryCreate(url, UriKind.Absolute, out var target)
            && target.Scheme is "https" or "http" or "about") CoreService.OpenTab(url);

        var host = services.WebViewHost;

        bool closing = false, closed = false;
        async Task CleanupAsync()
        {
            await Task.Yield();
            await Task.WhenAll(host.DisposeAsync().AsTask(), services.DevTools.CloseAsync());
        }

        window.AppWindow.Closing += async (_, e) =>
        {
            if (closed) return;
            e.Cancel = true;
            if (closing) return;
            closing = true;
            if (!pwas.HasWindows) ArmExitFallback(800);
            try
            {
                await CleanupAsync().WaitAsync(TimeSpan.FromMilliseconds(500));
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
            finally
            {
                try { CoreService.Dispose(); }
                catch (Exception ex) { Debug.WriteLine(ex); }
                closed = true;
                window.Close();
            }
        };
        window.Closed += (_, _) =>
        {
            MainWindowInstance = null;
            if (pwas.HasWindows) pwas.LastWindowClosed += ExitAfterLastWindow;
            else ExitAfterLastWindow();
        };
        ((MainWindow)window).LoadMainPage();
        try
        {
            await host.InitializeAsync(window);
            if (closing) return;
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
