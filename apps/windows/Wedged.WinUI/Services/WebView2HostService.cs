using System.Diagnostics;
using System.Numerics;
using System.Text.Json;
using Microsoft.UI.Composition;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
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
        public NavigationHistorySnapshot? Restore;
        public double Scroll;
        public bool Loading;
        public bool Closed;
        public bool Suggested;
        public int NavigationVersion;
        public Task<byte[]?>? Capture;
        public PwaManifestCandidate? Manifest;
    }

    private readonly IWedgedCoreService _core;
    private readonly Viewport _viewport = new();
    private readonly Dictionary<string, Tab> _tabs = new();
    private readonly Dictionary<string, LocalProjectInfo> _projects = new();
    private readonly SemaphoreSlim _transition = new(1);
    private readonly DispatcherQueueTimer _timer;
    private Task<CoreWebView2Environment>? _environmentTask;
    private Task? _initialization;
    private CoreWebView2Environment? _environment;
    private CoreWebView2ControllerWindowReference? _window;
    private ContainerVisual? _slot;
    private CompositionRoundedRectangleGeometry? _geometry;
    private XamlRoot? _root;
    private Tab? _active;
    private float _radius;
    private bool _useWinUiBridge;
    private bool _disposed;
    private bool _foreground = true;

    public UIElement PersistentViewportHost => _viewport;
    public event Action<double, double>? ActiveViewportScrollChanged;
    public event Action<string, string>? LocalResourcePermissionSuggested;
    public event Action<string, string?>? NewTabRequested;
    public event Action<string, PwaManifestCandidate?>? PwaManifestDetected;
    internal Func<string, CoreWebView2, Task>? PrepareTabAsync { get; set; }
    internal event Action<string, CoreWebView2>? TabRemoved;
    internal Action<string, string, string?>? Toast { get; set; }
    internal string UserDataFolder { get; }
    internal string? CustomUserDataFolder { get; }
    internal CoreWebView2Profile Profile => (_active ?? _tabs.Values.FirstOrDefault())?.Page.Profile
        ?? throw new InvalidOperationException("Open a tab before managing extensions.");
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
        foreach (var project in core.GetViewModel().LocalProjects) _projects[project.VirtualHost] = project;
        _previewTimer = _viewport.DispatcherQueue.CreateTimer();
        _previewTimer.IsRepeating = false;
        _previewTimer.Tick += (_, _) =>
        {
            if (_active != null) _ = CaptureTabPreviewPngAsync(_active.Id);
        };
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
            if (_active != null) SchedulePreview(_active, 250);
        };
        _viewport.LayoutUpdated += (_, _) =>
        {
            if (_active?.Controller != null) Resize();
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
        return await CoreWebView2Environment.CreateWithOptionsAsync(null, UserDataFolder, new CoreWebView2EnvironmentOptions
        {
            AreBrowserExtensionsEnabled = true,
            AdditionalBrowserArguments = "--disable-features=SpareRenderer,SpareRendererForSitePerProcess,BackForwardCache --remote-debugging-port=0"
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

    private async Task<Tab> CreateTabAsync(string id, bool activate)
    {
        if (_initialization == null) throw new InvalidOperationException("Initialize the viewport first.");
        await _initialization;
        ObjectDisposedException.ThrowIf(_disposed, this);
        var environment = _environment!;
        if (!_useWinUiBridge)
        {
            var controller = await environment.CreateCoreWebView2CompositionControllerAsync(_window);
            if (_disposed)
            {
                controller.Close();
                throw new ObjectDisposedException(nameof(WebView2HostService));
            }
            controller.ShouldDetectMonitorScaleChanges = false;
            controller.IsVisible = false;
            try
            {
                if (activate) controller.RootVisualTarget = _slot;
                WireFocus(controller);
                return new Tab(id, controller.CoreWebView2, controller, null);
            }
            catch (Exception ex) when (ex.HResult is unchecked((int)0x80004002) or unchecked((int)0x80070057))
            {
                // Some runtimes accept only Windows.UI.Composition. WinUI's WebView2
                // supplies the system composition bridge and forwards input itself.
                controller.Close();
                _useWinUiBridge = true;
                _viewport.IsTabStop = false;
                // Clip the entire persistent host. WinUI owns the inner placement
                // visual and may recreate it when reattaching a suspended tab.
                var hostVisual = ElementCompositionPreview.GetElementVisual(_viewport);
                hostVisual.Clip = hostVisual.Compositor.CreateGeometricClip(_geometry);
            }
        }
        var view = new WebView2();
        _viewport.Children.Add(view);
        try
        {
            await view.EnsureCoreWebView2Async(environment);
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
        await _transition.WaitAsync();
        try
        {
            if (_disposed) return;
            if (_active?.Id == tabId) return;
            if (activate && _active is { } previous)
            {
                await RefreshBeforeDetachAsync(previous);
                if (_disposed) return;
                Detach();
            }
            var created = !_tabs.TryGetValue(tabId, out var tab);
            if (tab == null)
            {
                tab = await CreateTabAsync(tabId, activate);
                if (!activate && tab.Control != null) _viewport.Children.Remove(tab.Control);
                _tabs.Add(tabId, tab);
                try
                {
                    ApplyMappings(tab.Page);
                    if (PrepareTabAsync != null) await PrepareTabAsync(tabId, tab.Page);
                    if (_disposed) return;
                    await InstrumentAsync(tab);
                    if (_disposed) return;
                    // A background tab can have navigated since its last scroll snapshot.
                    NavigationHistorySnapshot? snapshot = null;
                    try { snapshot = _core.GetTabHistorySnapshot(tabId); }
                    catch (Exception ex) { Debug.WriteLine(ex); }
                    if (snapshot != null && (uint)snapshot.CurrentIndex < snapshot.Entries.Count &&
                        Uri.TryCreate(snapshot.Entries[snapshot.CurrentIndex].Url, UriKind.Absolute, out var saved) &&
                        saved.Scheme is "https" or "http")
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
            if (activate) _active = tab;
            if (tab.Page.IsSuspended) tab.Page.Resume();
            tab.Page.MemoryUsageTargetLevel = CoreWebView2MemoryUsageTargetLevel.Normal;
            if (activate && tab.Control != null && !created) _viewport.Children.Add(tab.Control);
            if (activate && tab.Controller is { } controller)
            {
                if (!created) controller.RootVisualTarget = _slot;
                controller.IsVisible = true;
            }
            Resize();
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
            if (activate)
            {
                if (!created) SchedulePreview(tab, 250);
                PwaManifestDetected?.Invoke(tab.Id, tab.Manifest);
            }
            _core.SetTabMemoryTier(tabId, TabMemoryTier.Active);
        }
        catch (Exception) when (_disposed) { }
        finally { _transition.Release(); }
    }

    private void Detach()
    {
        if (_active is not { } tab) return;
        _previewTimer.Stop();
        _active = null;
        _viewport.ReleasePointerCaptures();
        if (tab.Controller != null)
        {
            tab.Controller.IsVisible = false;
            tab.Controller.RootVisualTarget = null;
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

    private void Navigate(Tab tab, string url)
    {
        if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.IsFile)
        {
            Suggest(tab, uri);
            return;
        }
        tab.Page.Navigate(url);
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

    public Task ReloadAsync() { _active?.Page.Reload(); return Task.CompletedTask; }
    public Task StopAsync() { _active?.Page.Stop(); return Task.CompletedTask; }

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

    private async Task TrySaveAsync(Tab tab)
    {
        try { await SaveAsync(tab).WaitAsync(TimeSpan.FromMilliseconds(250)); }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }

    private async Task SaveAsync(Tab tab)
    {
        if (tab.Loading || !IsWebPage(tab.Page.Source)) return;
        using var result = JsonDocument.Parse(await tab.Page.CallDevToolsProtocolMethodAsync("Page.getNavigationHistory", "{}"));
        if (tab.Closed) return;
        var history = result.RootElement;
        var entries = history.GetProperty("entries").EnumerateArray().Select(e =>
            new NavigationHistoryEntry(e.GetProperty("url").GetString()!, e.GetProperty("title").GetString()!)).ToList();
        using var offsets = JsonDocument.Parse(await tab.Page.ExecuteScriptAsync("[window.scrollX,window.scrollY]"));
        if (tab.Closed) return;
        var scroll = offsets.RootElement;
        _core.SaveTabHistorySnapshot(tab.Id, new NavigationHistorySnapshot(history.GetProperty("currentIndex").GetInt32(),
            entries, scroll.ValueKind == JsonValueKind.Array ? scroll[0].GetDouble() : 0,
            scroll.ValueKind == JsonValueKind.Array ? scroll[1].GetDouble() : tab.Scroll));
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
        // Never queue shutdown behind a renderer or a pending transition.
        if (_active is { } active && _transition.CurrentCount != 0)
            await TrySaveAsync(active);
        _active = null;
        foreach (var tab in _tabs.Values.ToArray())
        {
            try { Release(tab); }
            catch (Exception ex) { Debug.WriteLine(ex); }
        }
        _previews.Clear();
        _recent.Clear();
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
    }
}
