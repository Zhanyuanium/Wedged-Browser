using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.UI.Xaml;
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

    [LibraryImport("user32.dll")]
    private static partial int BringWindowToTop(nint hwnd);

    [LibraryImport("user32.dll")]
    private static partial int SetForegroundWindow(nint hwnd);

    [LibraryImport("user32.dll")]
    private static partial nint GetForegroundWindow();

    private static void BringForward(Window window)
    {
        var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(window);
        window.AppWindow.MoveInZOrderAtTop();
        BringWindowToTop(hwnd);
        SetForegroundWindow(hwnd);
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
        var startup = Stopwatch.StartNew();
        var arguments = Environment.GetCommandLineArgs().Skip(1).ToArray();
        string? Option(string name)
        {
            var prefix = $"--{name}=";
            var value = arguments.LastOrDefault(arg => arg.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))?[prefix.Length..];
            return string.IsNullOrWhiteSpace(value) ? null : value;
        }

        var userDataDir = Option("user-data-dir");
        var dbPath = Option("db-path") ?? Path.Combine(userDataDir ?? AppPaths.DefaultProfile, "wedged.db");

        ConfigureCoreService(RustCoreBridge.CreateDefaultOrFallback(dbPath));

        var services = new PlatformServiceRegistry(CoreService, userDataDir);
        ConfigurePlatformServices(services);
        var pwas = (PwaService)services.Pwa;
        if (userDataDir == null && Option("db-path") == null) pwas.RepairVirtualizedShortcuts();
        if (Option("pwa") is { } id && CoreService.ListPwaApps().FirstOrDefault(p => p.Id == id) is { } app)
        {
            var standalone = pwas.CreateWindow(app);
            MainWindowInstance = standalone;
            standalone.Closed += (_, _) =>
            {
                CoreService.Dispose();
                ExitAfterLastWindow();
            };
            standalone.Activate();
            BringForward(standalone);
            try { await standalone.StartAsync((WebView2HostService)services.WebViewHost); }
            catch (Exception ex) { Debug.WriteLine(ex); }
            return;
        }

        if (Option("open-url") is { } url && Uri.TryCreate(url, UriKind.Absolute, out var target)
            && target.Scheme is "https" or "http" or "about") CoreService.OpenTab(url);

        var window = new MainWindow();
        MainWindowInstance = window;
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
        window.Activate();
        BringForward(window);
        try
        {
            await host.InitializeAsync(window);
            if (closing) return;
            if (startup.ElapsedMilliseconds < 2000 && GetForegroundWindow() != WinRT.Interop.WindowNative.GetWindowHandle(window))
                BringForward(window);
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
