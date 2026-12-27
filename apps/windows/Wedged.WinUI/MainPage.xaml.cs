using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Navigation;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Controls;
using Wedged.WinUI.Motion;
using Windows.Foundation;
using Windows.Graphics;
using Windows.System;
using Windows.UI;

namespace Wedged.WinUI;

/// <summary>
/// Unified Wide (&gt;= 760dip Zen/Arc Sidebar) / Narrow (&lt; 760dip Floating Glass Capsule)
/// 100% frameless responsive browser shell for Wedged with zero-teardown WebView persistence,
/// native sidebar blank-space dragging, auto-revealing caption controls, and 120Hz spring motion.
/// </summary>
public sealed partial class MainPage : Page
{
    private const double ResponsiveBreakpointDip = 760.0;
    private const double SidebarWidthDip = 264.0;

    private readonly ResponsiveMotionController _motion = new();
    private readonly AddressBarMorphAnchor _addressBarMorphAnchor = new();
    private HardwareRoundedClipHandle? _capsuleClip;

    private Window? _hostWindow;
    private BrowserViewModel _currentViewModel;
    private bool _isNarrowMode;
    private bool _isSidebarCollapsed;
    private bool _isDevToolsOpen;
    private bool _isDevToolsDockedBottom;
    private double _devToolsPaneSize = 360.0;
    private bool _platformInitialized;
    private int _previewVersion;
    private TabNodeSnapshot? _scrubPrev;
    private TabNodeSnapshot? _scrubNext;
    private string? _scrubSourceId;
    private int _scrubHintDirection;

    private double _lastPreviewScrollOffset;
    private string? _pendingLocalHtmlPath;
    private PwaManifestCandidate? _detectedPwaManifest;
    private bool _settingsDialogOpen;
    private bool _nonClientUpdatePending;
    private RectInt32[] _lastCaptionRects = Array.Empty<RectInt32>();
    private RectInt32[] _lastPassthroughRects = Array.Empty<RectInt32>();

    private IWedgedCoreService CoreService => App.CurrentApp.CoreService;
    private IPlatformServiceRegistry? PlatformServices => App.CurrentApp.PlatformServices;

    public MainPage()
    {
        InitializeComponent();

        _currentViewModel = CoreService.GetViewModel();

        WireWorkspaceEvents(WideWorkspaceView, closeDrawerOnSelect: false);
        WireWorkspaceEvents(NarrowTabDrawer.IsomorphicWorkspaceView, closeDrawerOnSelect: true);

        WideWorkspaceView.SetContextMenuProvider(tabId => CoreService.GetTabContextMenu(tabId));
        NarrowTabDrawer.IsomorphicWorkspaceView.SetContextMenuProvider(tabId => CoreService.GetTabContextMenu(tabId));
        WideWorkspaceView.SetNewTabAutomationId("NewTabButton");
        NarrowTabDrawer.IsomorphicWorkspaceView.SetNewTabAutomationId("DrawerNewTabButton");
        WideWorkspaceView.LayoutGeometryChanged += ScheduleNonClientRegionUpdate;

        OmniBarOverlayControl.SetQueryProvider(q => CoreService.QueryOmniBar(q, 10));
        OmniBarOverlayControl.BindMorphAnchor(_addressBarMorphAnchor, ShellRootGrid);
        OmniBarOverlayControl.SuggestionCommitted += OnOmniBarSuggestionCommitted;
        OmniBarOverlayControl.RawInputCommitted += OnOmniBarRawInputCommitted;
        OmniBarOverlayControl.Dismissed += ScheduleNonClientRegionUpdate;

        NarrowTabDrawer.CloseRequested += () => _motion.SetDrawerOpen(false);

        _motion.TabScrubStarted += OnTabScrubStarted;
        _motion.TabScrubSettled += OnTabScrubSettled;
        _motion.TabScrubPreviewChanged += OnTabScrubPreviewChanged;
        _motion.SpaceSwipeCommitted += OnSpaceSwipeCommitted;

        Loaded += OnPageLoaded;
        Unloaded += OnPageUnloaded;
        ViewportHostSlot.SizeChanged += (_, _) => SchedulePreview();
        KeyDown += OnPageKeyDown;
    }

    protected override void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        if (e.Parameter is Window win)
        {
            _hostWindow = win;
        }
    }

    private async void OnPageLoaded(object sender, RoutedEventArgs e)
    {
        _hostWindow ??= App.CurrentApp.MainWindowInstance;
        WindowCaptionOverlayControl.AttachWindow(_hostWindow);

        if (XamlRoot is not null)
        {
            XamlRoot.Changed += OnXamlRootChanged;
        }

        // Hardware DWM rounded clip for floating bottom glass capsule (dynamically morphed 26dip -> 10dip)
        _capsuleClip?.Dispose();
        _capsuleClip = ResponsiveMotionController.ApplyHardwareRoundedClip(FloatingCapsule, 26f);

        // Attach 120Hz interactive spring motion engine (Dual-viewport parallax + continuous Hero Morph)
        _motion.AttachNarrowCapsuleAndDrawer(
            MainStageGrid,
            FloatingCapsule,
            _capsuleClip,
            CapsuleChromeContent,
            CapsuleMorphTabContent,
            ScrubFeedbackPill,
            ParallaxStage,
            NarrowTabDrawer,
            NarrowTabDrawer.HandleRegion,
            DrawerScrim,
            ComputeActiveTabTargetRectInStage,
            opacity => NarrowTabDrawer.IsomorphicWorkspaceView.SetActiveRowMorphOpacity(opacity));

        // Attach true 3-pane continuous horizontal Space paging to BOTH Wide Sidebar & Narrow Drawer
        // (Strictly bound to TabListSwipeRegion + SpacesStripSwipeRegion — NEVER blank sidebar space!)
        _motion.AttachSpacePagingView(WideWorkspaceView);
        _motion.AttachSpacePagingView(NarrowTabDrawer.IsomorphicWorkspaceView);

        CoreService.StateChanged += OnCoreStateChanged;

        ApplyResponsiveLayout(ActualWidth, ActualHeight);
        RenderViewModel(CoreService.GetViewModel());
        ScheduleNonClientRegionUpdate();

        await InitializePlatformServicesIfPresentAsync();
    }

    private void OnPageUnloaded(object sender, RoutedEventArgs e)
    {
        _previewVersion++;
        CoreService.StateChanged -= OnCoreStateChanged;
        if (XamlRoot is not null)
        {
            XamlRoot.Changed -= OnXamlRootChanged;
        }

        if (PlatformServices is not null)
        {
            PlatformServices.WebViewHost.ActiveViewportScrollChanged -= OnActiveViewportScrollChanged;
            PlatformServices.WebViewHost.LocalResourcePermissionSuggested -= OnLocalResourcePermissionSuggested;
            PlatformServices.WebViewHost.NewTabRequested -= OnWebViewNewTabRequested;
            PlatformServices.WebViewHost.PwaManifestDetected -= OnPwaManifestDetected;
            PlatformServices.DevTools.OpenStateChanged -= OnDevToolsServiceOpenStateChanged;
        }

        _capsuleClip?.Dispose();
        _capsuleClip = null;
        _motion.Dispose();
    }

    private async Task InitializePlatformServicesIfPresentAsync()
    {
        if (_platformInitialized || PlatformServices is null || _hostWindow is null)
        {
            return;
        }

        _platformInitialized = true;
        var webViewHost = PlatformServices.WebViewHost;

        webViewHost.ActiveViewportScrollChanged += OnActiveViewportScrollChanged;
        webViewHost.LocalResourcePermissionSuggested += OnLocalResourcePermissionSuggested;
        webViewHost.NewTabRequested += OnWebViewNewTabRequested;
        webViewHost.PwaManifestDetected += OnPwaManifestDetected;
        PlatformServices.DevTools.OpenStateChanged += OnDevToolsServiceOpenStateChanged;

        try
        {
            await webViewHost.InitializeAsync(_hostWindow);

            // Mount PersistentViewportHost ONCE underneath ParallaxStage (zero teardown across breakpoints)
            var persistentHost = webViewHost.PersistentViewportHost;
            if (!ViewportHostSlot.Children.Contains(persistentHost))
            {
                var parallaxIdx = ViewportHostSlot.Children.IndexOf(ParallaxStage);
                if (parallaxIdx >= 0)
                {
                    ViewportHostSlot.Children.Insert(parallaxIdx, persistentHost);
                }
                else
                {
                    ViewportHostSlot.Children.Add(persistentHost);
                }
            }
            PreviewCanvasScroll.Visibility = Visibility.Collapsed;
            webViewHost.SetViewportCornerRadius(0f);

            var devToolsHost = PlatformServices.DevTools.DevToolsHostElement;
            if (!DevToolsHostSlot.Children.Contains(devToolsHost))
            {
                DevToolsHostSlot.Children.Add(devToolsHost);
            }
            PreviewDevToolsPanel.Visibility = Visibility.Collapsed;

            var activeTab = FindActiveTab(_currentViewModel);
            if (activeTab is not null)
            {
                await webViewHost.ActivateTabAsync(activeTab.Id, activeTab.Url);
                SchedulePreview();
            }
        }
        catch
        {
            PreviewCanvasScroll.Visibility = Visibility.Visible;
        }
    }

    private void WireWorkspaceEvents(WorkspaceTabTreeView view, bool closeDrawerOnSelect)
    {
        view.TabActivated += async tabId =>
        {
            var vm = CoreService.ActivateTab(tabId);
            await SyncActiveTabToWebViewAsync(vm);
            if (closeDrawerOnSelect && _motion.IsDrawerOpen)
            {
                _motion.SetDrawerOpen(false);
            }
        };

        view.TabClosed += async tabId =>
        {
            if (PlatformServices is not null)
            {
                await PlatformServices.WebViewHost.CloseTabAsync(tabId);
            }
            var vm = CoreService.CloseTab(tabId);
            await SyncActiveTabToWebViewAsync(vm);
        };

        view.NewTabRequested += async () =>
        {
            await OpenNewTabAsync("https://example.com");
            if (closeDrawerOnSelect && _motion.IsDrawerOpen)
            {
                _motion.SetDrawerOpen(false);
            }
        };

        view.SpaceSelected += async spaceId =>
        {
            var vm = CoreService.SwitchSpace(spaceId);
            await SyncActiveTabToWebViewAsync(vm);
        };

        view.SpaceCreated += (name, accentHex) =>
        {
            CoreService.CreateSpace(name, "\uE774", accentHex);
        };

        view.TabContextActionInvoked += async (tabId, actionId) =>
        {
            await HandleTabContextActionAsync(tabId, actionId);
        };
    }

    private void OnPageSizeChanged(object sender, SizeChangedEventArgs e)
    {
        ApplyResponsiveLayout(e.NewSize.Width, e.NewSize.Height);
    }

    private void OnXamlRootChanged(XamlRoot sender, XamlRootChangedEventArgs args)
    {
        ScheduleNonClientRegionUpdate();
    }

    private void OnShellRootPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        WindowCaptionOverlayControl.DismissIfRevealed();
    }

    private void ApplyResponsiveLayout(double width, double height)
    {
        if (width <= 0)
        {
            return;
        }

        var nextNarrow = width < ResponsiveBreakpointDip;
        if (_isNarrowMode != nextNarrow) _motion.ResetForBreakpoint();
        _isNarrowMode = nextNarrow;

        // Isomorphic overview drawer adapts cleanly to viewport height (leaving generous top breathing room)
        var drawerHeight = Math.Clamp(height * 0.80, 340.0, Math.Max(340.0, height - 32.0));
        NarrowTabDrawer.Height = drawerHeight;
        _motion.UpdateDrawerBounds(height);

        if (_isNarrowMode)
        {
            // Narrow Mode (< 760dip): Hide left sidebar; expand SAME ViewportHostSlot 100% edge-to-edge
            SidebarColumn.Width = new GridLength(0);
            WideSidebarHost.Visibility = Visibility.Collapsed;
            CollapsedSidebarFloatingBar.Visibility = Visibility.Collapsed;

            ViewportFrameBorder.Margin = new Thickness(0);
            ViewportFrameBorder.CornerRadius = new CornerRadius(0);
            ViewportFrameBorder.BorderThickness = new Thickness(0);
            PlatformServices?.WebViewHost.SetViewportCornerRadius(0f);

            FloatingCapsule.Visibility = Visibility.Visible;
            ScrubFeedbackPill.Visibility = Visibility.Visible;
            NarrowTabDrawer.Visibility = Visibility.Visible;

            WindowCaptionOverlayControl.UpdateSidebarClearance(0);
        }
        else
        {
            // Wide Mode (>= 760dip): 100% Frameless Zen/Arc left sidebar + top-flush pure web viewport
            FloatingCapsule.Visibility = Visibility.Collapsed;
            ScrubFeedbackPill.Visibility = Visibility.Collapsed;
            NarrowTabDrawer.Visibility = Visibility.Collapsed;

            if (_isSidebarCollapsed)
            {
                SidebarColumn.Width = new GridLength(0);
                WideSidebarHost.Visibility = Visibility.Collapsed;
                CollapsedSidebarFloatingBar.Visibility = Visibility.Visible;
                ViewportFrameBorder.Margin = new Thickness(0);
                ViewportFrameBorder.BorderThickness = new Thickness(0);
                WindowCaptionOverlayControl.UpdateSidebarClearance(0);
            }
            else
            {
                SidebarColumn.Width = new GridLength(SidebarWidthDip);
                WideSidebarHost.Visibility = Visibility.Visible;
                CollapsedSidebarFloatingBar.Visibility = Visibility.Collapsed;
                ViewportFrameBorder.Margin = new Thickness(0);
                ViewportFrameBorder.BorderThickness = new Thickness(1, 0, 0, 0);
                WindowCaptionOverlayControl.UpdateSidebarClearance(SidebarWidthDip);
            }

            ViewportFrameBorder.CornerRadius = new CornerRadius(0);
            PlatformServices?.WebViewHost.SetViewportCornerRadius(0f);
        }

        SyncAutomationIdsForLayout();
        ApplyDevToolsLayout();
        CaptureTriStateAddressAnchors();
        ScheduleNonClientRegionUpdate();
    }

    // =========================================================================
    // Native Windows 11 Left Sidebar Blank-Space Drag Region (InputNonClientPointerSource)
    // =========================================================================
    private void ScheduleNonClientRegionUpdate()
    {
        if (_nonClientUpdatePending)
        {
            return;
        }

        _nonClientUpdatePending = true;
        DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            _nonClientUpdatePending = false;
            UpdateNonClientDragRegions();
            CaptureTriStateAddressAnchors();
        });
    }

    private void UpdateNonClientDragRegions()
    {
        if (_hostWindow?.AppWindow is null || XamlRoot is null)
        {
            return;
        }

        InputNonClientPointerSource nonClient;
        try
        {
            nonClient = InputNonClientPointerSource.GetForWindowId(_hostWindow.AppWindow.Id);
        }
        catch
        {
            return;
        }

        var shouldEnableSidebarDrag =
            !_isNarrowMode &&
            !_isSidebarCollapsed &&
            !OmniBarOverlayControl.IsOpen &&
            !_settingsDialogOpen &&
            WideSidebarHost.Visibility == Visibility.Visible &&
            WideSidebarHost.ActualWidth > 1 &&
            WideSidebarHost.ActualHeight > 1;

        if (!shouldEnableSidebarDrag)
        {
            if (_lastCaptionRects.Length > 0)
            {
                nonClient.ClearRegionRects(NonClientRegionKind.Caption);
                _lastCaptionRects = Array.Empty<RectInt32>();
            }
            if (_lastPassthroughRects.Length > 0)
            {
                nonClient.ClearRegionRects(NonClientRegionKind.Passthrough);
                _lastPassthroughRects = Array.Empty<RectInt32>();
            }
            return;
        }

        var scale = XamlRoot.RasterizationScale;
        if (!TryGetScaledBounds(WideSidebarHost, scale, clipBounds: null, out var sidebarRect))
        {
            return;
        }

        var captionRects = new RectInt32[] { sidebarRect };

        // Punch out ONLY real interactive children inside the sidebar as Passthrough.
        // Blank space between top buttons, Space header, margins, and empty area below tab list
        // remain pure NonClientRegionKind.Caption for native Windows 11 drag + Aero Snap!
        var unclippedInteractive = new List<FrameworkElement>(12)
        {
            BackButton,
            ForwardButton,
            ReloadButton,
            WideSidebarCollapseButton,
            WideOmniBarBorder,
            UtilityFooterBorder,
        };
        var scrollClippedInteractive = new List<FrameworkElement>(4);
        WideWorkspaceView.CollectPassthroughElements(
            unclippedInteractive,
            scrollClippedInteractive,
            out var scrollClipContainer);

        var passthroughList = new List<RectInt32>(unclippedInteractive.Count + scrollClippedInteractive.Count);
        foreach (var el in unclippedInteractive)
        {
            if (TryGetScaledBounds(el, scale, clipBounds: null, out var rect))
            {
                passthroughList.Add(rect);
            }
        }

        Rect? scrollClipDip = TryGetElementRectInRoot(scrollClipContainer, out var clipRect) ? clipRect : null;
        foreach (var el in scrollClippedInteractive)
        {
            if (TryGetScaledBounds(el, scale, scrollClipDip, out var rect))
            {
                passthroughList.Add(rect);
            }
        }

        var passthroughRects = passthroughList.ToArray();

        if (!AreRectArraysEqual(_lastCaptionRects, captionRects))
        {
            nonClient.SetRegionRects(NonClientRegionKind.Caption, captionRects);
            _lastCaptionRects = captionRects;
        }

        if (!AreRectArraysEqual(_lastPassthroughRects, passthroughRects))
        {
            nonClient.SetRegionRects(NonClientRegionKind.Passthrough, passthroughRects);
            _lastPassthroughRects = passthroughRects;
        }
    }

    private bool TryGetElementRectInRoot(FrameworkElement element, out Rect rect)
    {
        rect = default;
        if (element.Visibility != Visibility.Visible || element.ActualWidth <= 1 || element.ActualHeight <= 1)
        {
            return false;
        }

        try
        {
            var origin = WideWorkspaceView.GetStationaryOrigin(element, ShellRootGrid);
            rect = new Rect(origin.X, origin.Y, element.ActualWidth, element.ActualHeight);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private bool TryGetScaledBounds(FrameworkElement element, double scale, Rect? clipBounds, out RectInt32 scaledRect)
    {
        scaledRect = default;
        if (!TryGetElementRectInRoot(element, out var rect))
        {
            return false;
        }

        if (clipBounds is Rect clip)
        {
            var left = Math.Max(rect.X, clip.X);
            var top = Math.Max(rect.Y, clip.Y);
            var right = Math.Min(rect.X + rect.Width, clip.X + clip.Width);
            var bottom = Math.Min(rect.Y + rect.Height, clip.Y + clip.Height);
            if (right <= left + 1.0 || bottom <= top + 1.0)
            {
                return false;
            }
            rect = new Rect(left, top, right - left, bottom - top);
        }

        var x = (int)Math.Floor(rect.X * scale);
        var y = (int)Math.Floor(rect.Y * scale);
        var w = (int)Math.Ceiling(rect.Width * scale);
        var h = (int)Math.Ceiling(rect.Height * scale);
        if (w <= 0 || h <= 0)
        {
            return false;
        }

        scaledRect = new RectInt32(x, y, w, h);
        return true;
    }

    private static bool AreRectArraysEqual(RectInt32[] a, RectInt32[] b)
    {
        if (a.Length != b.Length)
        {
            return false;
        }

        for (var i = 0; i < a.Length; i++)
        {
            if (a[i].X != b[i].X || a[i].Y != b[i].Y || a[i].Width != b[i].Width || a[i].Height != b[i].Height)
            {
                return false;
            }
        }

        return true;
    }

    private void CaptureTriStateAddressAnchors()
    {
        if (_isNarrowMode)
        {
            _addressBarMorphAnchor.CaptureAnchor(
                AddressBarVisualState.NarrowCapsule,
                FloatingCapsule,
                ShellRootGrid,
                cornerRadiusDip: 26f,
                markAsActiveSource: true);
        }
        else if (!_isSidebarCollapsed)
        {
            _addressBarMorphAnchor.CaptureAnchor(
                AddressBarVisualState.WideSidebar,
                WideOmniBarBorder,
                ShellRootGrid,
                cornerRadiusDip: 10f,
                markAsActiveSource: true);
        }

        if (OmniBarOverlayControl.IsOpen)
        {
            _addressBarMorphAnchor.CaptureAnchor(
                AddressBarVisualState.FloatingOmniBar,
                OmniBarOverlayControl.AddressPillAnchorElement,
                ShellRootGrid,
                cornerRadiusDip: 14f);
        }
    }

    /// <summary>
    /// Computes the exact resting geometry (at drawerProgress = 1.0) of the active tab row
    /// inside NarrowTabDrawer relative to MainStageGrid, immune to live drawer transform offsets.
    /// </summary>
    private Rect? ComputeActiveTabTargetRectInStage()
    {
        if (MainStageGrid.ActualWidth <= 1 || MainStageGrid.ActualHeight <= 1)
        {
            return null;
        }

        var drawerW = NarrowTabDrawer.ActualWidth > 1
            ? NarrowTabDrawer.ActualWidth
            : Math.Min(MainStageGrid.ActualWidth, 560.0);
        var drawerH = NarrowTabDrawer.ActualHeight > 1
            ? NarrowTabDrawer.ActualHeight
            : NarrowTabDrawer.Height;
        var drawerLeft = (MainStageGrid.ActualWidth - drawerW) * 0.5;
        var drawerTop = MainStageGrid.ActualHeight - drawerH;

        if (NarrowTabDrawer.IsomorphicWorkspaceView.TryGetActiveTabSlotRect(NarrowTabDrawer, out var localRect))
        {
            return new Rect(
                drawerLeft + localRect.X,
                drawerTop + localRect.Y,
                localRect.Width,
                localRect.Height);
        }

        return null;
    }

    private void SyncAutomationIdsForLayout()
    {
        if (_isNarrowMode)
        {
            AutomationProperties.SetAutomationId(WideOmniBarButton, "WideOmniBarTriggerHidden");
            AutomationProperties.SetAutomationId(CollapsedOmniBarButton, "CollapsedOmniBarTriggerHidden");
            AutomationProperties.SetAutomationId(CapsuleOmniBarButton, "OmniBarTrigger");

            AutomationProperties.SetAutomationId(WideAdblockShieldButton, "WideAdblockShieldHidden");
            AutomationProperties.SetAutomationId(CapsuleAdblockShieldButton, "AdblockShieldButton");

            WideWorkspaceView.SetNewTabAutomationId("WideNewTabButtonHidden");
            AutomationProperties.SetAutomationId(CapsuleNewTabButton, "NewTabButton");

            AutomationProperties.SetAutomationId(WideSidebarCollapseButton, "SidebarToggleButton");
            AutomationProperties.SetAutomationId(FloatingSidebarExpandButton, "FloatingSidebarExpandHidden");
        }
        else if (_isSidebarCollapsed)
        {
            AutomationProperties.SetAutomationId(WideOmniBarButton, "WideOmniBarTriggerHidden");
            AutomationProperties.SetAutomationId(CapsuleOmniBarButton, "CapsuleOmniBarTriggerHidden");
            AutomationProperties.SetAutomationId(CollapsedOmniBarButton, "OmniBarTrigger");

            AutomationProperties.SetAutomationId(WideSidebarCollapseButton, "WideSidebarCollapseHidden");
            AutomationProperties.SetAutomationId(FloatingSidebarExpandButton, "SidebarToggleButton");

            AutomationProperties.SetAutomationId(WideAdblockShieldButton, "AdblockShieldButton");
            AutomationProperties.SetAutomationId(CapsuleAdblockShieldButton, "CapsuleAdblockShieldHidden");

            WideWorkspaceView.SetNewTabAutomationId("NewTabButton");
            AutomationProperties.SetAutomationId(CapsuleNewTabButton, "CapsuleNewTabButtonHidden");
        }
        else
        {
            AutomationProperties.SetAutomationId(WideOmniBarButton, "OmniBarTrigger");
            AutomationProperties.SetAutomationId(CollapsedOmniBarButton, "CollapsedOmniBarTriggerHidden");
            AutomationProperties.SetAutomationId(CapsuleOmniBarButton, "CapsuleOmniBarTriggerHidden");

            AutomationProperties.SetAutomationId(WideSidebarCollapseButton, "SidebarToggleButton");
            AutomationProperties.SetAutomationId(FloatingSidebarExpandButton, "FloatingSidebarExpandHidden");

            AutomationProperties.SetAutomationId(WideAdblockShieldButton, "AdblockShieldButton");
            AutomationProperties.SetAutomationId(CapsuleAdblockShieldButton, "CapsuleAdblockShieldHidden");

            WideWorkspaceView.SetNewTabAutomationId("NewTabButton");
            AutomationProperties.SetAutomationId(CapsuleNewTabButton, "CapsuleNewTabButtonHidden");
        }
    }

    private void OnCoreStateChanged(BrowserViewModel vm)
    {
        if (DispatcherQueue.HasThreadAccess)
        {
            RenderViewModel(vm);
        }
        else
        {
            DispatcherQueue.TryEnqueue(() => RenderViewModel(vm));
        }
    }

    private void RenderViewModel(BrowserViewModel vm)
    {
        // On first activation WebView2 can publish the destination URL while
        // DocumentTitle still belongs to the internal tab probe.
        var activeTab = FindActiveTab(vm);
        if (activeTab is { IsLoading: true } && activeTab.Id == _currentViewModel.ActiveTabId &&
            activeTab.Title.StartsWith("chrome-extension://", StringComparison.OrdinalIgnoreCase) &&
            activeTab.Title.EndsWith("/probe.html", StringComparison.OrdinalIgnoreCase)) return;

        _currentViewModel = vm;

        // Bind BOTH Wide Sidebar and Narrow Drawer from the exact same immutable ViewModel
        WideWorkspaceView.UpdateViewModel(vm);
        NarrowTabDrawer.IsomorphicWorkspaceView.UpdateViewModel(vm);

        var activeSpace = vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();

        var hostLabel = WedgedUiHelpers.ExtractDisplayHost(activeTab?.Url);
        WideOmniBarText.Text = hostLabel;
        CapsuleDomainText.Text = hostLabel;

        // Sync morphed capsule active-row preview so Hero Morph matches the real active row identically
        var activeTitle = string.IsNullOrWhiteSpace(activeTab?.Title) ? hostLabel : activeTab!.Title;
        CapsuleMorphTitleText.Text = activeTitle;
        CapsuleMorphMonogramText.Text = WedgedUiHelpers.ExtractMonogram(activeTab?.Title, activeTab?.Url);
        var accent = WedgedUiHelpers.ParseHexColor(activeSpace?.AccentHex, Color.FromArgb(255, 76, 194, 255));
        CapsuleMorphTabContent.Background = new SolidColorBrush(WedgedUiHelpers.WithAlpha(accent, 42));
        CapsuleMorphTabContent.BorderBrush = new SolidColorBrush(WedgedUiHelpers.WithAlpha(accent, 210));

        var isLocal = activeTab?.IsLocalProject == true;
        var isSecure = WedgedUiHelpers.IsSecureUrl(activeTab?.Url);
        var securityGlyph = isLocal ? "\uE8B7" : (isSecure ? "\uE72E" : "\uE774");
        WideSecurityIcon.Glyph = securityGlyph;
        CapsuleSecurityIcon.Glyph = securityGlyph;

        BackButton.IsEnabled = activeTab?.CanGoBack == true;
        ForwardButton.IsEnabled = activeTab?.CanGoForward == true;
        ReloadButtonIcon.Glyph = activeTab?.IsLoading == true ? "\uE711" : "\uE72C";

        var shieldActive = vm.Adblock.Enabled && !vm.Adblock.CurrentSiteAllowlisted;
        var shieldBrushKey = shieldActive ? "WedgedShieldActiveBrush" : "WedgedShieldMutedBrush";
        if (Application.Current.Resources.TryGetValue(shieldBrushKey, out var brushObj) && brushObj is Brush shieldBrush)
        {
            WideShieldIcon.Foreground = shieldBrush;
            CapsuleShieldIcon.Foreground = shieldBrush;
        }
        var blockedCount = activeTab?.BlockedCount ?? 0;
        WideShieldCountText.Text = blockedCount > 0 ? blockedCount.ToString() : vm.Adblock.TotalBlockedCount.ToString();

        var totalTabs = activeSpace is not null
            ? activeSpace.PinnedTabs.Count + activeSpace.TreeTabs.Count
            : 0;
        CapsuleTabCountText.Text = totalTabs.ToString();

        // Update graceful preview canvas & preview DevTools readout
        PreviewSpaceText.Text = activeSpace?.Name ?? "Wedged";
        PreviewTitleText.Text = activeTab?.Title ?? "Wedged";
        PreviewUrlText.Text = activeTab?.Url ?? "about:blank";
        PreviewDevToolsTargetText.Text = $"Target: {activeTab?.Url ?? "about:blank"}";

        SchedulePreview();
        ScheduleNonClientRegionUpdate();
    }

    private void SchedulePreview()
    {
        var version = ++_previewVersion;
        if (_platformInitialized && _currentViewModel.ActiveTabId != null)
            _ = WarmActivePreviewAsync(version);
    }

    private async Task WarmActivePreviewAsync(int version)
    {
        try
        {
            // Let the newly attached WebView present and coalesce navigation,
            // resize and scroll notifications into one capture.
            await Task.Delay(180);
            if (version != _previewVersion || !IsLoaded || PlatformServices == null ||
                FindActiveTab(_currentViewModel) is not { IsLoading: false } tab) return;
            var bytes = await PlatformServices.WebViewHost.CaptureTabPreviewPngAsync(tab.Id);
            if (bytes is { Length: > 0 } && version == _previewVersion)
                await ParallaxStage.WarmAsync(tab, bytes);
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine(ex);
        }
    }

    private static TabNodeSnapshot? FindActiveTab(BrowserViewModel vm)
    {
        if (vm.ActiveTabId is not null)
        {
            foreach (var space in vm.Spaces)
            {
                var found = space.PinnedTabs.FirstOrDefault(t => t.Id == vm.ActiveTabId)
                            ?? space.TreeTabs.FirstOrDefault(t => t.Id == vm.ActiveTabId);
                if (found is not null)
                {
                    return found;
                }
            }
        }

        var activeSpace = vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();
        return activeSpace?.TreeTabs.FirstOrDefault() ?? activeSpace?.PinnedTabs.FirstOrDefault();
    }

    private static List<TabNodeSnapshot> GetOrderedTabsInActiveSpace(BrowserViewModel vm)
    {
        var activeSpace = vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();
        var list = new List<TabNodeSnapshot>();
        if (activeSpace is null)
        {
            return list;
        }

        list.AddRange(activeSpace.PinnedTabs);
        list.AddRange(activeSpace.TreeTabs);
        return list;
    }

    private async Task SyncActiveTabToWebViewAsync(BrowserViewModel vm)
    {
        var activeTab = FindActiveTab(vm);
        if (activeTab is not null && PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.ActivateTabAsync(activeTab.Id, activeTab.Url);
            SchedulePreview();
            if (_isDevToolsOpen)
            {
                await PlatformServices.DevTools.OpenForTabAsync(activeTab.Id);
            }
        }
    }

    private async Task OpenNewTabAsync(string url, string? parentTabId = null)
    {
        var created = CoreService.OpenTab(url, _currentViewModel.ActiveSpaceId, parentTabId, activate: true, pinned: false);
        if (PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.ActivateTabAsync(created.Id, created.Url);
            SchedulePreview();
        }
    }

    private async Task NavigateOrOpenAsync(string rawInput)
    {
        var activeTab = FindActiveTab(_currentViewModel);
        var url = NormalizeInputToUrl(rawInput);

        if (activeTab is null)
        {
            await OpenNewTabAsync(url);
            return;
        }

        if (PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.NavigateActiveAsync(url);
            SchedulePreview();
        }
        else
        {
            CoreService.UpdateTabNavigation(
                activeTab.Id,
                url,
                WedgedUiHelpers.ExtractDisplayHost(url),
                null,
                isLoading: false,
                canGoBack: true,
                canGoForward: false);
        }
    }

    private static string NormalizeInputToUrl(string input)
    {
        var trimmed = input.Trim();
        if (trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
            trimmed.StartsWith("about:", StringComparison.OrdinalIgnoreCase))
        {
            return trimmed;
        }

        if (trimmed.Contains('.') && !trimmed.Contains(' '))
        {
            return "https://" + trimmed;
        }

        return $"https://www.bing.com/search?q={Uri.EscapeDataString(trimmed)}";
    }

    // =========================================================================
    // 120Hz Motion Discrete Commit Callbacks (ZERO FFI inside 120Hz frame loop)
    // =========================================================================
    private void OnTabScrubStarted()
    {
        var tabs = GetOrderedTabsInActiveSpace(_currentViewModel);
        var currentIdx = tabs.FindIndex(t => t.Id == _currentViewModel.ActiveTabId);
        if (currentIdx < 0 && tabs.Count > 0)
        {
            currentIdx = 0;
        }

        TabNodeSnapshot? prevTab = currentIdx > 0 ? tabs[currentIdx - 1] : null;
        TabNodeSnapshot? currentTab = currentIdx >= 0 && currentIdx < tabs.Count ? tabs[currentIdx] : null;
        TabNodeSnapshot? nextTab = currentIdx >= 0 && currentIdx + 1 < tabs.Count ? tabs[currentIdx + 1] : null;

        var activeSpace = _currentViewModel.Spaces.FirstOrDefault(s => s.Id == _currentViewModel.ActiveSpaceId)
                          ?? _currentViewModel.Spaces.FirstOrDefault();
        var accent = WedgedUiHelpers.ParseHexColor(activeSpace?.AccentHex, Color.FromArgb(255, 76, 194, 255));

        _scrubPrev = prevTab;
        _scrubNext = nextTab;
        _scrubSourceId = currentTab?.Id;
        _scrubHintDirection = 0;
        ParallaxStage.BeginScrub(prevTab, currentTab, nextTab, accent, PlatformServices?.WebViewHost);
    }

    private async void OnTabScrubSettled(int delta)
    {
        var session = ParallaxStage.Session;
        try
        {
            var target = delta > 0 ? _scrubNext : _scrubPrev;
            if (delta == 0 || target == null || _currentViewModel.ActiveTabId != _scrubSourceId ||
                !GetOrderedTabsInActiveSpace(_currentViewModel).Any(tab => tab.Id == target.Id)) return;
            var vm = CoreService.ActivateTab(target.Id);
            await SyncActiveTabToWebViewAsync(vm);
            // Keep the opaque snapshot until WebView2 presents. Animating the
            // opacity of the layered cards also fades their dark backplates.
            await Task.Delay(120);
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine(ex);
        }
        finally
        {
            if (session == ParallaxStage.Session && IsLoaded)
                ParallaxStage.CancelImmediate();
        }
    }

    private void OnTabScrubPreviewChanged(float normalizedProgress)
    {
        if (Math.Abs(normalizedProgress) < 0.06f)
        {
            return;
        }

        var direction = Math.Sign(normalizedProgress);
        if (_scrubHintDirection == direction) return;
        _scrubHintDirection = direction;
        if (_scrubPrev == null && _scrubNext == null)
        {
            ScrubFeedbackText.Text = "Single Tab";
            return;
        }

        var target = direction < 0 ? _scrubNext : _scrubPrev;
        if (target == null)
        {
            ScrubFeedbackText.Text = normalizedProgress < 0 ? "End of Space" : "First Tab";
        }
        else
        {
            var arrow = normalizedProgress < 0 ? "→ " : "← ";
            ScrubFeedbackText.Text = $"{arrow}{target.Title}";
        }
    }

    private async void OnSpaceSwipeCommitted(int delta)
    {
        var spaces = _currentViewModel.Spaces;
        if (spaces.Count < 2)
        {
            return;
        }

        var currentIdx = -1;
        for (var i = 0; i < spaces.Count; i++)
        {
            if (spaces[i].Id == _currentViewModel.ActiveSpaceId)
            {
                currentIdx = i;
                break;
            }
        }

        if (currentIdx < 0)
        {
            currentIdx = 0;
        }

        var nextIdx = (currentIdx + delta + spaces.Count) % spaces.Count;
        if (nextIdx == currentIdx)
        {
            return;
        }

        var vm = CoreService.SwitchSpace(spaces[nextIdx].Id);
        await SyncActiveTabToWebViewAsync(vm);
    }

    // =========================================================================
    // Continuous Webpage Scroll Coupling (GPU Transform Only; Frozen WebView Height)
    // =========================================================================
    private void OnActiveViewportScrollChanged(double deltaY, double scrollTopY)
    {
        if (!_isNarrowMode)
        {
            return;
        }

        if (DispatcherQueue.HasThreadAccess)
        {
            _motion.OnViewportScrolled(deltaY, scrollTopY);
            SchedulePreview();
        }
        else
        {
            DispatcherQueue.TryEnqueue(() => _motion.OnViewportScrolled(deltaY, scrollTopY));
        }
    }

    private void OnPreviewCanvasViewChanged(object sender, ScrollViewerViewChangedEventArgs e)
    {
        var currentOffset = PreviewCanvasScroll.VerticalOffset;
        var deltaY = currentOffset - _lastPreviewScrollOffset;
        _lastPreviewScrollOffset = currentOffset;

        if (_isNarrowMode && Math.Abs(deltaY) > 0.1)
        {
            _motion.OnViewportScrolled(deltaY, currentOffset);
        }
    }

    // =========================================================================
    // Platform Events: Local Resource Banner, PWA Hint, Popup Tabs
    // =========================================================================
    private void OnLocalResourcePermissionSuggested(string htmlFilePath, string missingResource)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            _pendingLocalHtmlPath = htmlFilePath;
            LocalResourceBannerDetail.Text = string.IsNullOrWhiteSpace(missingResource)
                ? htmlFilePath
                : $"Missing resource: {missingResource}";
            LocalResourceBanner.Visibility = Visibility.Visible;
        });
    }

    private void OnPwaManifestDetected(string tabId, PwaManifestCandidate? candidate)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            _detectedPwaManifest = candidate;
            if (candidate is not null)
            {
                PwaAvailableDot.Visibility = Visibility.Visible;
                PwaBannerTitleText.Text = $"Install \"{candidate.Name}\" as App";
                PwaBannerSubtitleText.Text = candidate.StartUrl;
                PwaHintBanner.Visibility = Visibility.Visible;
            }
            else
            {
                PwaAvailableDot.Visibility = Visibility.Collapsed;
                PwaHintBanner.Visibility = Visibility.Collapsed;
            }
        });
    }

    private void OnWebViewNewTabRequested(string url, string? parentTabId)
    {
        DispatcherQueue.TryEnqueue(async () => await OpenNewTabAsync(url, parentTabId));
    }

    private void OnDevToolsServiceOpenStateChanged(bool isOpen)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            _isDevToolsOpen = isOpen;
            ApplyDevToolsLayout();
        });
    }

    // =========================================================================
    // Split DevTools Layout & Resizing
    // =========================================================================
    private async Task ToggleDevToolsAsync()
    {
        if (PlatformServices is not null)
        {
            if (_isDevToolsOpen)
            {
                await PlatformServices.DevTools.CloseAsync();
                _isDevToolsOpen = false;
            }
            else
            {
                var activeTab = FindActiveTab(_currentViewModel);
                if (activeTab is not null)
                {
                    await PlatformServices.DevTools.OpenForTabAsync(activeTab.Id);
                    _isDevToolsOpen = true;
                }
            }
        }
        else
        {
            _isDevToolsOpen = !_isDevToolsOpen;
        }

        ApplyDevToolsLayout();
    }

    private void ApplyDevToolsLayout()
    {
        if (!_isDevToolsOpen)
        {
            DevToolsPaneBorder.Visibility = Visibility.Collapsed;
            DevToolsSplitter.Visibility = Visibility.Collapsed;
            DevToolsRightSplitterCol.Width = new GridLength(0);
            DevToolsRightPaneCol.Width = new GridLength(0);
            DevToolsBottomSplitterRow.Height = new GridLength(0);
            DevToolsBottomPaneRow.Height = new GridLength(0);
            return;
        }

        DevToolsPaneBorder.Visibility = Visibility.Visible;
        DevToolsSplitter.Visibility = Visibility.Visible;

        var dockBottom = _isDevToolsDockedBottom || _isNarrowMode;
        if (dockBottom)
        {
            DevToolsRightSplitterCol.Width = new GridLength(0);
            DevToolsRightPaneCol.Width = new GridLength(0);
            DevToolsBottomSplitterRow.Height = new GridLength(8);
            DevToolsBottomPaneRow.Height = new GridLength(Math.Clamp(_devToolsPaneSize, 200.0, 520.0));

            Grid.SetRow(DevToolsSplitter, 1);
            Grid.SetColumn(DevToolsSplitter, 0);
            DevToolsSplitterGrip.Width = 40;
            DevToolsSplitterGrip.Height = 3;

            Grid.SetRow(DevToolsPaneBorder, 2);
            Grid.SetColumn(DevToolsPaneBorder, 0);
            DevToolsPaneBorder.BorderThickness = new Thickness(0, 1, 0, 0);
            DevToolsPaneBorder.Margin = _isNarrowMode
                ? new Thickness(0, 0, 0, 72)
                : new Thickness(0);
            DevToolsDockIcon.Glyph = "\uE90E";
        }
        else
        {
            DevToolsBottomSplitterRow.Height = new GridLength(0);
            DevToolsBottomPaneRow.Height = new GridLength(0);
            DevToolsRightSplitterCol.Width = new GridLength(8);
            DevToolsRightPaneCol.Width = new GridLength(Math.Clamp(_devToolsPaneSize, 260.0, 720.0));

            Grid.SetRow(DevToolsSplitter, 0);
            Grid.SetColumn(DevToolsSplitter, 1);
            DevToolsSplitterGrip.Width = 3;
            DevToolsSplitterGrip.Height = 40;

            Grid.SetRow(DevToolsPaneBorder, 0);
            Grid.SetColumn(DevToolsPaneBorder, 2);
            DevToolsPaneBorder.BorderThickness = new Thickness(1, 0, 0, 0);
            DevToolsPaneBorder.Margin = new Thickness(0);
            DevToolsDockIcon.Glyph = "\uE90D";
        }
    }

    private void OnDevToolsSplitterDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        var dockBottom = _isDevToolsDockedBottom || _isNarrowMode;
        var delta = dockBottom ? -e.Delta.Translation.Y : -e.Delta.Translation.X;
        _devToolsPaneSize = Math.Clamp(_devToolsPaneSize + delta, 220.0, 720.0);
        ApplyDevToolsLayout();
    }

    // =========================================================================
    // Context Menu Actions & Overlays
    // =========================================================================
    private async Task HandleTabContextActionAsync(string tabId, string actionId)
    {
        switch (actionId)
        {
            case "tab.pin":
                CoreService.TogglePinTab(tabId);
                break;

            case "tab.duplicate":
                var target = _currentViewModel.Spaces
                    .SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs))
                    .FirstOrDefault(t => t.Id == tabId);
                if (target is not null)
                {
                    await OpenNewTabAsync(target.Url, target.ParentTabId);
                }
                break;

            case "tab.suspend":
                CoreService.SetTabMemoryTier(tabId, TabMemoryTier.Suspended);
                if (PlatformServices is not null)
                {
                    await PlatformServices.WebViewHost.SuspendTabAsync(tabId);
                }
                break;

            case "tab.devtools":
                var vm = CoreService.ActivateTab(tabId);
                await SyncActiveTabToWebViewAsync(vm);
                if (!_isDevToolsOpen)
                {
                    await ToggleDevToolsAsync();
                }
                break;

            case "tab.close":
                if (PlatformServices is not null)
                {
                    await PlatformServices.WebViewHost.CloseTabAsync(tabId);
                }
                var updated = CoreService.CloseTab(tabId);
                await SyncActiveTabToWebViewAsync(updated);
                break;
        }
    }

    private async void OnOmniBarSuggestionCommitted(OmniBarSuggestion suggestion)
    {
        if (suggestion.Kind == OmniBarSuggestionKind.OpenTab && !string.IsNullOrEmpty(suggestion.TabId))
        {
            var vm = CoreService.ActivateTab(suggestion.TabId);
            await SyncActiveTabToWebViewAsync(vm);
            return;
        }

        await NavigateOrOpenAsync(suggestion.UrlOrAction);
    }

    private async void OnOmniBarRawInputCommitted(string raw)
    {
        await NavigateOrOpenAsync(raw);
    }

    // =========================================================================
    // Button & Keyboard Handlers
    // =========================================================================
    private void OnOpenOmniBarClick(object sender, RoutedEventArgs e)
    {
        CaptureTriStateAddressAnchors();
        var activeTab = FindActiveTab(_currentViewModel);
        var isLocal = activeTab?.IsLocalProject == true;
        var isSecure = WedgedUiHelpers.IsSecureUrl(activeTab?.Url);
        var glyph = isLocal ? "\uE8B7" : (isSecure ? "\uE72E" : "\uE721");
        OmniBarOverlayControl.Open(activeTab?.Url, glyph);
        ScheduleNonClientRegionUpdate();
    }

    private void OnToggleSidebarClick(object sender, RoutedEventArgs e)
    {
        if (_isNarrowMode)
        {
            _motion.SetDrawerOpen(!_motion.IsDrawerOpen);
            return;
        }

        _isSidebarCollapsed = !_isSidebarCollapsed;
        ApplyResponsiveLayout(ActualWidth, ActualHeight);
    }

    private async void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.GoBackAsync();
        }
    }

    private async void OnForwardClick(object sender, RoutedEventArgs e)
    {
        if (PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.GoForwardAsync();
        }
    }

    private async void OnReloadClick(object sender, RoutedEventArgs e)
    {
        var activeTab = FindActiveTab(_currentViewModel);
        if (PlatformServices is not null)
        {
            if (activeTab?.IsLoading == true)
            {
                await PlatformServices.WebViewHost.StopAsync();
            }
            else
            {
                await PlatformServices.WebViewHost.ReloadAsync();
            }
        }
    }

    private async void OnNewTabClick(object sender, RoutedEventArgs e)
    {
        await OpenNewTabAsync("https://example.com");
    }

    private void OnCapsuleTabCountClick(object sender, RoutedEventArgs e)
    {
        _motion.SetDrawerOpen(!_motion.IsDrawerOpen);
    }

    private void OnDrawerScrimPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        _motion.SetDrawerOpen(false);
        e.Handled = true;
    }

    private void OnAdblockShieldClick(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement anchor)
        {
            return;
        }

        var vm = _currentViewModel;
        var activeTab = FindActiveTab(vm);
        var host = activeTab is not null && Uri.TryCreate(activeTab.Url, UriKind.Absolute, out var uri)
            ? uri.Host
            : string.Empty;

        var panel = new StackPanel { Width = 260, Spacing = 10 };
        panel.Children.Add(new TextBlock
        {
            Text = "Wedged Shield",
            FontSize = 14,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        panel.Children.Add(new TextBlock
        {
            Text = $"{vm.Adblock.TotalBlockedCount} requests blocked · {vm.Adblock.RuleCount} rules",
            FontSize = 12,
            Opacity = 0.78,
        });

        var globalToggle = new ToggleSwitch
        {
            Header = "Block Ads & Trackers",
            IsOn = vm.Adblock.Enabled,
        };
        globalToggle.Toggled += (_, _) => CoreService.SetAdblockEnabled(globalToggle.IsOn);
        panel.Children.Add(globalToggle);

        if (!string.IsNullOrEmpty(host))
        {
            var siteToggle = new ToggleSwitch
            {
                Header = $"Shield {host}",
                IsOn = !vm.Adblock.CurrentSiteAllowlisted,
            };
            siteToggle.Toggled += (_, _) => CoreService.ToggleSiteAllowlist(host);
            panel.Children.Add(siteToggle);
        }

        var flyout = new Flyout
        {
            Placement = _isNarrowMode ? FlyoutPlacementMode.TopEdgeAlignedLeft : FlyoutPlacementMode.RightEdgeAlignedTop,
            Content = panel,
        };
        flyout.ShowAt(anchor);
    }

    private void OnExtensionsClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement anchor)
        {
            ShowExtensionsFlyoutAt(anchor);
        }
    }

    private void OnExtensionsFromMenuClick(object sender, RoutedEventArgs e)
    {
        ShowExtensionsFlyoutAt(FloatingCapsule);
    }

    private void ShowExtensionsFlyoutAt(FrameworkElement anchor)
    {
        var content = new ExtensionsFlyout();
        content.Configure(CoreService, PlatformServices, _hostWindow);

        var flyout = new Flyout
        {
            Placement = _isNarrowMode ? FlyoutPlacementMode.Top : FlyoutPlacementMode.TopEdgeAlignedLeft,
            Content = content,
        };
        flyout.ShowAt(anchor);
    }

    private async void OnToggleDevToolsClick(object sender, RoutedEventArgs e)
    {
        await ToggleDevToolsAsync();
    }

    private void OnToggleDevToolsDockClick(object sender, RoutedEventArgs e)
    {
        _isDevToolsDockedBottom = !_isDevToolsDockedBottom;
        ApplyDevToolsLayout();
    }

    private async void OnCloseDevToolsClick(object sender, RoutedEventArgs e)
    {
        if (_isDevToolsOpen)
        {
            await ToggleDevToolsAsync();
        }
    }

    private async void OnOpenLocalFolderClick(object sender, RoutedEventArgs e)
    {
        if (PlatformServices is not null && _hostWindow is not null)
        {
            var project = await PlatformServices.LocalProjects.PickAndOpenFolderAsync(_hostWindow);
            if (project is not null)
            {
                await OpenNewTabAsync(project.EntryUrl);
            }
        }
        else
        {
            var demo = CoreService.RegisterLocalProject(@"C:\WedgedPreview\LocalSite", "index.html");
            await OpenNewTabAsync(demo.EntryUrl);
        }
    }

    private async void OnAuthorizeParentFolderClick(object sender, RoutedEventArgs e)
    {
        var path = _pendingLocalHtmlPath;
        LocalResourceBanner.Visibility = Visibility.Collapsed;
        _pendingLocalHtmlPath = null;

        if (string.IsNullOrEmpty(path))
        {
            return;
        }

        if (PlatformServices is not null)
        {
            var project = await PlatformServices.LocalProjects.AuthorizeParentFolderAndOpenAsync(path);
            if (project is not null)
            {
                await OpenNewTabAsync(project.EntryUrl);
            }
        }
    }

    private void OnDismissLocalBannerClick(object sender, RoutedEventArgs e)
    {
        LocalResourceBanner.Visibility = Visibility.Collapsed;
        _pendingLocalHtmlPath = null;
    }

    private async void OnInstallPwaClick(object sender, RoutedEventArgs e)
    {
        PwaHintBanner.Visibility = Visibility.Collapsed;

        if (PlatformServices is not null && _hostWindow is not null)
        {
            if (_detectedPwaManifest is not null)
            {
                await PlatformServices.Pwa.InstallPwaAsync(_detectedPwaManifest);
            }
            else
            {
                await PlatformServices.Pwa.InstallCurrentPageAsPwaAsync(_hostWindow);
            }
            return;
        }

        var activeTab = FindActiveTab(_currentViewModel);
        var candidate = _detectedPwaManifest ?? new PwaManifestCandidate(
            activeTab?.Title ?? "Wedged Web App",
            activeTab?.Url ?? "https://example.com",
            activeTab?.Url ?? "https://example.com",
            "#4CC2FF",
            null,
            null);
        CoreService.PreparePwaInstall(candidate, "pwa-icons");
    }

    private void OnDismissPwaBannerClick(object sender, RoutedEventArgs e)
    {
        PwaHintBanner.Visibility = Visibility.Collapsed;
    }

    private async void OnOpenSettingsClick(object sender, RoutedEventArgs e)
    {
        await OpenSettingsDialogAsync();
    }

    private async Task OpenSettingsDialogAsync()
    {
        if (_settingsDialogOpen || XamlRoot is null)
        {
            return;
        }

        OmniBarOverlayControl.Close();
        _settingsDialogOpen = true;
        UpdateNonClientDragRegions();
        try
        {
            var dialog = new SettingsDialog(CoreService, PlatformServices)
            {
                XamlRoot = XamlRoot,
            };
            await dialog.ShowAsync();
        }
        finally
        {
            _settingsDialogOpen = false;
            ScheduleNonClientRegionUpdate();
        }
    }

    private async void OnPageKeyDown(object sender, KeyRoutedEventArgs e)
    {
        var ctrlState = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        var ctrlDown = (ctrlState & global::Windows.UI.Core.CoreVirtualKeyStates.Down) != 0;
        if (ctrlDown && (int)e.Key == 188)
        {
            e.Handled = true;
            await OpenSettingsDialogAsync();
        }
    }

    private void OnFocusOmniBarAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        OnOpenOmniBarClick(this, new RoutedEventArgs());
        args.Handled = true;
    }

    private async void OnNewTabAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        await OpenNewTabAsync("https://example.com");
    }

    private async void OnCloseTabAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        var active = FindActiveTab(_currentViewModel);
        if (active is not null)
        {
            if (PlatformServices is not null)
            {
                await PlatformServices.WebViewHost.CloseTabAsync(active.Id);
            }
            var vm = CoreService.CloseTab(active.Id);
            await SyncActiveTabToWebViewAsync(vm);
        }
    }

    private void OnToggleSidebarAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        OnToggleSidebarClick(this, new RoutedEventArgs());
        args.Handled = true;
    }

    private async void OnToggleDevToolsAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        await ToggleDevToolsAsync();
    }

    private void OnReloadAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        OnReloadClick(this, new RoutedEventArgs());
        args.Handled = true;
    }

    private void OnGoBackAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        OnBackClick(this, new RoutedEventArgs());
        args.Handled = true;
    }

    private void OnGoForwardAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        OnForwardClick(this, new RoutedEventArgs());
        args.Handled = true;
    }

    private void OnEscapeAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        if (OmniBarOverlayControl.IsOpen)
        {
            OmniBarOverlayControl.Close();
            args.Handled = true;
        }
        else if (_motion.IsDrawerOpen)
        {
            _motion.SetDrawerOpen(false);
            args.Handled = true;
        }
    }
}
