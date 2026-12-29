using System.Collections.Concurrent;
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
    private const int SwRestore = 9;
    private static readonly ConcurrentQueue<ActivationPayload> PendingExternalPayloads = new();

    public static App CurrentApp => (App)Current;

    public IWedgedCoreService CoreService { get; private set; } = new InMemoryFallbackCoreService();
    public IPlatformServiceRegistry? PlatformServices { get; private set; }
    public Window? MainWindowInstance { get; private set; }

    private DispatcherQueue? _uiDispatcher;
    private bool _shellReady;
    private bool _closing;

    public App()
    {
        InitializeComponent();
    }

    public void ConfigureCoreService(IWedgedCoreService service) => CoreService = service;
    public void ConfigurePlatformServices(IPlatformServiceRegistry registry) => PlatformServices = registry;

    internal static void EnqueueExternalPayload(ActivationPayload payload)
    {
        PendingExternalPayloads.Enqueue(payload);
        if (Current is App app)
        {
            app.ScheduleDrainExternalPayloads();
        }
    }

    [LibraryImport("user32.dll")]
    private static partial nint GetForegroundWindow();

    [LibraryImport("user32.dll")]
    private static partial uint GetWindowThreadProcessId(nint hwnd, out int processId);

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool IsIconic(nint hwnd);

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool ShowWindow(nint hwnd, int cmdShow);

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool SetForegroundWindow(nint hwnd);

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

    private static void BringWindowToFront(Window window)
    {
        try
        {
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(window);
            if (hwnd != 0)
            {
                if (IsIconic(hwnd))
                {
                    ShowWindow(hwnd, SwRestore);
                }
                SetForegroundWindow(hwnd);
            }
            window.Activate();
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
        }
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

    private void ScheduleDrainExternalPayloads()
    {
        if (!_shellReady || _closing || _uiDispatcher is null)
        {
            return;
        }

        _uiDispatcher.TryEnqueue(async () => await DrainExternalPayloadsAsync());
    }

    private async Task DrainExternalPayloadsAsync()
    {
        if (!_shellReady || _closing || MainWindowInstance is not { } window || PlatformServices is not { } services)
        {
            return;
        }

        while (!_closing && PendingExternalPayloads.TryDequeue(out var payload))
        {
            BringWindowToFront(window);
            try
            {
                if (!string.IsNullOrWhiteSpace(payload.LocalFolder))
                {
                    await services.LocalProjects.MountAndOpenFolderAsync(payload.LocalFolder);
                }

                TabNodeSnapshot? lastOpened = null;
                for (var i = 0; i < payload.Targets.Count; i++)
                {
                    var isLast = i == payload.Targets.Count - 1;
                    lastOpened = CoreService.OpenTab(payload.Targets[i], activate: isLast);
                }

                if (lastOpened is not null)
                {
                    await services.WebViewHost.ActivateTabAsync(lastOpened.Id, lastOpened.Url);
                }
            }
            catch (Exception ex)
            {
                Debug.WriteLine(ex);
            }
        }
    }

    protected override async void OnLaunched(LaunchActivatedEventArgs args)
    {
        var arguments = Environment.GetCommandLineArgs().Skip(1).ToArray();
        var userDataDir = ActivationRouter.FindOption(arguments, "user-data-dir");
        var customDb = ActivationRouter.FindOption(arguments, "db-path");
        PlatformServiceRegistry InitializeServices()
        {
            var dbPath = customDb ?? Path.Combine(userDataDir ?? AppPaths.DefaultProfile, "wedged.db");
            ConfigureCoreService(RustCoreBridge.CreateDefaultOrFallback(dbPath));
            var registry = new PlatformServiceRegistry(CoreService, userDataDir);
            ConfigurePlatformServices(registry);
            return registry;
        }

        // Only a PWA launch needs the profile to pick and stamp its window.
        var pwaId = ActivationRouter.FindOption(arguments, "pwa");
        var services = pwaId == null ? null : InitializeServices();
        Window window = services != null && CoreService.ListPwaApps().FirstOrDefault(p => p.Id == pwaId) is { } app
            ? ((PwaService)services.Pwa).CreateWindow(app)
            : new MainWindow();
        MainWindowInstance = window;
        _uiDispatcher = window.DispatcherQueue;

        var activation = ActivateAtStartupAsync(window);
        var initialPayloadTask = Task.Run(() =>
            ActivationRouter.FromActivationArgsAsync(Program.InitialActivationArgs, arguments));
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

        var initialPayload = await initialPayloadTask;
        for (var i = 0; i < initialPayload.Targets.Count; i++)
        {
            var isLast = i == initialPayload.Targets.Count - 1;
            CoreService.OpenTab(initialPayload.Targets[i], activate: isLast);
        }

        var host = services.WebViewHost;

        var closed = false;
        async Task CleanupAsync()
        {
            await Task.Yield();
            await Task.WhenAll(host.DisposeAsync().AsTask(), services.DevTools.CloseAsync());
        }

        window.AppWindow.Closing += async (_, e) =>
        {
            if (closed) return;
            e.Cancel = true;
            if (_closing) return;
            _closing = true;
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
            _shellReady = false;
            MainWindowInstance = null;
            if (pwas.HasWindows) pwas.LastWindowClosed += ExitAfterLastWindow;
            else ExitAfterLastWindow();
        };
        ((MainWindow)window).LoadMainPage();
        try
        {
            await host.InitializeAsync(window);
            if (_closing) return;
            if (!string.IsNullOrWhiteSpace(initialPayload.LocalFolder))
            {
                await services.LocalProjects.MountAndOpenFolderAsync(initialPayload.LocalFolder);
            }
            if (Program.InitialActivationArgs?.Kind == Microsoft.Windows.AppLifecycle.ExtendedActivationKind.ShareTarget)
            {
                BringWindowToFront(window);
            }
            _shellReady = true;
            await DrainExternalPayloadsAsync();
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            if (!_closing) window.Title = $"Wedged — {ex.Message}";
        }
    }
}
