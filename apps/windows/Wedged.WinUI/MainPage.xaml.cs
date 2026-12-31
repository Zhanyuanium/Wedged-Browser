using System.Globalization;
using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Microsoft.UI.Xaml.Navigation;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Controls;
using Wedged.WinUI.Motion;
using Windows.ApplicationModel.DataTransfer;
using Windows.Foundation;
using Windows.Graphics;
using Windows.Storage.Streams;
using Windows.System;
using Windows.UI;

namespace Wedged.WinUI;

/// <summary>
/// 07 — Interaction &amp; Visual Design Standard Windows 11 Fluent Shell.
/// Hosts a single unified Mica/Acrylic panel across wide and narrow layouts, a single rounded-rectangle
/// address bar across all four preference combinations, a zero-crossfade continuous horizontal/vertical
/// transforming toolbar, central-lens Space switchers, and strictly partitioned Page / More menus.
/// </summary>
public sealed partial class MainPage : Page
{
    private readonly ResponsiveMotionController _motion = new();
    private readonly List<NavigationHistoryEntry> _sessionHistory = [];

    private Window? _hostWindow;
    private BrowserViewModel _currentViewModel;
    private AddressBarStyle _addressStyle = AddressBarStyle.Independent;
    private AddressBarPosition _addressPosition = AddressBarPosition.Bottom;
    private readonly PointerEventHandler _shellPointer;

    private bool _isDevToolsOpen;
    private bool _isDevToolsDockedBottom;
    private bool _devToolsAvoidBottom;
    private bool ShouldAvoidBottomChrome => !_motion.IsSidebarDockedOpen;
    private double _devToolsPaneSize = 360.0;
    private bool _platformInitialized;
    private bool? _lastEmbeddedFlatToolbar;
    private readonly ThemeShadow _sheetShadow = new();
    private readonly Microsoft.UI.Composition.Visual _stageVisual;
    private double _viewportLeft = -1;
    private readonly InputSystemCursor _resizeCursor = InputSystemCursor.Create(InputSystemCursorShape.SizeWestEast);
    private bool _gripHovered;
    private int _handoffVersion;

    private double _lastPreviewScrollOffset;
    private PwaManifestCandidate? _detectedPwaManifest;
    private bool _installingPwa;
    private PwaAppInfo? _installedPwa;
    private bool _pwaStatusHovered;
    private bool _pwaStatusFocused;
    private int _pwaStatusVersion;
    private bool _settingsDialogOpen;
    private bool _backHoldConsumed;
    private bool _nonClientUpdatePending;
    private RectInt32[] _lastCaptionRects = Array.Empty<RectInt32>();
    private RectInt32[] _lastPassthroughRects = Array.Empty<RectInt32>();

    private IWedgedCoreService CoreService => App.CurrentApp.CoreService;
    private IPlatformServiceRegistry? PlatformServices => App.CurrentApp.PlatformServices;

    public MainPage()
    {
        InitializeComponent();
        ElementCompositionPreview.SetIsTranslationEnabled(MainStageGrid, true);
        _stageVisual = ElementCompositionPreview.GetElementVisual(MainStageGrid);
        _shellPointer = OnShellPointerObserved;

        _currentViewModel = CoreService.GetViewModel();
        DevToolsTitle.Text = WedgedStrings.DeveloperTools;
        LabelButton(DevToolsDockToggleButton, WedgedStrings.Pick("切换右侧或底部停靠", "Switch between right and bottom docking"));
        LabelButton(DevToolsCloseButton, WedgedStrings.Pick("关闭开发者工具", "Close Developer Tools"));
        PwaBannerInstallButton.Content = WedgedStrings.Pick("安装", "Install");
        PwaOpenButton.Content = WedgedStrings.Pick("立即打开", "Open App");
        PwaStatusBanner.PointerEntered += (_, _) => { _pwaStatusHovered = true; PausePwaDismissal(); };
        PwaStatusBanner.PointerExited += (_, _) => { _pwaStatusHovered = false; _ = DismissPwaStatusLaterAsync(); };
        PwaStatusBanner.GotFocus += (_, _) => { _pwaStatusFocused = true; PausePwaDismissal(); };
        PwaStatusBanner.LostFocus += (_, _) => { _pwaStatusFocused = false; _ = DismissPwaStatusLaterAsync(); };
        LabelButton(PwaDismissButton, WedgedStrings.Pick("关闭安装提示", "Dismiss install prompt"));

        AutomationProperties.SetName(BackButton, WedgedStrings.Back);
        ToolTipService.SetToolTip(BackButton, $"{WedgedStrings.Back} (Alt+Left)");
        AutomationProperties.SetName(ForwardButton, WedgedStrings.Forward);
        ToolTipService.SetToolTip(ForwardButton, $"{WedgedStrings.Forward} (Alt+Right)");
        AutomationProperties.SetName(MoreButton, WedgedStrings.More);
        ToolTipService.SetToolTip(MoreButton, WedgedStrings.More);
        AutomationProperties.SetName(SidebarEdgeGrip, WedgedStrings.OpenOrCloseTabList);
        ToolTipService.SetToolTip(SidebarEdgeGrip, WedgedStrings.Pick("拖动调整宽度，点按展开 / 收起 (Ctrl+S)", "Drag to resize, click to open or close (Ctrl+S)"));

        WireWorkspaceEvents();
        WireAddressBarEvents();
        WireFindInPageEvents();
        WireMotionEvents();

        Loaded += OnPageLoaded;
        Unloaded += OnPageUnloaded;
        ParallaxStage.AttachViewport(ViewportHostSlot);
        KeyDown += OnPageKeyDown;
    }

    private static void LabelButton(Button button, string text)
    {
        AutomationProperties.SetName(button, text);
        ToolTipService.SetToolTip(button, text);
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
        ShellRootGrid.AddHandler(PointerPressedEvent, _shellPointer, true);
        ShellRootGrid.AddHandler(PointerMovedEvent, _shellPointer, true);
        ActualThemeChanged += OnActualThemeChanged;
        _hostWindow ??= App.CurrentApp.MainWindowInstance;
        WindowCaptionOverlayControl.AttachWindow(_hostWindow);
        WindowCaptionOverlayControl.IslandRevealChanged += _motion.SetIslandReveal;

        if (XamlRoot is not null)
        {
            XamlRoot.Changed += OnXamlRootChanged;
        }

        AddressBar.Attach(_hostWindow, q => CoreService.QueryOmniBar(q, 8));

        _motion.AttachShell(
            stageRoot: ShellRootGrid,
            panelBorder: BrowserPanel,
            verticalColumnTint: VerticalColumnSurface,
            panelGrabHandle: PanelGrabHandle,
            pageDimScrim: PageDimScrim,
            sidebarEdgeGrip: SidebarEdgeGrip,
            backButton: BackButton,
            forwardButton: ForwardButton,
            moreButton: MoreButton,
            horizontalStrip: HorizontalSpaceStrip,
            verticalStrip: VerticalSpaceStrip,
            workspaceView: WorkspaceView,
            addressBar: AddressBar,
            parallaxStage: ParallaxStage,
            frameApplied: OnGeometryFrameApplied,
            settledClearanceCallback: OnChromeClearanceSettled);

        RefreshAddressBarPreferences();

        CoreService.StateChanged += OnCoreStateChanged;

        _motion.UpdateStageSize(ActualWidth, ActualHeight);
        RenderViewModel(CoreService.GetViewModel(), animateSpace: false);
        ShellRootGrid.Focus(FocusState.Programmatic);
        ScheduleNonClientRegionUpdate();

        await InitializePlatformServicesIfPresentAsync();
    }

    private void OnPageUnloaded(object sender, RoutedEventArgs e)
    {
        _pwaStatusVersion++;
        ShellRootGrid.RemoveHandler(PointerPressedEvent, _shellPointer);
        ShellRootGrid.RemoveHandler(PointerMovedEvent, _shellPointer);
        ActualThemeChanged -= OnActualThemeChanged;
        WindowCaptionOverlayControl.IslandRevealChanged -= _motion.SetIslandReveal;
        _handoffVersion++;
        ParallaxStage.CancelImmediate();
        CoreService.StateChanged -= OnCoreStateChanged;
        if (XamlRoot is not null)
        {
            XamlRoot.Changed -= OnXamlRootChanged;
        }

        if (PlatformServices is not null)
        {
            if (PlatformServices.WebViewHost is Services.WebView2HostService host)
            {
                host.AcceleratorRequested -= OnWebViewAccelerator;
                host.PreviewUpdated -= OnPreviewUpdated;
            }
            PlatformServices.WebViewHost.ActiveViewportScrollChanged -= OnActiveViewportScrollChanged;
            PlatformServices.WebViewHost.NewTabRequested -= OnWebViewNewTabRequested;
            PlatformServices.WebViewHost.PwaManifestDetected -= OnPwaManifestDetected;
            PlatformServices.DevTools.OpenStateChanged -= OnDevToolsServiceOpenStateChanged;
        }

        _motion.Dispose();
    }

    // =========================================================================
    // Event Wiring
    // =========================================================================
    private void WireWorkspaceEvents()
    {
        WorkspaceView.SetContextMenuProvider(tabId => CoreService.GetTabContextMenu(tabId));
        WorkspaceView.ContextMenuCreated += TrackFlyout;
        WorkspaceView.SetNewTabAutomationId("NewTabButton");
        WorkspaceView.LayoutGeometryChanged += () =>
        {
            if (_addressStyle == AddressBarStyle.Integrated) _motion.EvaluateAndApplyFrame();
            ScheduleNonClientRegionUpdate();
        };
        WorkspaceView.ScrollPositionChanged += () =>
        {
            _motion.OnListScroll();
            ScheduleNonClientRegionUpdate();
        };

        WorkspaceView.TabActivated += async tabId => await ActivateTabAsync(tabId, closeLiftedPanel: true);
        WorkspaceView.TabClosed += async tabId => await CloseTabByIdAsync(tabId);
        WorkspaceView.NewTabRequested += async () => await OpenBlankTabAsync();

        WorkspaceView.TabContextActionInvoked += async (tabId, actionId) =>
        {
            await HandleTabContextActionAsync(tabId, actionId);
        };

        HorizontalSpaceStrip.CreateSpaceRequested += () => ShowCreateSpaceFlyout(HorizontalSpaceStrip);
        VerticalSpaceStrip.CreateSpaceRequested += () => ShowCreateSpaceFlyout(VerticalSpaceStrip);
    }

    private void WireAddressBarEvents()
    {
        AddressBar.EditRequested += () =>
        {
            if (_motion.TryRestoreFromMinimizedOnTap()) return;
            FocusAddressBar();
        };

        AddressBar.ReloadOrStopRequested += () => OnReloadClick(this, new RoutedEventArgs());

        AddressBar.ActiveTabCloseRequested += async () =>
        {
            var active = FindActiveTab(_currentViewModel);
            if (_addressStyle == AddressBarStyle.Integrated && active?.IsPinned == true)
            {
                if (GetActiveSpace(_currentViewModel)?.TreeTabs.FirstOrDefault() is { } first)
                    await ActivateTabAsync(first.Id);
                else
                    await OpenBlankTabAsync();
            }
            else if (active is not null)
            {
                await CloseTabByIdAsync(active.Id);
            }
        };

        AddressBar.PageMenuRequested += ShowPageMenuAt;
        AddressBar.KeyboardHeightChanged += height => _motion.SetKeyboardHeight(height);
        AddressBar.SuggestionsChanged += () => _motion.EvaluateAndApplyFrame();
        AddressBar.SuggestionCommitted += OnOmniBarSuggestionCommitted;
        AddressBar.RawInputCommitted += OnOmniBarRawInputCommitted;
        AddressBar.Dismissed += () =>
        {
            _motion.SetEditing(false);
            ScheduleNonClientRegionUpdate();
        };
    }

    private void WireFindInPageEvents()
    {
        FindBar.QuerySubmitted += async (query, forward) =>
        {
            if (string.IsNullOrEmpty(query))
            {
                FindBar.SetMatchCount(0);
                if (PlatformServices is not null)
                {
                    await PlatformServices.WebViewHost.ClearFindInPageAsync();
                }
                return;
            }

            if (PlatformServices is not null)
            {
                var count = await PlatformServices.WebViewHost.FindInPageAsync(query, forward);
                FindBar.SetMatchCount(count);
            }
            else
            {
                var text = $"{PreviewTitleText.Text} {PreviewUrlText.Text}";
                var hit = text.Contains(query, StringComparison.OrdinalIgnoreCase) ? 1 : 0;
                FindBar.SetMatchCount(hit);
            }
        };

        FindBar.Closed += async () =>
        {
            if (PlatformServices is not null)
            {
                await PlatformServices.WebViewHost.ClearFindInPageAsync();
            }
        };
    }

    private void WireMotionEvents()
    {
        _motion.TabScrubPreparingNeighbor += baseSwipeIdx =>
        {
            var prev = AddressBar.SwipeTabAt(baseSwipeIdx - 1);
            var next = AddressBar.SwipeTabAt(baseSwipeIdx + 1);
            var activeSpace = GetActiveSpace(_currentViewModel);
            var accent = WedgedUiHelpers.ParseHexColor(activeSpace?.AccentHex, Color.FromArgb(255, 59, 130, 246));
            ParallaxStage.BeginScrub(prev, next, accent, PlatformServices?.WebViewHost);
        };

        _motion.TabSwipeCommittedToIndex += targetIdx =>
        {
            if (AddressBar.SwipeTabAt(targetIdx) is not { } targetTab)
            {
                return false;
            }

            var delta = targetIdx - AddressBar.ActiveIndex;
            var vm = CoreService.ActivateTab(targetTab.Id);
            if (vm.ActiveTabId != targetTab.Id) return false;

            if (delta != 0)
            {
                IncomingPreview.Source = ParallaxStage.IncomingImage(delta);
            }
            _ = PresentIncomingTabAsync(vm, ++_handoffVersion);
            return true;
        };

        _motion.NewTabSwipeCommitted += async () => await OpenBlankTabAsync();

        _motion.SpaceIndexCommitted += async spaceIdx =>
        {
            var spaces = _currentViewModel.Spaces;
            if (spaceIdx < 0 || spaceIdx >= spaces.Count) return;
            var targetSpace = spaces[spaceIdx];
            if (targetSpace.Id == _currentViewModel.ActiveSpaceId) return;

            await PresentSpaceAsync(CoreService.SwitchSpace(targetSpace.Id));
        };

        _motion.MotionSettled += () =>
        {
            ScheduleNonClientRegionUpdate();
            if (_isDevToolsOpen && _devToolsAvoidBottom != ShouldAvoidBottomChrome)
                ApplyDevToolsLayout();
        };
    }

    // =========================================================================
    // Geometry Frame Application (Panel Material + Main Web Stage Placement)
    // =========================================================================
    private void OnGeometryFrameApplied(OnePanelGeometryFrame frame)
    {
        // Reflow the page once per sidebar transition. Slide a full-width
        // viewport under the window clip until the sidebar reaches its dock.
        var targetLeft = Math.Max(0, frame.WebViewportBounds.X);
        var inset = frame.PanelPose == 0 && _motion.PanelOpenProgress == 1 ? targetLeft : 0;
        if (targetLeft != _viewportLeft || MainStageGrid.Margin.Left != inset)
        {
            _viewportLeft = targetLeft;
            if (MainStageGrid.Margin.Left != inset)
                MainStageGrid.Margin = new Thickness(inset, 0, 0, 0);
            _stageVisual.Properties.InsertVector3("Translation", new System.Numerics.Vector3((float)(targetLeft - inset), 0, 0));
            WindowCaptionOverlayControl.UpdateSidebarClearance(targetLeft);
        }

        var overlayTop = Math.Max(58, frame.SettledTopFixedClearanceDip);
        if (PageOverlays.Margin.Top != overlayTop)
            PageOverlays.Margin = new Thickness(16, overlayTop, 16, 0);

        // Keep material and divider out of layout so the list's origin never
        // changes by a border pixel during a pose transition.
        // Keep the sheet legible over the web until it reaches the Mica area.
        var sheet = Math.Min(1, frame.PanelPose * 8);
        PanelSheet.Opacity = sheet;
        DockDivider.Opacity = 1 - sheet;
        var radius = 12 * frame.PanelPose;
        BrowserPanel.CornerRadius = PanelSheet.CornerRadius = _addressPosition == AddressBarPosition.Top
            ? new CornerRadius(0, 0, radius, radius) : new CornerRadius(radius, radius, 0, 0);
        var shadow = frame.PanelPose > 0 ? _sheetShadow : null;
        if (BrowserPanel.Shadow != shadow) BrowserPanel.Shadow = shadow;
        if (!_gripHovered) SidebarEdgeGripPill.Opacity = targetLeft < 12 ? 0.28 : 0;
        ScheduleNonClientRegionUpdate();

        // Toolbar button surface adapts smoothly between panel-embedded flat and floating Acrylic
        if (_lastEmbeddedFlatToolbar != frame.IsEmbeddedFlat)
        {
            _lastEmbeddedFlatToolbar = frame.IsEmbeddedFlat;
            var bg = frame.IsEmbeddedFlat
                ? WedgedUiHelpers.TryGetThemeBrush("WedgedPanelDockedRestFillBrush", Color.FromArgb(18, 255, 255, 255))
                : WedgedUiHelpers.TryGetThemeBrush("WedgedFloatingAcrylicBrush", Color.FromArgb(228, 36, 39, 46));
            var stroke = frame.IsEmbeddedFlat
                ? WedgedUiHelpers.TryGetThemeBrush("WedgedPanelDockedStrokeBrush", Color.FromArgb(24, 255, 255, 255))
                : WedgedUiHelpers.TryGetThemeBrush("WedgedFloatingStrokeBrush", Color.FromArgb(38, 255, 255, 255));

            foreach (var btn in new[] { BackButton, ForwardButton, MoreButton })
            {
                btn.Background = bg;
                btn.BorderBrush = stroke;
            }
        }
    }

    private void OnActualThemeChanged(FrameworkElement sender, object args)
    {
        _lastEmbeddedFlatToolbar = null;
        _motion.EvaluateAndApplyFrame();
    }

    private void OnChromeClearanceSettled(double topLayout, double topFixed, double bottomLayout, double bottomFixed)
    {
        PreviewCanvasScroll.Padding = new Thickness(0, topLayout, 0, bottomLayout);
        if (PlatformServices?.WebViewHost is { } host)
            _ = host.SetChromeClearanceAsync(topLayout, topFixed, bottomLayout, bottomFixed);
    }

    // =========================================================================
    // Platform Services Initialization
    // =========================================================================
    private async Task InitializePlatformServicesIfPresentAsync()
    {
        if (_platformInitialized || PlatformServices is null || _hostWindow is null)
        {
            return;
        }

        _platformInitialized = true;
        var webViewHost = PlatformServices.WebViewHost;

        if (webViewHost is Services.WebView2HostService host)
        {
            host.AcceleratorRequested += OnWebViewAccelerator;
            host.PreviewUpdated += OnPreviewUpdated;
        }
        webViewHost.ActiveViewportScrollChanged += OnActiveViewportScrollChanged;
        webViewHost.NewTabRequested += OnWebViewNewTabRequested;
        webViewHost.PwaManifestDetected += OnPwaManifestDetected;
        PlatformServices.DevTools.OpenStateChanged += OnDevToolsServiceOpenStateChanged;

        try
        {
            await webViewHost.InitializeAsync(_hostWindow);

            var persistentHost = webViewHost.PersistentViewportHost;
            if (!ViewportHostSlot.Children.Contains(persistentHost))
            {
                ViewportHostSlot.Children.Add(persistentHost);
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
            }
        }
        catch
        {
            PreviewCanvasScroll.Visibility = Visibility.Visible;
        }
    }

    private void OnPageSizeChanged(object sender, SizeChangedEventArgs e)
    {
        _motion.UpdateStageSize(e.NewSize.Width, e.NewSize.Height);
        ApplyDevToolsLayout();
        ScheduleNonClientRegionUpdate();
    }

    private void OnXamlRootChanged(XamlRoot sender, XamlRootChangedEventArgs args)
    {
        ScheduleNonClientRegionUpdate();
    }

    // 07 §5 & §8.9: Close buttons follow the latest input device immediately
    private void OnShellPointerObserved(object sender, PointerRoutedEventArgs e)
    {
        var mode = e.Pointer.PointerDeviceType is PointerDeviceType.Touch or PointerDeviceType.Pen
            ? ChromeInputMode.Touch
            : ChromeInputMode.Pointer;
        _motion.SetInputMode(mode);
    }

    // =========================================================================
    // Native Windows 11 Left Sidebar Blank-Space Drag Region (InputNonClientPointerSource)
    // =========================================================================
    private void TrackFlyout(FlyoutBase flyout)
    {
        flyout.Opened += (_, _) => UpdateNonClientDragRegions();
        flyout.Closed += (_, _) => ScheduleNonClientRegionUpdate();
    }

    private void ScheduleNonClientRegionUpdate()
    {
        if (_nonClientUpdatePending) return;
        _nonClientUpdatePending = true;
        DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            _nonClientUpdatePending = false;
            UpdateNonClientDragRegions();
        });
    }

    private void UpdateNonClientDragRegions()
    {
        if (_hostWindow?.AppWindow is null || XamlRoot is null) return;

        InputNonClientPointerSource nonClient;
        try
        {
            nonClient = InputNonClientPointerSource.GetForWindowId(_hostWindow.AppWindow.Id);
        }
        catch
        {
            return;
        }

        var enableSidebarDrag =
            _motion.IsSidebarDockedOpen && _motion.LastFrame.PanelPose < 0.005f &&
            _motion.PanelOpenProgress > 0.95f &&
            !AddressBar.IsOpen &&
            !_settingsDialogOpen &&
            BrowserPanel.Visibility == Visibility.Visible &&
            BrowserPanel.ActualWidth > 1 &&
            BrowserPanel.ActualHeight > 1 &&
            VisualTreeHelper.GetOpenPopupsForXamlRoot(XamlRoot).Count == 0;

        if (!enableSidebarDrag)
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
        var sidebarDipRect = new Rect(0, 0, _motion.SidebarWidthDip, ActualHeight);
        var captionRects = new[] { ScaleRect(sidebarDipRect, scale) };

        var frame = _motion.LastFrame;
        var passthroughList = new List<RectInt32>(10);
        void AddFloating(FrameworkElement element, Rect bounds)
        {
            if (element.Visibility == Visibility.Visible && element.IsHitTestVisible &&
                bounds.Width > 0 && bounds.Height > 0)
                passthroughList.Add(ScaleRect(bounds, scale));
        }

        AddFloating(BackButton, frame.BackBounds);
        AddFloating(ForwardButton, frame.ForwardBounds);
        AddFloating(MoreButton, frame.MoreBounds);
        AddFloating(HorizontalSpaceStrip, frame.HorizontalStripBounds);
        AddFloating(VerticalSpaceStrip, frame.VerticalStripBounds);
        AddFloating(SidebarEdgeGrip, frame.EdgeGripBounds);
        if (AddressBar.Surface.IsHitTestVisible) AddFloating(AddressBar, frame.AddressBounds);

        var unclipped = new List<FrameworkElement>(1);
        var scrollClipped = new List<FrameworkElement>(4);
        WorkspaceView.CollectPassthroughElements(unclipped, scrollClipped, out var scrollClipContainer);

        foreach (var el in unclipped)
        {
            if (TryGetScaledBounds(el, scale, clipBounds: null, out var rect))
            {
                passthroughList.Add(rect);
            }
        }

        Rect? scrollClipDip = TryGetElementRectInRoot(scrollClipContainer, out var clipRect) ? clipRect : null;
        foreach (var el in scrollClipped)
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
            var origin = WorkspaceView.GetStationaryOrigin(element, ShellRootGrid);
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

        scaledRect = ScaleRect(rect, scale);
        return scaledRect.Width > 0 && scaledRect.Height > 0;
    }

    private static RectInt32 ScaleRect(Rect rect, double scale)
    {
        var x = (int)Math.Floor(rect.X * scale);
        var y = (int)Math.Floor(rect.Y * scale);
        var w = (int)Math.Ceiling(rect.Right * scale) - x;
        var h = (int)Math.Ceiling(rect.Bottom * scale) - y;
        return new RectInt32(x, y, Math.Max(0, w), Math.Max(0, h));
    }

    private static bool AreRectArraysEqual(RectInt32[] a, RectInt32[] b)
    {
        if (a.Length != b.Length) return false;
        for (var i = 0; i < a.Length; i++)
        {
            if (a[i].X != b[i].X || a[i].Y != b[i].Y || a[i].Width != b[i].Width || a[i].Height != b[i].Height)
            {
                return false;
            }
        }
        return true;
    }

    // =========================================================================
    // State Projection & Binding
    // =========================================================================
    private void OnCoreStateChanged(BrowserViewModel vm)
    {
        if (DispatcherQueue.HasThreadAccess)
        {
            RenderViewModel(vm, animateSpace: true);
        }
        else
        {
            DispatcherQueue.TryEnqueue(() => RenderViewModel(vm, animateSpace: true));
        }
    }

    private void RenderViewModel(
        BrowserViewModel vm,
        bool animateSpace)
    {
        var activeTab = FindActiveTab(vm);
        if (activeTab is { IsLoading: true } &&
            activeTab.Id == _currentViewModel.ActiveTabId &&
            activeTab.Title.StartsWith("chrome-extension://", StringComparison.OrdinalIgnoreCase) &&
            activeTab.Title.EndsWith("/probe.html", StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        var tabChanged = _currentViewModel.ActiveTabId != vm.ActiveTabId;
        if (tabChanged)
        {
            _detectedPwaManifest = null;
            PwaHintBanner.Visibility = Visibility.Collapsed;
        }
        var prevMerged = tabChanged && _currentViewModel.ActiveSpaceId == vm.ActiveSpaceId
            ? _motion.CaptureCurrentAddressBounds() : null;
        _currentViewModel = vm;

        // Record non-blank active page visits in local session history list for HistoryFlyout
        if (activeTab is { IsLoading: false } && !WedgedUiHelpers.IsBlankOrNewTabUrl(activeTab.Url))
        {
            _sessionHistory.RemoveAll(h => string.Equals(h.Url, activeTab.Url, StringComparison.Ordinal));
            _sessionHistory.Insert(0, new NavigationHistoryEntry(activeTab.Url, activeTab.Title));
            if (_sessionHistory.Count > 200) _sessionHistory.RemoveAt(_sessionHistory.Count - 1);
        }

        // Update single panel & both Space strips
        WorkspaceView.UpdateViewModel(vm);
        HorizontalSpaceStrip.SetSpaces(vm.Spaces);
        VerticalSpaceStrip.SetSpaces(vm.Spaces);
        _motion.SyncActiveSpaceIndex(WorkspaceView.ActiveSpaceIndex, animate: animateSpace);

        // Bind address bar swipe sequence (07 §2.3: active pinned tab at head, then tree tabs, then null New Tab slot)
        var activeSpace = GetActiveSpace(vm);
        var accent = WedgedUiHelpers.ParseHexColor(activeSpace?.AccentHex, Color.FromArgb(255, 59, 130, 246));
        AddressBar.BindSwipeSequence(activeSpace, vm.ActiveTabId, accent);

        // Keep Back enabled for history via right-click or long press.
        _motion.SetCanGoBack(activeTab?.CanGoBack == true);
        _motion.SetCanGoForward(activeTab?.CanGoForward == true);

        PreviewSpaceText.Text = activeSpace?.Name ?? "Wedged";
        PreviewTitleText.Text = activeTab?.Title ?? "Wedged";
        PreviewUrlText.Text = activeTab?.Url ?? "about:blank";
        PreviewDevToolsTargetText.Text = WedgedStrings.Pick("目标：", "Target: ") + (activeTab?.Url ?? "about:blank");

        if (tabChanged)
        {
            _motion.NotifyActiveTabSwitched(prevMerged, AddressBar.ActiveIndex);
        }
        else
        {
            _motion.EvaluateAndApplyFrame();
        }

        ScheduleNonClientRegionUpdate();
    }

    private static SpaceSnapshot? GetActiveSpace(BrowserViewModel vm) =>
        vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();

    private static TabNodeSnapshot? FindActiveTab(BrowserViewModel vm)
    {
        if (GetActiveSpace(vm) is not { } space) return null;
        var tabs = space.TreeTabs.Concat(space.PinnedTabs);
        return tabs.FirstOrDefault(t => t.Id == vm.ActiveTabId) ?? tabs.MaxBy(t => t.LastActiveUnixMs);
    }

    private async Task PresentSpaceAsync(BrowserViewModel vm)
    {
        if (FindActiveTab(vm) is not { } tab)
        {
            await OpenBlankTabAsync(focus: false);
            return;
        }
        var version = ++_handoffVersion;
        IncomingPreview.Source = ParallaxStage.CachedImage(tab.Id, PlatformServices?.WebViewHost);
        await PresentIncomingTabAsync(vm, version);
    }

    private void OnPreviewUpdated(string id, byte[] bytes)
    {
        if (PlatformServices != null)
        {
            _ = ParallaxStage.WarmAsync(id, bytes, PlatformServices.WebViewHost);
        }
    }

    private async Task SyncActiveTabToWebViewAsync(BrowserViewModel vm)
    {
        var activeTab = FindActiveTab(vm);
        if (activeTab is not null && PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.ActivateTabAsync(activeTab.Id, activeTab.Url);
            if (_currentViewModel.ActiveTabId != activeTab.Id) return;
            if (_isDevToolsOpen)
            {
                await PlatformServices.DevTools.OpenForTabAsync(activeTab.Id);
            }
            if (FindBar.IsOpen && !string.IsNullOrEmpty(FindBar.Query))
            {
                var count = await PlatformServices.WebViewHost.FindInPageAsync(FindBar.Query, forward: true);
                FindBar.SetMatchCount(count);
            }
        }
    }

    private async Task ActivateTabAsync(string tabId, bool closeLiftedPanel = false)
    {
        var vm = CoreService.ActivateTab(tabId);
        if (closeLiftedPanel && _motion.IsLiftedPanelOpen) _motion.SetPanelOpen(false);
        await SyncActiveTabToWebViewAsync(vm);
    }

    private async Task OpenBlankTabAsync(bool focus = true)
    {
        if (focus && _motion.IsLiftedPanelOpen) _motion.SetPanelOpen(false);
        var created = CoreService.OpenTab("about:blank", _currentViewModel.ActiveSpaceId);
        // Hide the outgoing live surface before the parallax transform resets.
        IncomingPreview.Source = null;
        await PresentIncomingTabAsync(_currentViewModel, ++_handoffVersion);
        if (focus && _currentViewModel.ActiveTabId == created.Id && IsLoaded) FocusAddressBar();
    }

    private async Task OpenUrlInNewTabAsync(string url, string? parentTabId = null)
    {
        var created = CoreService.OpenTab(url, _currentViewModel.ActiveSpaceId, parentTabId);
        if (PlatformServices is not null)
            await PlatformServices.WebViewHost.ActivateTabAsync(created.Id, created.Url);
    }

    private async Task CloseTabByIdAsync(string tabId)
    {
        if (PlatformServices is not null)
        {
            await PlatformServices.WebViewHost.CloseTabAsync(tabId);
        }

        var vm = CoreService.CloseTab(tabId);
        var space = GetActiveSpace(vm);
        if (space is not null && space.PinnedTabs.Count == 0 && space.TreeTabs.Count == 0)
        {
            await OpenBlankTabAsync(focus: false);
            return;
        }
        await SyncActiveTabToWebViewAsync(vm);
    }

    private async Task NavigateOrOpenAsync(string rawInput)
    {
        var activeTab = FindActiveTab(_currentViewModel);
        var url = NormalizeInputToUrl(rawInput);

        if (activeTab is null)
        {
            await OpenUrlInNewTabAsync(url);
            return;
        }

        if (PlatformServices is not null && !WedgedUiHelpers.IsBlankOrNewTabUrl(activeTab.Url))
        {
            await PlatformServices.WebViewHost.NavigateActiveAsync(url);
        }
        else if (PlatformServices is not null)
        {
            CoreService.UpdateTabNavigation(activeTab.Id, url, WedgedUiHelpers.ExtractDisplayHost(url), null, true, false, false);
            await PlatformServices.WebViewHost.NavigateActiveAsync(url);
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

    private string NormalizeInputToUrl(string input)
    {
        if (LocalFileUri.TryNormalize(input, out var fileUri)) return fileUri;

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

        var template = CoreService.GetSettings().FirstOrDefault(s => s.Key == "ux.searchEngine")?.StringValue;
        if (template is null || !template.Contains("{query}", StringComparison.Ordinal))
            template = "https://www.bing.com/search?q={query}";
        return template.Replace("{query}", Uri.EscapeDataString(trimmed), StringComparison.Ordinal);
    }

    private async Task PresentIncomingTabAsync(BrowserViewModel vm, int version)
    {
        if (PlatformServices == null) return;
        var live = PlatformServices.WebViewHost.PersistentViewportHost;
        live.Opacity = IncomingPreview.Source is null ? 1 : 0;
        try
        {
            await SyncActiveTabToWebViewAsync(vm);
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine(ex);
        }
        finally
        {
            if (version == _handoffVersion) live.Opacity = 1;
        }
        if (IncomingPreview.Source is not null)
        {
            await Task.Delay(120);
            if (version == _handoffVersion) IncomingPreview.Source = null;
        }
    }

    // =========================================================================
    // 07 §6 Strictly Partitioned Page Menu, More Menu & Back History Menu
    // =========================================================================
    private BrowserMenuActions BuildMenuActions() => new()
    {
        Share = () =>
        {
            var tab = FindActiveTab(_currentViewModel);
            if (tab is null || WedgedUiHelpers.IsBlankOrNewTabUrl(tab.Url) || _hostWindow is null) return;
            try
            {
                App.ShowSystemShareUi(_hostWindow, tab.Title, tab.Url);
            }
            catch
            {
                CopyUrlToClipboard(tab.Url);
            }
        },
        CopyLink = () =>
        {
            var tab = FindActiveTab(_currentViewModel);
            if (tab is not null && !WedgedUiHelpers.IsBlankOrNewTabUrl(tab.Url))
            {
                CopyUrlToClipboard(tab.Url);
            }
        },
        TogglePin = () =>
        {
            var tab = FindActiveTab(_currentViewModel);
            if (tab is not null) CoreService.TogglePinTab(tab.Id);
        },
        FindInPage = () =>
        {
            AddressBar.Close();
            FindBar.Open();
        },
        SetSiteProtection = protect =>
        {
            var tab = FindActiveTab(_currentViewModel);
            if (tab is not null && Uri.TryCreate(tab.Url, UriKind.Absolute, out var uri) && !string.IsNullOrEmpty(uri.Host))
            {
                var currentlyProtected = !_currentViewModel.Adblock.CurrentSiteAllowlisted;
                if (protect != currentlyProtected)
                {
                    CoreService.ToggleSiteAllowlist(uri.Host);
                }
            }
        },
        SetGlobalBlocking = enabled => CoreService.SetAdblockEnabled(enabled),
        Extensions = () => ShowExtensionsFlyoutAt(AddressBar.Surface),
        InstallAsWebApp = () => OnInstallPwaClick(this, new RoutedEventArgs()),
        DeveloperTools = () => _ = ToggleDevToolsAsync(),
        PrivateWindow = () => App.LaunchBrowserWindow(isPrivate: true),
        History = () => ShowHistoryFlyoutAt(MoreButton),
        Downloads = () =>
        {
            if (PlatformServices is not null)
            {
                PlatformServices.WebViewHost.OpenDownloadsUi();
            }
            else
            {
                OpenUserDownloadsFolderFallback();
            }
        },
        NewWindow = () => App.LaunchBrowserWindow(isPrivate: false),
        TogglePanel = () => _motion.TogglePanel(),
        Settings = () => _ = OpenSettingsDialogAsync(),
        Forward = () => OnForwardClick(this, new RoutedEventArgs()),
        Back = () => OnBackClick(this, new RoutedEventArgs()),
        NavigateHistory = (index, url) => _ = NavigateHistoryAsync(index, url),
    };

    private static void CopyUrlToClipboard(string url)
    {
        var pkg = new DataPackage();
        pkg.SetText(url);
        if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Scheme is "http" or "https")
        {
            pkg.SetWebLink(uri);
        }
        Clipboard.SetContent(pkg);
    }

    private static void OpenUserDownloadsFolderFallback()
    {
        try
        {
            var downloads = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");
            if (Directory.Exists(downloads))
            {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(downloads) { UseShellExecute = true });
            }
        }
        catch (Exception ex)
        {
            System.Diagnostics.Debug.WriteLine(ex);
        }
    }

    private void ShowPageMenuAt(FrameworkElement anchor, Point? position)
    {
        var active = FindActiveTab(_currentViewModel);
        var state = new PageMenuState(active, _currentViewModel.Adblock);
        var flyout = BrowserMenus.CreatePageMenuFlyout(state, BuildMenuActions());
        TrackFlyout(flyout);
        if (position is Point pt)
        {
            flyout.ShowAt(anchor, pt);
        }
        else
        {
            flyout.ShowAt(anchor);
        }
    }

    private void OnMoreButtonClick(object sender, RoutedEventArgs e)
    {
        var active = FindActiveTab(_currentViewModel);
        var pageState = new PageMenuState(active, _currentViewModel.Adblock);
        var moreState = new MoreMenuState(pageState, _motion.IsWideMode,
            _motion.IsWideMode ? _motion.IsSidebarDockedOpen : _motion.IsLiftedPanelOpen, _motion.CanTogglePanel);
        var flyout = BrowserMenus.CreateMoreMenuFlyout(moreState, BuildMenuActions());
        TrackFlyout(flyout);
        flyout.Placement = _motion.IsVerticalToolbar
            ? FlyoutPlacementMode.RightEdgeAlignedBottom
            : FlyoutPlacementMode.TopEdgeAlignedRight;
        flyout.ShowAt(MoreButton);
    }

    private async Task NavigateHistoryAsync(int index, string url)
    {
        var tabId = _currentViewModel.ActiveTabId;
        if (PlatformServices?.WebViewHost is { } host && await host.NavigateToHistoryIndexAsync(index)) return;
        if (_currentViewModel.ActiveTabId == tabId) await NavigateOrOpenAsync(url);
    }

    private async Task ShowBackHistoryMenu()
    {
        var active = FindActiveTab(_currentViewModel);
        NavigationHistorySnapshot? snap = null;
        if (active is not null)
        {
            if (PlatformServices?.WebViewHost is { } host)
                snap = await host.GetLiveNavigationHistoryAsync();
            if (!IsLoaded || active.Id != FindActiveTab(_currentViewModel)?.Id) return;
            try { snap ??= CoreService.GetTabHistorySnapshot(active.Id); }
            catch (Exception ex) { System.Diagnostics.Debug.WriteLine(ex); }
        }
        var state = new BackHistoryMenuState(
            CanGoForward: active?.CanGoForward == true,
            CanGoBack: active?.CanGoBack == true,
            History: snap);
        var flyout = BrowserMenus.CreateBackHistoryMenuFlyout(state, BuildMenuActions());
        TrackFlyout(flyout);
        flyout.Placement = _motion.IsVerticalToolbar
            ? FlyoutPlacementMode.RightEdgeAlignedTop
            : FlyoutPlacementMode.TopEdgeAlignedLeft;
        flyout.ShowAt(BackButton);
    }

    private static void ApplyFlyoutStyle(Flyout flyout)
    {
        if (Application.Current.Resources.TryGetValue("WedgedCleanFlyoutPresenterStyle", out var style)
            && style is Style presenterStyle)
            flyout.FlyoutPresenterStyle = presenterStyle;
    }

    private void ShowHistoryFlyoutAt(FrameworkElement anchor)
    {
        var view = new HistoryFlyout();
        var openTabs = _currentViewModel.Spaces.SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs)).ToList();
        var historyEntries = new List<NavigationHistoryEntry>(_sessionHistory);
        foreach (var item in CoreService.QueryOmniBar("http", 30))
        {
            if (item.Kind == OmniBarSuggestionKind.History)
            {
                historyEntries.Add(new NavigationHistoryEntry(item.UrlOrAction, item.Title));
            }
        }
        view.Bind(historyEntries, openTabs);

        var flyout = new Flyout
        {
            Placement = _motion.IsVerticalToolbar ? FlyoutPlacementMode.RightEdgeAlignedBottom : FlyoutPlacementMode.Top,
            Content = view,
        };
        ApplyFlyoutStyle(flyout);
        TrackFlyout(flyout);
        view.HistoryItemSelected += async url =>
        {
            flyout.Hide();
            var existing = openTabs.FirstOrDefault(t => string.Equals(t.Url, url, StringComparison.Ordinal));
            if (existing is not null)
            {
                await ActivateTabAsync(existing.Id, closeLiftedPanel: true);
            }
            else
            {
                await NavigateOrOpenAsync(url);
            }
        };
        flyout.ShowAt(anchor);
    }

    private void ShowExtensionsFlyoutAt(FrameworkElement anchor)
    {
        var content = new ExtensionsFlyout();
        content.Configure(CoreService, PlatformServices, _hostWindow);

        var flyout = new Flyout
        {
            Placement = _motion.LastFrame.AddressBounds.Y < ActualHeight / 2 ? FlyoutPlacementMode.BottomEdgeAlignedLeft : FlyoutPlacementMode.Top,
            Content = content,
        };
        ApplyFlyoutStyle(flyout);
        TrackFlyout(flyout);
        content.PopupCreated += TrackFlyout;
        content.AttachHostFlyout(flyout);
        flyout.ShowAt(anchor);
    }

    private void ShowCreateSpaceFlyout(FrameworkElement anchor)
    {
        var selectedAccent = "#3B82F6";
        var nameInput = new TextBox
        {
            PlaceholderText = WedgedStrings.NewSpace,
            Width = 216,
        };

        var swatches = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        foreach (var hex in new[] { "#3B82F6", "#10B981", "#D97706", "#8B5CF6", "#EC4899", "#0EA5E9" })
        {
            var color = WedgedUiHelpers.ParseHexColor(hex, Color.FromArgb(255, 59, 130, 246));
            var btn = new Button
            {
                Width = 24,
                Height = 24,
                Padding = new Thickness(0),
                CornerRadius = new CornerRadius(12),
                Background = new SolidColorBrush(color),
                BorderThickness = new Thickness(0),
                Tag = hex,
            };
            btn.Click += (s, _) =>
            {
                if (s is Button { Tag: string h }) selectedAccent = h;
            };
            swatches.Children.Add(btn);
        }

        var createBtn = new Button
        {
            Content = WedgedStrings.Create,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            CornerRadius = new CornerRadius(4),
        };
        if (Application.Current.Resources.TryGetValue("AccentButtonStyle", out var styleObj) && styleObj is Style accentStyle)
        {
            createBtn.Style = accentStyle;
        }

        var panel = new StackPanel { Padding = new Thickness(14), Spacing = 10, Width = 252 };
        panel.Children.Add(new TextBlock
        {
            Text = WedgedStrings.CreateSpace,
            FontSize = 13,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        });
        panel.Children.Add(nameInput);
        panel.Children.Add(swatches);
        panel.Children.Add(createBtn);

        var flyout = new Flyout
        {
            Placement = _motion.IsVerticalToolbar ? FlyoutPlacementMode.Right : FlyoutPlacementMode.Top,
            Content = panel,
        };

        ApplyFlyoutStyle(flyout);
        TrackFlyout(flyout);
        void Commit()
        {
            var name = nameInput.Text.Trim();
            if (string.IsNullOrEmpty(name))
            {
                name = $"{WedgedStrings.NewSpace} {_currentViewModel.Spaces.Count + 1}";
            }
            flyout.Hide();
            _ = PresentSpaceAsync(CoreService.CreateSpace(name, "", selectedAccent));
        }

        createBtn.Click += (_, _) => Commit();
        nameInput.KeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Enter)
            {
                e.Handled = true;
                Commit();
            }
        };

        flyout.ShowAt(anchor);
    }

    // =========================================================================
    // Webpage Scroll Coupling & Platform Events
    // =========================================================================
    private void OnActiveViewportScrollChanged(double deltaY, double scrollTopY)
    {
        if (DispatcherQueue.HasThreadAccess)
        {
            _motion.OnViewportScrolled(deltaY, scrollTopY);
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

        if (Math.Abs(deltaY) > 0.1)
        {
            _motion.OnViewportScrolled(PreviewCanvasScroll.ScrollableHeight < 160 ? 0 : deltaY, currentOffset);
        }
    }

    private void OnPwaManifestDetected(string tabId, PwaManifestCandidate? candidate)
    {
        if (App.CurrentApp.IsPrivateWindow) return;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_currentViewModel.ActiveTabId != tabId) return;
            _detectedPwaManifest = candidate;
            if (candidate is not null && !_installingPwa)
            {
                PwaBannerTitleText.Text = WedgedStrings.Pick($"将“{candidate.Name}”安装为应用", $"Install \"{candidate.Name}\" as an app");
                PwaBannerSubtitleText.Text = candidate.StartUrl;
                PwaHintBanner.Visibility = Visibility.Visible;
            }
            else
            {
                PwaHintBanner.Visibility = Visibility.Collapsed;
            }
        });
    }

    private void OnWebViewNewTabRequested(string url, string? parentTabId)
    {
        DispatcherQueue.TryEnqueue(async () => await OpenUrlInNewTabAsync(url, parentTabId));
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
        _devToolsAvoidBottom = ShouldAvoidBottomChrome;
        DevToolsPaneBorder.Margin = new Thickness(0, 0, 0, _devToolsAvoidBottom ? 72 : 0);

        var dockBottom = _isDevToolsDockedBottom || !_motion.IsWideMode;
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
            DevToolsDockIcon.Glyph = "\uE90D";
        }
    }

    private void OnDevToolsSplitterDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        var dockBottom = _isDevToolsDockedBottom || !_motion.IsWideMode;
        var delta = dockBottom ? -e.Delta.Translation.Y : -e.Delta.Translation.X;
        _devToolsPaneSize = Math.Clamp(_devToolsPaneSize + delta, 220.0, 720.0);
        ApplyDevToolsLayout();
    }

    // =========================================================================
    // Tab Context Actions, Button & Keyboard Handlers
    // =========================================================================
    private async Task HandleTabContextActionAsync(string tabId, string actionId)
    {
        const string movePrefix = "tab.move:";
        if (actionId.StartsWith(movePrefix, StringComparison.Ordinal))
        {
            var targetSpaceId = actionId[movePrefix.Length..];
            if (!_currentViewModel.Spaces.Any(space => space.Id == targetSpaceId)) return;
            var activeId = _currentViewModel.ActiveTabId;
            var moved = CoreService.MoveTab(tabId, targetSpaceId, null, int.MaxValue);
            if (tabId == activeId || moved.ActiveTabId != activeId)
                await SyncActiveTabToWebViewAsync(moved);
            return;
        }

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
                    await OpenUrlInNewTabAsync(target.Url, target.ParentTabId);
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
                await CloseTabByIdAsync(tabId);
                break;
        }
    }

    private async void OnOmniBarSuggestionCommitted(OmniBarSuggestion suggestion)
    {
        if (suggestion.Kind == OmniBarSuggestionKind.OpenTab && !string.IsNullOrEmpty(suggestion.TabId))
        {
            await ActivateTabAsync(suggestion.TabId, closeLiftedPanel: true);
            return;
        }

        await NavigateOrOpenAsync(suggestion.UrlOrAction);
    }

    private async void OnOmniBarRawInputCommitted(string raw)
    {
        await NavigateOrOpenAsync(raw);
    }

    private void FocusAddressBar()
    {
        if (_settingsDialogOpen) return;
        _motion.SetEditing(true);
        AddressBar.Open(FindActiveTab(_currentViewModel)?.Url);
        ScheduleNonClientRegionUpdate();
    }

    private async void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (_backHoldConsumed)
        {
            _backHoldConsumed = false;
            return;
        }

        if (PlatformServices is not null && FindActiveTab(_currentViewModel)?.CanGoBack == true)
        {
            await PlatformServices.WebViewHost.GoBackAsync();
        }
    }

    private async void OnBackButtonRightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        e.Handled = true;
        var show = !_backHoldConsumed || e.PointerDeviceType == PointerDeviceType.Mouse;
        _backHoldConsumed = false;
        if (show) await ShowBackHistoryMenu();
    }

    private async void OnBackButtonHolding(object sender, HoldingRoutedEventArgs e)
    {
        if (e.HoldingState != HoldingState.Started) return;
        e.Handled = true;
        _backHoldConsumed = true;
        await ShowBackHistoryMenu();
    }

    private async void OnForwardClick(object sender, RoutedEventArgs e)
    {
        if (PlatformServices is not null && FindActiveTab(_currentViewModel)?.CanGoForward == true)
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

    private void OnExposedPageScrimPressed(object sender, PointerRoutedEventArgs e)
    {
        if (_motion.IsLiftedPanelOpen)
        {
            _motion.SetPanelOpen(false);
            e.Handled = true;
        }
    }

    private void OnPanelGrabHandleTapped(object sender, TappedRoutedEventArgs e)
    {
        if (_motion.IsLiftedPanelOpen)
        {
            _motion.SetPanelOpen(false);
            e.Handled = true;
        }
    }

    private void OnEdgeGripTapped(object sender, TappedRoutedEventArgs e)
    {
        _motion.ToggleOrDockSidebar();
        e.Handled = true;
    }

    private void OnEdgeGripPointerEntered(object sender, PointerRoutedEventArgs e)
    {
        _gripHovered = true;
        ProtectedCursor = _resizeCursor;
        SidebarEdgeGripPill.Height = 52;
        SidebarEdgeGripPill.Opacity = 0.75;
    }

    private void OnEdgeGripPointerExited(object sender, PointerRoutedEventArgs e)
    {
        _gripHovered = false;
        ProtectedCursor = null;
        SidebarEdgeGripPill.Height = 40;
        SidebarEdgeGripPill.Opacity = _motion.LastFrame.WebViewportBounds.X < 12 ? 0.28 : 0;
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

    private async void OnInstallPwaClick(object sender, RoutedEventArgs e)
    {
        if (_installingPwa || _settingsDialogOpen) return;
        _installingPwa = true;
        try
        {
            AddressBar.Close();
            PwaHintBanner.Visibility = Visibility.Collapsed;
            var services = PlatformServices ?? throw new InvalidOperationException(
                WedgedStrings.Pick("Web App 服务不可用。", "Web App services are unavailable."));
            var tab = FindActiveTab(_currentViewModel);
            ShowPwaStatus(InfoBarSeverity.Informational, WedgedStrings.Pick("正在读取应用信息…", "Reading app details…"));
            var candidate = _detectedPwaManifest ?? await services.WebViewHost.BuildInstallCandidateForActivePageAsync();
            if (!IsLoaded) return;
            if (tab?.Id != _currentViewModel.ActiveTabId)
                throw new InvalidOperationException(WedgedStrings.Pick("页面已变更，请重新安装。", "The page changed. Try installing again."));
            if (candidate is null && FindActiveTab(_currentViewModel) is { } current)
                candidate = Services.WebView2HostService.PageCandidate(current.Url, current.Title, current.FaviconUrl);
            if (candidate is null)
                throw new InvalidOperationException(WedgedStrings.Pick("请在 HTTP 或 HTTPS 网页上安装。", "Open an HTTP or HTTPS page to install an app."));

            PwaStatusBanner.IsOpen = false;
            candidate = await ConfirmPwaInstallAsync(candidate);
            if (candidate is null) return;

            ShowPwaStatus(InfoBarSeverity.Informational, WedgedStrings.Pick("正在安装…", "Installing…"));
            var installed = await services.Pwa.InstallPwaAsync(candidate);
            ShowPwaStatus(InfoBarSeverity.Success,
                WedgedStrings.Pick($"已安装“{installed.Name}”", $"Installed “{installed.Name}”"),
                WedgedStrings.Pick("已添加到开始菜单和桌面。", "Added to Start and the desktop."), installed);
        }
        catch (Exception ex)
        {
            ShowPwaStatus(InfoBarSeverity.Error, WedgedStrings.Pick("安装失败", "Installation failed"), ex.Message);
        }
        finally { _installingPwa = false; }
    }

    private async Task<PwaManifestCandidate?> ConfirmPwaInstallAsync(PwaManifestCandidate candidate)
    {
        var name = new TextBox { Header = WedgedStrings.Pick("应用名称", "App name"), Text = candidate.Name };
        var origin = new TextBlock
        {
            Text = new Uri(candidate.StartUrl).Authority,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap
        };
        ToolTipService.SetToolTip(origin, candidate.StartUrl);
        var header = new Grid
        {
            ColumnSpacing = 12,
            ColumnDefinitions = { new() { Width = GridLength.Auto }, new() }
        };
        var details = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        details.Children.Add(origin);
        details.Children.Add(new TextBlock
        {
            Text = WedgedStrings.Pick("将在开始菜单和桌面创建快捷方式，应用将在独立无框窗口中打开。",
                "Shortcuts will be added to Start and your desktop. The app opens in its own frameless window."),
            TextWrapping = TextWrapping.Wrap,
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"]
        });
        Grid.SetColumn(details, 1);
        header.Children.Add(await CreatePwaBadgeAsync(candidate));
        header.Children.Add(details);
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot,
            Title = WedgedStrings.InstallAsWebApp,
            Content = new StackPanel { Spacing = 16, Children = { header, name } },
            PrimaryButtonText = WedgedStrings.Pick("安装", "Install"),
            CloseButtonText = WedgedStrings.Pick("取消", "Cancel"),
            DefaultButton = ContentDialogButton.Primary,
            IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(name.Text)
        };
        name.TextChanged += (_, _) => dialog.IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(name.Text);
        dialog.Opened += (_, _) =>
        {
            name.Focus(FocusState.Programmatic);
            name.SelectAll();
        };
        _settingsDialogOpen = true;
        try
        {
            UpdateNonClientDragRegions();
            return await dialog.ShowAsync() == ContentDialogResult.Primary
                ? candidate with { Name = name.Text.Trim() } : null;
        }
        finally
        {
            _settingsDialogOpen = false;
            ScheduleNonClientRegionUpdate();
        }
    }

    private static async Task<Border> CreatePwaBadgeAsync(PwaManifestCandidate candidate)
    {
        var badge = new Border { Width = 44, Height = 44, CornerRadius = new CornerRadius(10) };
        if (candidate.IconPngBytes is { Length: > 0 } bytes)
        {
            try
            {
                using var stream = new InMemoryRandomAccessStream();
                await stream.WriteAsync(bytes.AsBuffer());
                stream.Seek(0);
                var bitmap = new BitmapImage();
                await bitmap.SetSourceAsync(stream);
                badge.Background = new ImageBrush { ImageSource = bitmap, Stretch = Stretch.Uniform };
                return badge;
            }
            catch (Exception ex) { System.Diagnostics.Debug.WriteLine(ex); }
        }
        var hex = candidate.ThemeColor;
        if (hex is { Length: 4 } && hex[0] == '#') hex = $"#{hex[1]}{hex[1]}{hex[2]}{hex[2]}{hex[3]}{hex[3]}";
        var color = WedgedUiHelpers.ParseHexColor(hex, Color.FromArgb(255, 45, 106, 226));
        var light = color.R * 299 + color.G * 587 + color.B * 114 >= 150000;
        badge.Background = new SolidColorBrush(color);
        badge.Child = new TextBlock
        {
            Text = StringInfo.GetNextTextElement(candidate.Name).ToUpperInvariant(),
            FontSize = 20,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            Foreground = new SolidColorBrush(light ? Microsoft.UI.Colors.Black : Microsoft.UI.Colors.White),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center
        };
        return badge;
    }

    private void ShowPwaStatus(InfoBarSeverity severity, string title, string message = "", PwaAppInfo? app = null)
    {
        PausePwaDismissal();
        PwaStatusBanner.Severity = severity;
        PwaStatusBanner.Title = title;
        PwaStatusBanner.Message = message;
        PwaStatusBanner.IsClosable = severity != InfoBarSeverity.Informational;
        PwaStatusBanner.IconSource = app is null ? null : new FontIconSource
        {
            Glyph = "\uE73E",
            Foreground = WedgedUiHelpers.TryGetThemeBrush("SystemFillColorSuccessBrush", Microsoft.UI.Colors.SeaGreen)
        };
        _installedPwa = app;
        PwaOpenButton.Visibility = app is null ? Visibility.Collapsed : Visibility.Visible;
        PwaStatusBanner.IsOpen = true;
        if (app is not null) _ = DismissPwaStatusLaterAsync();
    }

    private void PausePwaDismissal()
    {
        _pwaStatusVersion++;
        PwaStatusBanner.Opacity = 1;
    }

    private async Task DismissPwaStatusLaterAsync()
    {
        if (_pwaStatusHovered || _pwaStatusFocused || !PwaStatusBanner.IsOpen || _installedPwa is null) return;
        var version = ++_pwaStatusVersion;
        await Task.Delay(TimeSpan.FromSeconds(6));
        if (version != _pwaStatusVersion || !PwaStatusBanner.IsOpen) return;
        PwaStatusBanner.Opacity = 0;
        await Task.Delay(180);
        if (version == _pwaStatusVersion) PwaStatusBanner.IsOpen = false;
    }

    private async void OnOpenPwaClick(object sender, RoutedEventArgs e)
    {
        try
        {
            if (_installedPwa is not { } app || PlatformServices is not { } services)
                throw new InvalidOperationException(WedgedStrings.Pick("Web App 不可用。", "Web App unavailable."));
            await services.Pwa.LaunchPwaWindowAsync(app);
            PwaStatusBanner.IsOpen = false;
        }
        catch (Exception ex)
        {
            ShowPwaStatus(InfoBarSeverity.Error, WedgedStrings.Pick("无法打开应用", "Couldn’t open app"), ex.Message);
        }
    }

    private void OnDismissPwaBannerClick(object sender, RoutedEventArgs e)
    {
        PwaHintBanner.Visibility = Visibility.Collapsed;
    }

    private async Task OpenSettingsDialogAsync()
    {
        if (_installingPwa || _settingsDialogOpen || XamlRoot is null) return;

        AddressBar.Close();
        _settingsDialogOpen = true;
        try
        {
            UpdateNonClientDragRegions();
            var dialog = new SettingsDialog(CoreService, PlatformServices)
            {
                XamlRoot = XamlRoot,
            };
            dialog.AddressPreferencesChanged += RefreshAddressBarPreferences;
            await dialog.ShowAsync();
        }
        finally
        {
            _settingsDialogOpen = false;
            RefreshAddressBarPreferences();
            ScheduleNonClientRegionUpdate();
        }
    }

    private void RefreshAddressBarPreferences()
    {
        var settings = CoreService.GetSettings();
        (_addressStyle, _addressPosition) = AddressBarSettings.ReadFrom(settings);
        _motion.SetSidebarCollapsible(settings.FirstOrDefault(s => s.Key == "ux.sidebarCollapsible")?.BoolValue ?? true);
        _motion.SetPreferences(_addressStyle, _addressPosition);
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

    private async void OnBrowserAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        args.Handled = true;
        await HandleBrowserShortcutAsync(sender.Key);
    }

    private async void OnWebViewAccelerator(VirtualKey key, bool ctrl, bool shift, bool alt)
    {
        if (_settingsDialogOpen) return;
        switch (key)
        {
            case VirtualKey.N when ctrl && !alt:
                App.LaunchBrowserWindow(isPrivate: shift);
                break;
            case (VirtualKey)188 when ctrl && !shift && !alt:
                await OpenSettingsDialogAsync();
                break;
            case VirtualKey.Left when alt && !ctrl && !shift:
                OnBackClick(this, new RoutedEventArgs());
                break;
            case VirtualKey.Right when alt && !ctrl && !shift:
                OnForwardClick(this, new RoutedEventArgs());
                break;
            case VirtualKey.R when ctrl && !shift && !alt:
            case VirtualKey.F5 when !ctrl && !shift && !alt:
                if (PlatformServices?.WebViewHost is { } host) await host.ReloadAsync();
                break;
            default:
                await HandleBrowserShortcutAsync(key);
                break;
        }
    }

    private async Task HandleBrowserShortcutAsync(VirtualKey key)
    {
        if (_settingsDialogOpen) return;
        switch (key)
        {
            case VirtualKey.L:
                FocusAddressBar();
                break;
            case VirtualKey.T:
                await OpenBlankTabAsync();
                break;
            case VirtualKey.P:
                if (_currentViewModel.ActiveTabId is { } pinId) CoreService.TogglePinTab(pinId);
                break;
            case VirtualKey.W:
                if (_currentViewModel.ActiveTabId is { } closeId) await CloseTabByIdAsync(closeId);
                break;
            case VirtualKey.S:
                _motion.TogglePanel();
                break;
            case VirtualKey.F:
                AddressBar.Close();
                FindBar.Open();
                break;
            case VirtualKey.H:
                ShowHistoryFlyoutAt(MoreButton);
                break;
            case VirtualKey.J:
                if (PlatformServices is not null) PlatformServices.WebViewHost.OpenDownloadsUi();
                else OpenUserDownloadsFolderFallback();
                break;
            case VirtualKey.F12:
                await ToggleDevToolsAsync();
                break;
        }
    }

    private void OnNewWindowAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        App.LaunchBrowserWindow(isPrivate: false);
        args.Handled = true;
    }

    private void OnPrivateWindowAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        App.LaunchBrowserWindow(isPrivate: true);
        args.Handled = true;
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
        if (FindBar.IsOpen)
        {
            FindBar.Close();
            args.Handled = true;
        }
        else if (AddressBar.IsOpen)
        {
            AddressBar.Close();
            args.Handled = true;
        }
        else if (_motion.IsLiftedPanelOpen)
        {
            _motion.SetPanelOpen(false);
            args.Handled = true;
        }
    }
}
