using System.Diagnostics;
using System.Runtime.InteropServices;
using Microsoft.UI.Windowing;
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
    private static partial int ShowWindow(nint hwnd, int command);

    [LibraryImport("user32.dll")]
    private static partial int SetWindowPos(nint hwnd, nint insertAfter, int x, int y, int width, int height, uint flags);

    [LibraryImport("user32.dll")]
    private static partial int IsIconic(nint hwnd);

    [StructLayout(LayoutKind.Sequential)]
    private struct LastInputInfo
    {
        public uint Size;
        public uint Time;
    }

    [LibraryImport("user32.dll")]
    private static partial int GetLastInputInfo(ref LastInputInfo info);

    [LibraryImport("user32.dll")]
    private static partial int BringWindowToTop(nint hwnd);

    [LibraryImport("user32.dll")]
    private static partial int SetForegroundWindow(nint hwnd);

    [LibraryImport("user32.dll")]
    private static partial nint GetForegroundWindow();

    [LibraryImport("user32.dll")]
    private static partial nint GetWindow(nint hwnd, uint command);

    private static bool IsBehind(nint hwnd, nint foreground)
    {
        // The previous application can still own keyboard focus even after
        // the pulse succeeded. Only retry if it also covers our window.
        const uint previous = 3; // GW_HWNDPREV
        var visited = new HashSet<nint>();
        for (var above = GetWindow(hwnd, previous); above != 0 && visited.Add(above); above = GetWindow(above, previous))
        {
            if (above == foreground) return true;
        }
        return false;
    }

    private static void RaiseWindow(Window window, nint hwnd)
    {
        // Foreground activation can be denied to an execution alias. Promote and
        // immediately demote to put the HWND at the front of the normal band.
        const uint flags = 0x0002 | 0x0001 | 0x0040; // SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW
        SetWindowPos(hwnd, -1, 0, 0, 0, 0, flags); // HWND_TOPMOST
        if (SetWindowPos(hwnd, -2, 0, 0, 0, 0, flags) == 0 && // HWND_NOTOPMOST
            window.AppWindow.Presenter is OverlappedPresenter presenter)
            presenter.IsAlwaysOnTop = false;
        BringWindowToTop(hwnd);
        SetForegroundWindow(hwnd);
    }

    private static void ActivateAtStartup(Window window, Stopwatch startup)
    {
        var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(window);
        ShowWindow(hwnd, 1); // SW_SHOWNORMAL
        window.Activate();
        RaiseWindow(window, hwnd);

        // Allow the first XAML/WebView frame to settle. Never undo a minimize,
        // foreground switch or new user input (including a click in the previous app).
        var foreground = GetForegroundWindow();
        var input = new LastInputInfo { Size = (uint)Marshal.SizeOf<LastInputInfo>() };
        if (GetLastInputInfo(ref input) == 0) return;
        var timer = window.DispatcherQueue.CreateTimer();
        timer.IsRepeating = false;
        timer.Interval = TimeSpan.FromMilliseconds(150);
        timer.Tick += (_, _) =>
        {
            window.Closed -= StopCheck;
            if (startup.ElapsedMilliseconds >= 1500 || IsIconic(hwnd) != 0 ||
                GetForegroundWindow() != foreground || foreground == hwnd) return;
            var current = new LastInputInfo { Size = input.Size };
            if (GetLastInputInfo(ref current) != 0 && current.Time == input.Time && IsBehind(hwnd, foreground))
                RaiseWindow(window, hwnd);
        };
        window.Closed += StopCheck;
        timer.Start();

        void StopCheck(object sender, WindowEventArgs args) => timer.Stop();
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
            ActivateAtStartup(standalone, startup);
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
        ActivateAtStartup(window, startup);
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
