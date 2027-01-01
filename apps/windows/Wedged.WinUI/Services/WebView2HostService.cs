using System.Diagnostics;
using System.Numerics;
using System.Text.Json;
using Microsoft.UI.Composition;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using Microsoft.Web.WebView2.Core;
using Wedged.WinUI.Contracts;
using Windows.Foundation;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService : IWebViewHostService
{
    private sealed class Tab(string id, CoreWebView2 page, CoreWebView2CompositionController? controller, WebView2? control)
    {
        public string Id { get; } = id;
        public CoreWebView2 Page { get; } = page;
        public CoreWebView2CompositionController? Controller { get; } = controller;
        public WebView2? Control { get; } = control;
        public ContainerVisual? Surface { get; init; }
        public NavigationHistorySnapshot? Restore;
        public double Scroll;
        public double ScrollRange;
        public bool Loading;
        public TaskCompletionSource FirstDocument { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool DomReady;
        public bool IsComposing;
        public bool Closed;
        public int NavigationVersion;
        public CoreWebView2WebErrorStatus LoadStatus;
        public int IconVersion;
        public string[]? IconUrls;
        public ChromeClearance? AppliedClearance;
        public Task<byte[]?>? Capture;
        public PwaManifestCandidate? Manifest;
    }

    private readonly IWedgedCoreService _core;
    private readonly Viewport _viewport = new();
    private readonly Dictionary<string, Tab> _tabs = new();
    private readonly Dictionary<string, LocalProjectInfo> _projects = new();
    private readonly SemaphoreSlim _transition = new(1);
    private readonly WebViewProcessLifetime _lifetime;
    private readonly DispatcherQueueTimer _timer;
    private Task<CoreWebView2Environment>? _environmentTask;
    private Task? _initialization;
    private CoreWebView2Environment? _environment;
    private CoreWebView2ControllerWindowReference? _window;
    private CoreWebView2CompositionController? _profileController;
    private ContainerVisual? _slot;
    private CompositionRoundedRectangleGeometry? _geometry;
    private XamlRoot? _root;
    private Tab? _active;
    private string? _requestedTab;
    private readonly record struct ChromeClearance(double TopLayout, double TopFixed, double BottomLayout, double BottomFixed);
    private ChromeClearance _clearance;
    private float _radius;
    private bool _useWinUiBridge;
    private bool _disposed;
    private bool _foreground = true;

    public UIElement PersistentViewportHost => _viewport;
    public event Action<double, double>? ActiveViewportScrollChanged;
    public event Action<string, string?>? NewTabRequested;
    internal event Action<CoreWebView2?, CoreWebView2WebErrorStatus>? LoadStatusChanged;
    public event Action<string, PwaManifestCandidate?>? PwaManifestDetected;
    internal Func<string, CoreWebView2, Task>? PrepareTabAsync { get; set; }
    internal event Action<string, CoreWebView2>? TabRemoved;
    internal Action<string, string, string?>? Toast { get; set; }
    internal string UserDataFolder { get; }
    internal string? CustomUserDataFolder { get; }
    internal async Task<CoreWebView2Profile> GetProfileAsync()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if ((_active ?? _tabs.Values.FirstOrDefault()) is { } tab) return tab.Page.Profile;
        if (_profileController != null) return _profileController.CoreWebView2.Profile;
        // A controller owns the default profile even when the start page has no tabs.
        if (_initialization == null) throw new InvalidOperationException("The browser window is still initializing.");
        await _initialization;
        ObjectDisposedException.ThrowIf(_disposed, this);
        var options = _environment!.CreateCoreWebView2ControllerOptions();
        options.IsInPrivateModeEnabled = App.CurrentApp.IsPrivateWindow;
        var controller = await _environment.CreateCoreWebView2CompositionControllerAsync(_window, options);
        if (_disposed || _profileController != null) controller.Close();
        else
        {
            controller.IsVisible = false;
            _profileController = controller;
        }
        ObjectDisposedException.ThrowIf(_disposed, this);
        return _profileController!.CoreWebView2.Profile;
    }

    internal void RefreshActivePageForExtensions()
    {
        try
        {
            if (!_disposed && _active is { } tab && IsNavigablePage(tab.Page.Source)) tab.Page.Reload();
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }

    internal CoreWebView2? Lookup(string tabId) => _tabs.GetValueOrDefault(tabId)?.Page;
    internal string? ActiveId => _active?.Id;
    public string GetDevToolsPortFilePath()
    {
        var direct = Path.Combine(UserDataFolder, "DevToolsActivePort");
        var runtime = Path.Combine(UserDataFolder, "EBWebView", "DevToolsActivePort");
        return File.Exists(runtime) ? runtime : direct;
    }
    public string? GetActiveTabUrl() => _active?.Page.Source;

    internal WebView2HostService(IWedgedCoreService core, string? directory)
    {
        _core = core;
        CustomUserDataFolder = directory == null ? null : Path.GetFullPath(directory);
        UserDataFolder = CustomUserDataFolder ?? Path.Combine(AppPaths.DefaultProfile, "UserData");
        _lifetime = new WebViewProcessLifetime(UserDataFolder);
        foreach (var project in core.GetViewModel().LocalProjects) _projects[project.VirtualHost] = project;
        _previewTimer = _viewport.DispatcherQueue.CreateTimer();
        _previewTimer.IsRepeating = false;
        _previewTimer.Tick += (_, _) => OnPreviewTimerTick();
        _timer = _viewport.DispatcherQueue.CreateTimer();
        _timer.Interval = TimeSpan.FromSeconds(30);
        _timer.IsRepeating = false;
        _timer.Tick += PolicyTick;
        _viewport.Loaded += (_, _) =>
        {
            _root = _viewport.XamlRoot;
            _root.Changed += OnRootChanged;
            Resize();
        };
        _viewport.Unloaded += (_, _) =>
        {
            if (_root != null) _root.Changed -= OnRootChanged;
            _root = null;
        };
        _viewport.SizeChanged += (_, _) =>
        {
            Resize();
            if (_active != null) SchedulePreview(_active);
        };
        WireInput();
    }

    // The window and all WebView2 clients share the UI dispatcher and this profile.
    internal Task<CoreWebView2Environment> EnvironmentAsync()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_environmentTask is { IsFaulted: true } or { IsCanceled: true }) _environmentTask = null;
        return _environmentTask ??= CreateEnvironmentAsync();
    }

    private async Task<CoreWebView2Environment> CreateEnvironmentAsync()
    {
        Directory.CreateDirectory(UserDataFolder);
        _lifetime.Acquire();
        return await CoreWebView2Environment.CreateWithOptionsAsync(null, UserDataFolder, new CoreWebView2EnvironmentOptions
        {
            AreBrowserExtensionsEnabled = true,
            ScrollBarStyle = CoreWebView2ScrollbarStyle.FluentOverlay,
            AdditionalBrowserArguments = "--enable-features=FluentOverlayScrollbar " +
                "--disable-features=SpareRenderer,SpareRendererForSitePerProcess,BackForwardCache --remote-debugging-port=0"
        });
    }

    public Task InitializeAsync(Window hostWindow)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_initialization is { IsFaulted: true } or { IsCanceled: true }) _initialization = null;
        return _initialization ??= InitializeWindowAsync(hostWindow);
    }

    private async Task InitializeWindowAsync(Window hostWindow)
    {
        if (_window == null)
        {
            var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(hostWindow);
            _window = CoreWebView2ControllerWindowReference.CreateFromWindowHandle((ulong)hwnd);
            hostWindow.Activated += (_, e) => _foreground = e.WindowActivationState != WindowActivationState.Deactivated;
            hostWindow.AppWindow.Changed += (_, e) =>
            {
                if (e.DidPositionChange) _active?.Controller?.NotifyParentWindowPositionChanged();
            };
            var compositor = ElementCompositionPreview.GetElementVisual(_viewport).Compositor;
            _slot = compositor.CreateContainerVisual();
            _geometry = compositor.CreateRoundedRectangleGeometry();
            _slot.Clip = compositor.CreateGeometricClip(_geometry);
            ElementCompositionPreview.SetElementChildVisual(_viewport, _slot);
        }
        var environment = await EnvironmentAsync();
        if (_disposed) return;
        _environment = environment;
        _timer.Start();
    }

    internal void RegisterProject(LocalProjectInfo info)
    {
        _projects[info.VirtualHost] = info;
        foreach (var tab in _tabs.Values) Map(tab.Page, info);
    }

    internal void ApplyMappings(CoreWebView2 page)
    {
        foreach (var project in _projects.Values) Map(page, project);
    }

    private static void Map(CoreWebView2 page, LocalProjectInfo info) =>
        page.SetVirtualHostNameToFolderMapping(info.VirtualHost, info.FolderPath, CoreWebView2HostResourceAccessKind.Allow);

    private async Task<Tab> CreateTabAsync(string id)
    {
        if (_initialization == null) throw new InvalidOperationException("Initialize the viewport first.");
        await _initialization;
        ObjectDisposedException.ThrowIf(_disposed, this);
        var environment = _environment!;
        var options = environment.CreateCoreWebView2ControllerOptions();
        options.IsInPrivateModeEnabled = App.CurrentApp.IsPrivateWindow;
        if (!_useWinUiBridge)
        {
            var controller = await environment.CreateCoreWebView2CompositionControllerAsync(_window, options);
            if (_disposed)
            {
                controller.Close();
                throw new ObjectDisposedException(nameof(WebView2HostService));
            }
            controller.ShouldDetectMonitorScaleChanges = false;
            controller.IsVisible = false;
            var surface = _slot!.Compositor.CreateContainerVisual();
            try
            {
                // Give each controller its own root so a returning page can
                // compose over the outgoing one without taking its surface.
                surface.RelativeSizeAdjustment = Vector2.One;
                controller.RootVisualTarget = surface;
                controller.DefaultBackgroundColor = Microsoft.UI.Colors.Transparent;
                WireFocus(controller);
                return new Tab(id, controller.CoreWebView2, controller, null) { Surface = surface };
            }
            catch (Exception ex) when (ex.HResult is unchecked((int)0x80004002) or unchecked((int)0x80070057))
            {
                // Some runtimes accept only Windows.UI.Composition. WinUI's WebView2
                // supplies the system composition bridge and forwards input itself.
                controller.Close();
                surface.Dispose();
                _useWinUiBridge = true;
                _viewport.IsTabStop = false;
                // Clip the entire persistent host. WinUI owns the inner placement
                // visual and may recreate it when reattaching a suspended tab.
                var hostVisual = ElementCompositionPreview.GetElementVisual(_viewport);
                hostVisual.Clip = hostVisual.Compositor.CreateGeometricClip(_geometry);
            }
        }
        // Let the themed viewport show through before Chromium paints.
        var view = new WebView2
        {
            DefaultBackgroundColor = Microsoft.UI.Colors.Transparent,
            Opacity = 0,
            IsHitTestVisible = false
        };
        _viewport.Children.Add(view);
        try
        {
            await view.EnsureCoreWebView2Async(environment, options);
            ObjectDisposedException.ThrowIf(_disposed, this);
            return new Tab(id, view.CoreWebView2, null, view);
        }
        catch
        {
            _viewport.Children.Remove(view);
            view.Close();
            throw;
        }
    }

    public Task ActivateTabAsync(string tabId, string url) => OpenAsync(tabId, url, true);

    internal async Task OpenAsync(string tabId, string url, bool activate)
    {
        if (activate) _requestedTab = tabId;
        await _transition.WaitAsync();
        try
        {
            if (_disposed || (activate && _requestedTab != tabId)) return;
            if (_active?.Id == tabId) return;
            var created = !_tabs.TryGetValue(tabId, out var tab);
            if (tab == null)
            {
                tab = await CreateTabAsync(tabId);
                if (!activate && tab.Control != null) _viewport.Children.Remove(tab.Control);
                _tabs.Add(tabId, tab);
                try
                {
                    ApplyMappings(tab.Page);
                    if (PrepareTabAsync != null) await PrepareTabAsync(tabId, tab.Page);
                    if (_disposed) return;
                    await InstrumentAsync(tab);
                    tab.Page.ContentLoading += (_, _) =>
                    {
                        // The extension probe uses this same controller. Keep it
                        // hidden until the first real document replaces the probe.
                        if (!_disposed && !tab.Closed && tab.FirstDocument.TrySetResult() && _active == tab)
                            ShowDocument(tab);
                        tab.DomReady = false;
                        tab.AppliedClearance = null;
                        tab.IsComposing = false;
                    };
                    tab.Page.NavigationCompleted += async (_, args) =>
                    {
                        if (args.IsSuccess && !_disposed && !tab.Closed && tab == _active)
                            await SyncClearanceAsync(tab);
                    };
                    if (_disposed) return;
                    // A background tab can have navigated since its last scroll snapshot.
                    NavigationHistorySnapshot? snapshot = null;
                    try { snapshot = _core.GetTabHistorySnapshot(tabId); }
                    catch (Exception ex) { Debug.WriteLine(ex); }
                    if (snapshot != null && (uint)snapshot.CurrentIndex < snapshot.Entries.Count &&
                        Uri.TryCreate(snapshot.Entries[snapshot.CurrentIndex].Url, UriKind.Absolute, out var saved) &&
                        saved.Scheme is "https" or "http" or "file")
                    {
                        if (string.IsNullOrWhiteSpace(url) || url == "about:blank") url = saved.AbsoluteUri;
                        if (url == saved.AbsoluteUri) tab.Restore = snapshot;
                    }
                    if (string.IsNullOrWhiteSpace(url)) url = "about:blank";
                }
                catch
                {
                    Release(tab);
                    throw;
                }
            }
            if (tab.Page.IsSuspended) tab.Page.Resume();
            tab.Page.MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Normal;
            if (created && tab.Page.Source.StartsWith("chrome-extension://", StringComparison.Ordinal) &&
                Uri.TryCreate(url, UriKind.Absolute, out var target) && target.Scheme is "https" or "http" or "about")
            {
                var literal = JsonSerializer.Serialize(url, WedgedJsonContext.Default.String);
                // A failed or interrupted extension probe has no script context.
                var replaced = await tab.Page.ExecuteScriptAsync($"(location.replace({literal}), true)");
                if (!_disposed && replaced != "true" && tab.Page.Source.StartsWith("chrome-extension://", StringComparison.Ordinal))
                    Navigate(tab, url);
            }
            else if (created) Navigate(tab, url);
            if (_disposed) return;
            if (activate && _requestedTab != tabId)
            {
                activate = false;
                if (tab.Control != null) _viewport.Children.Remove(tab.Control);
            }
            if (activate)
            {
                await PresentAsync(tab, created);
                if (_disposed) return;
                if (!created) SchedulePreview(tab);
                PwaManifestDetected?.Invoke(tab.Id, tab.Manifest);
            }
            _core.SetTabMemoryTier(tabId, TabMemoryTier.Active);
        }
        catch (Exception) when (_disposed) { }
        finally { _transition.Release(); }
    }

    private async Task PresentAsync(Tab tab, bool created)
    {
        var previous = _active;
        _previewTimer.Stop();
        _viewport.ReleasePointerCaptures();
        if (previous != null && GetCachedTabPreview(previous.Id) == null)
            _ = CaptureTabPreviewAsync(previous.Id);

        // The outgoing surface stays underneath even on a cache miss (for example,
        // switching before the scroll idle timer or the JPEG decoder finishes).
        if (tab.Surface != null) _slot!.Children.InsertAtTop(tab.Surface);
        if (!created && tab.Control != null) _viewport.Children.Add(tab.Control);
        if (previous?.Control != null) previous.Control.IsHitTestVisible = false;
        _active = tab;
        LoadStatusChanged?.Invoke(tab.Page, tab.LoadStatus);
        try
        {
            Resize();
            if (tab.FirstDocument.Task.IsCompleted) ShowDocument(tab);
            if (!created) _ = SyncClearanceAsync(tab);
            if (previous != null) await WaitForFrameAsync(tab);
        }
        finally
        {
            if (previous is { Closed: false }) Unmount(previous);
        }
    }

    private async Task WaitForFrameAsync(Tab tab)
    {
        // Visibility and a completed controller attach do not imply a painted
        // surface. Wait for XAML layout, a browser paint opportunity and the
        // composition commit. A hidden window must not block the tab queue.
        var rendered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        void OnRendered(object? sender, object args) => rendered.TrySetResult();
        CompositionTarget.Rendered += OnRendered;
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromMilliseconds(500));
            await tab.FirstDocument.Task.WaitAsync(timeout.Token);
            await rendered.Task.WaitAsync(timeout.Token);
            if (_disposed || tab.Closed) return;
            using var frame = await EvaluateAsync(tab.Page, """
                new Promise(resolve => {
                    const paint = () => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true)));
                    if (document.readyState === 'loading')
                        addEventListener('DOMContentLoaded', paint, {once: true});
                    else paint();
                })
                """).WaitAsync(timeout.Token);
            if (!_disposed && _slot != null)
                await _slot.Compositor.RequestCommitAsync().AsTask().WaitAsync(timeout.Token);
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) { Debug.WriteLine(ex); }
        finally { CompositionTarget.Rendered -= OnRendered; }
    }

    private static void ShowDocument(Tab tab)
    {
        if (tab.Controller != null) tab.Controller.IsVisible = true;
        if (tab.Control is { } view)
        {
            view.Opacity = 1;
            view.IsHitTestVisible = true;
        }
    }

    private void Detach()
    {
        if (_active is not { } tab) return;
        _previewTimer.Stop();
        _active = null;
        LoadStatusChanged?.Invoke(null, default);
        _viewport.ReleasePointerCaptures();
        Unmount(tab);
    }

    private void Unmount(Tab tab)
    {
        if (tab.Controller != null)
        {
            tab.Controller.IsVisible = false;
            _slot!.Children.Remove(tab.Surface!);
        }
        if (tab.Control != null) _viewport.Children.Remove(tab.Control);
    }

    private void OnRootChanged(XamlRoot sender, XamlRootChangedEventArgs args) => Resize();
    public void SetViewportCornerRadius(float radiusDip)
    {
        _radius = Math.Max(0, radiusDip);
        Resize();
    }

    private void Resize()
    {
        if (_root == null || _slot == null || _geometry == null) return;
        var width = (float)_viewport.ActualWidth;
        var height = (float)_viewport.ActualHeight;
        var scale = (float)_root.RasterizationScale;
        var factor = _useWinUiBridge ? 1 : scale;
        var size = new Vector2(width, height) * factor;
        var radius = new Vector2(Math.Min(_radius, Math.Min(width, height) / 2) * factor);
        if (_geometry.Size != size) _geometry.Size = _slot.Size = size;
        if (_geometry.CornerRadius != radius) _geometry.CornerRadius = radius;
        if (_active?.Controller is not { } controller) return;
        var origin = _viewport.TransformToVisual(null).TransformPoint(default);
        var bounds = new Rect(Math.Ceiling(origin.X * scale), Math.Ceiling(origin.Y * scale),
            Math.Ceiling(size.X), Math.Ceiling(size.Y));
        _slot.Scale = new Vector3(1 / scale, 1 / scale, 1);
        if (controller.RasterizationScale != scale) controller.RasterizationScale = scale;
        if (controller.Bounds != bounds) controller.Bounds = bounds;
    }

    private static void Navigate(Tab tab, string url)
    {
        var target = LocalFileUri.TryNormalize(url, out var fileUri) ? fileUri : url;
        tab.Page.Navigate(target);
    }

    public Task NavigateActiveAsync(string url)
    {
        if (_active != null) Navigate(_active, url);
        return Task.CompletedTask;
    }

    public Task GoBackAsync()
    {
        if (_active?.Page is { CanGoBack: true } page) page.GoBack();
        return Task.CompletedTask;
    }

    public Task GoForwardAsync()
    {
        if (_active?.Page is { CanGoForward: true } page) page.GoForward();
        return Task.CompletedTask;
    }

    private static readonly TimeSpan HistoryTimeout = TimeSpan.FromMilliseconds(300);

    private static async Task<NavigationHistorySnapshot> ReadHistoryAsync(Tab tab)
    {
        using var result = JsonDocument.Parse(await tab.Page.CallDevToolsProtocolMethodAsync("Page.getNavigationHistory", "{}"));
        var history = result.RootElement;
        var entries = history.GetProperty("entries").EnumerateArray().Select(e =>
            new NavigationHistoryEntry(e.GetProperty("url").GetString()!, e.GetProperty("title").GetString()!)).ToList();
        return new NavigationHistorySnapshot(history.GetProperty("currentIndex").GetInt32(), entries, 0, tab.Scroll);
    }

    public async Task<NavigationHistorySnapshot?> GetLiveNavigationHistoryAsync()
    {
        if (_disposed || _active is not { } tab) return null;
        try
        {
            var snapshot = await ReadHistoryAsync(tab).WaitAsync(HistoryTimeout);
            return !_disposed && _active == tab ? snapshot : null;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return null;
        }
    }

    public async Task<bool> NavigateToHistoryIndexAsync(int entryIndex)
    {
        if (_disposed || _active is not { } tab || entryIndex < 0) return false;
        try
        {
            // Both CDP calls share one deadline. Never issue a late jump after a tab switch or timeout.
            using var timeout = new CancellationTokenSource(HistoryTimeout);
            var json = await tab.Page.CallDevToolsProtocolMethodAsync("Page.getNavigationHistory", "{}")
                .AsTask().WaitAsync(timeout.Token);
            using var result = JsonDocument.Parse(json);
            var entries = result.RootElement.GetProperty("entries");
            if (entryIndex >= entries.GetArrayLength() || _disposed || _active != tab || timeout.IsCancellationRequested)
                return false;
            var id = entries[entryIndex].GetProperty("id").GetInt32();
            await tab.Page.CallDevToolsProtocolMethodAsync("Page.navigateToHistoryEntry",
                FormattableString.Invariant($"{{\"entryId\":{id}}}")).AsTask().WaitAsync(timeout.Token);
            return !_disposed && _active == tab;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return false;
        }
    }

    public Task ReloadAsync() { _active?.Page.Reload(); return Task.CompletedTask; }
    public Task StopAsync() { _active?.Page.Stop(); return Task.CompletedTask; }

    public async Task<int> FindInPageAsync(string query, bool forward = true, bool matchCase = false)
    {
        if (string.IsNullOrEmpty(query))
        {
            await ClearFindInPageAsync();
            return 0;
        }
        if (_active is not { } tab) return 0;
        var literal = JsonSerializer.Serialize(query, WedgedJsonContext.Default.String);
        var script = $$"""
            (() => {
                const query = {{literal}};
                const sensitive = {{(matchCase ? "true" : "false")}};
                const backwards = {{(forward ? "false" : "true")}};
                const normalize = s => sensitive ? s : s.toLowerCase();
                const text = normalize(document.body?.innerText ?? "");
                const needle = normalize(query);
                let count = 0;
                for (let i = text.indexOf(needle); i !== -1; i = text.indexOf(needle, i + needle.length))
                    count++;
                if (!window.find(query, sensitive, backwards, true, false, false, false))
                    window.getSelection()?.removeAllRanges();
                return count;
            })()
            """;
        try
        {
            var result = await tab.Page.ExecuteScriptAsync(script);
            return tab == _active && int.TryParse(result, out var count) ? count : 0;
        }
        catch (Exception ex) when (_disposed || tab.Closed || ex is System.Runtime.InteropServices.COMException)
        {
            Debug.WriteLine(ex);
            return 0;
        }
    }

    public async Task ClearFindInPageAsync()
    {
        if (_active is not { } tab) return;
        try { await tab.Page.ExecuteScriptAsync("window.getSelection()?.removeAllRanges()"); }
        catch (Exception ex) when (_disposed || tab.Closed || ex is System.Runtime.InteropServices.COMException)
        {
            Debug.WriteLine(ex);
        }
    }

    public void OpenDownloadsUi()
    {
        if (_active?.Page is { } page)
        {
            page.OpenDefaultDownloadDialog();
            return;
        }
        // Resolve the shell known folder even when the user has moved Downloads.
        using var explorer = Process.Start(new ProcessStartInfo("explorer.exe", "shell:Downloads")
        {
            UseShellExecute = true
        });
    }

    public Task SetTopChromeClearanceAsync(double topClearanceDip) =>
        SetChromeClearanceAsync(topClearanceDip, topClearanceDip, _clearance.BottomLayout, _clearance.BottomFixed);

    public Task SetBottomChromeClearanceAsync(double bottomClearanceDip) =>
        SetChromeClearanceAsync(_clearance.TopLayout, _clearance.TopFixed, bottomClearanceDip, bottomClearanceDip);

    public async Task SetChromeClearanceAsync(double topLayoutDip, double topFixedDip, double bottomLayoutDip, double bottomFixedDip)
    {
        if (!double.IsFinite(topLayoutDip) || !double.IsFinite(topFixedDip) ||
            !double.IsFinite(bottomLayoutDip) || !double.IsFinite(bottomFixedDip)) return;
        _clearance = new(Math.Max(0, topLayoutDip), Math.Max(0, topFixedDip),
            Math.Max(0, bottomLayoutDip), Math.Max(0, bottomFixedDip));
        if (_active is not { } tab || tab.AppliedClearance == _clearance) return;
        // Coalesce updates posted in the same UI turn.
        await Task.Yield();
        if (_active == tab) await SyncClearanceAsync(tab);
    }

    private async Task SyncClearanceAsync(Tab tab)
    {
        var clearance = _clearance;
        if (tab.AppliedClearance == clearance || (tab.Loading && !tab.DomReady) ||
            tab.Closed || _disposed || !IsNavigablePage(tab.Page.Source)) return;
        if (tab.AppliedClearance == null && clearance == default) return;
        // Mark in-flight writes too. A new document invalidates the cached value.
        tab.AppliedClearance = clearance;
        var version = tab.NavigationVersion;
        var layout = FormattableString.Invariant($"{{top:{clearance.TopLayout},bottom:{clearance.BottomLayout}}}");
        var fixedInsets = FormattableString.Invariant($"{{top:{clearance.TopFixed},bottom:{clearance.BottomFixed}}}");
        var script = $$"""
            (() => {
                const root = document.documentElement, body = document.body;
                if (!root || !body) return false;
                const layout = {{layout}};
                let fixed = {{fixedInsets}};
                const previous = document.adoptedStyleSheets.find(s => s.wedgedClearance);
                if (previous) {
                    const last = previous.wedgedClearance;
                    if (last.top === layout.top && last.bottom === layout.bottom) {
                        last.setInsets(fixed);
                        return true;
                    }
                    last.dispose();
                }
                if (!layout.top && !layout.bottom && !fixed.top && !fixed.bottom) return true;

                const sheet = new CSSStyleSheet();
                const attr = 'data-wedged-inset';
                let timer;
                function setInsets(next) {
                    fixed = next;
                    const style = sheet.cssRules[0].style;
                    for (const edge of ['top', 'bottom'])
                        style.setProperty('--wedged-' + edge + '-clearance', fixed[edge] + 'px');
                }
                function reset() {
                    for (const el of document.querySelectorAll('[' + attr + ']')) el.removeAttribute(attr);
                }
                function measure() {
                    // A media query can replace the navigation without changing
                    // the browser insets. Measure the author's unmodified layout.
                    const atEnd = scrollY > 0 && scrollY + innerHeight >= root.scrollHeight - 1;
                    sheet.disabled = true;
                    reset();
                    const rootStyle = getComputedStyle(root), bodyStyle = getComputedStyle(body);
                    let rules = ':root {}';
                    for (const [edge, inset] of Object.entries(layout)) {
                        if (!inset) continue;
                        const pad = parseFloat(bodyStyle['padding-' + edge]) || 0;
                        const scrollPad = parseFloat(rootStyle['scroll-padding-' + edge]) || 0;
                        rules += ':root { scroll-padding-' + edge + ':' +
                            Math.max(scrollPad, inset) + 'px !important; }' +
                            'body { padding-' + edge + ':' + (pad + inset) + 'px !important; }';
                    }
                    // Shift each edge's stack as a unit, retaining the site's gaps.
                    // Sticky elements may not have reached the edge yet.
                    const rulesByOffset = new Set();
                    const controls = [];
                    for (const el of body.querySelectorAll('*')) {
                        const style = getComputedStyle(el);
                        if (style.position !== 'fixed' && style.position !== 'sticky') continue;
                        const rect = el.getBoundingClientRect();
                        if (!rect.height || rect.height >= innerHeight / 2) continue;
                        const top = parseFloat(style.top), bottom = parseFloat(style.bottom);
                        const edge = Number.isNaN(top) || bottom < top ? 'bottom' : 'top';
                        const offset = edge === 'top' ? top : bottom;
                        const inset = Math.max(layout[edge], fixed[edge]);
                        // Include controls stacked immediately above a navigation bar.
                        if (!Number.isFinite(offset) || offset < 0 || offset >= 2 * inset) continue;
                        if (style.position === 'fixed' && el.computedStyleMap().get(edge).toString() === 'auto') continue;
                        const key = edge + '-' + offset;
                        rulesByOffset.add('[' + attr + '="' + key + '"] {' + edge +
                            ':calc(' + offset + 'px + var(--wedged-' + edge + '-clearance)) !important;}');
                        controls.push([el, key]);
                    }
                    for (const [el, key] of controls) el.setAttribute(attr, key);
                    sheet.replaceSync(rules + [...rulesByOffset].join(''));
                    setInsets(fixed);
                    sheet.disabled = false;
                    if (atEnd) scrollTo({top: root.scrollHeight, behavior: 'instant'});
                }
                function resized() {
                    clearTimeout(timer);
                    timer = setTimeout(measure, 150);
                }
                function dispose() {
                    clearTimeout(timer);
                    removeEventListener('resize', resized);
                    reset();
                    document.adoptedStyleSheets = document.adoptedStyleSheets.filter(s => s !== sheet);
                }
                sheet.wedgedClearance = {...layout, setInsets, dispose};
                document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
                measure();
                addEventListener('resize', resized);
                return true;
            })()
            """;
        try
        {
            if (await tab.Page.ExecuteScriptAsync(script) == "true") return;
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
        if (tab.NavigationVersion == version && tab.AppliedClearance == clearance) tab.AppliedClearance = null;
    }

    public Task SuspendTabAsync(string tabId) => TransitionAsync(tabId, TabMemoryTier.Suspended);
    public Task DisposeTabAsync(string tabId) => TransitionAsync(tabId, TabMemoryTier.Disposed);
    public Task CloseTabAsync(string tabId) => TransitionAsync(tabId, null);

    private async Task TransitionAsync(string id, TabMemoryTier? tier, bool automatic = false)
    {
        await _transition.WaitAsync();
        try
        {
            if (_disposed) return;
            if (tier == null) RemovePreview(id);
            if (!_tabs.TryGetValue(id, out var tab) || (automatic && tab == _active)) return;
            if (tab == _active)
            {
                if (tier != null) await RefreshBeforeDetachAsync(tab);
                if (_disposed) return;
                Detach();
            }
            var page = tab.Page;
            if (tier == TabMemoryTier.Suspended)
            {
                page.MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Low;
                if (!page.IsSuspended && !await SuspendAsync(tab))
                {
                    page.MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Normal;
                    return;
                }
            }
            else if (tier == TabMemoryTier.Active)
            {
                if (page.IsSuspended) page.Resume();
                page.MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Normal;
            }
            else
            {
                if (page.IsSuspended) page.Resume();
                if (tier != null) await TrySaveAsync(tab);
                Release(tab);
            }
            if (!_disposed && tier.HasValue) _core.SetTabMemoryTier(id, tier.Value);
        }
        catch (Exception) when (_disposed) { }
        finally { _transition.Release(); }
    }

    private static async Task<bool> SuspendAsync(Tab tab)
    {
        try { return await tab.Page.TrySuspendAsync(); }
        catch (Exception ex) when (tab.Control != null && ex.HResult == unchecked((int)0x8007139F))
        {
            // WinUI defers hiding its composition controller by 200 ms.
            await Task.Delay(250);
            return await tab.Page.TrySuspendAsync();
        }
    }

    private async Task TrySaveAsync(Tab tab, int timeoutMs = 250)
    {
        try { await SaveAsync(tab).WaitAsync(TimeSpan.FromMilliseconds(timeoutMs)); }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }

    private async Task SaveAsync(Tab tab)
    {
        if (tab.Loading || !IsNavigablePage(tab.Page.Source)) return;
        var snapshot = await ReadHistoryAsync(tab);
        if (tab.Closed) return;
        using var offsets = JsonDocument.Parse(await tab.Page.ExecuteScriptAsync("[window.scrollX,window.scrollY]"));
        if (tab.Closed) return;
        var scroll = offsets.RootElement;
        _core.SaveTabHistorySnapshot(tab.Id, scroll.ValueKind == JsonValueKind.Array
            ? snapshot with { ScrollX = scroll[0].GetDouble(), ScrollY = scroll[1].GetDouble() }
            : snapshot);
    }

    private void Release(Tab tab)
    {
        if (tab.Closed) return;
        tab.Closed = true;
        _tabs.Remove(tab.Id);
        TabRemoved?.Invoke(tab.Id, tab.Page);
        if (tab.Control != null)
        {
            _viewport.Children.Remove(tab.Control);
            tab.Control.Close();
        }
        tab.Controller?.Close();
        tab.Surface?.Dispose();
    }

    private async void PolicyTick(DispatcherQueueTimer sender, object args)
    {
        try
        {
            foreach (var (id, tier) in _core.EvaluateMemoryPolicyTick(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()))
                await TransitionAsync(id, tier, automatic: true);
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
        finally { if (!_disposed) _timer.Start(); }
    }

    public long GetEstimatedPrivateMemoryBytes()
    {
        using var current = Process.GetCurrentProcess();
        long bytes = current.PrivateMemorySize64;
        if (_environment != null)
            foreach (var info in _environment.GetProcessInfos())
            {
                try
                {
                    using var process = Process.GetProcessById((int)info.ProcessId);
                    bytes += process.PrivateMemorySize64;
                }
                catch (Exception ex) when (ex is ArgumentException or InvalidOperationException or System.ComponentModel.Win32Exception) { }
            }
        return bytes;
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed) return;
        _disposed = true;
        _previewTimer.Stop();
        _timer.Stop();
        _timer.Tick -= PolicyTick;
        var drain = App.CurrentApp.PlatformServices?.Pwa is PwaService { HasWindows: true }
            ? Task.CompletedTask : _lifetime.DrainAsync(_environment);
        // Never queue shutdown behind a renderer or a pending transition.
        if (_active is { } active && _transition.CurrentCount != 0)
            await TrySaveAsync(active, 55);
        try { Detach(); }
        catch (Exception ex) { Debug.WriteLine(ex); }
        foreach (var tab in _tabs.Values.ToArray())
        {
            try { Release(tab); }
            catch (Exception ex) { Debug.WriteLine(ex); }
        }
        _previews.Clear();
        _recent.Clear();
        _profileController?.Close();
        _profileController = null;
        _environment = null;
        _environmentTask = null;
        _initialization = null;
        _window = null;
        ElementCompositionPreview.SetElementChildVisual(_viewport, null);
        if (_useWinUiBridge) ElementCompositionPreview.GetElementVisual(_viewport).Clip = null;
        _slot?.Dispose();
        _slot = null;
        _geometry?.Dispose();
        _geometry = null;
        await drain;
    }
}
