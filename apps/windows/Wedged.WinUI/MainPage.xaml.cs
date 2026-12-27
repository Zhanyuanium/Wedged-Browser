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
using Windows.System;

namespace Wedged.WinUI;

/// <summary>
/// Unified Wide (&gt;= 760dip Zen/Arc Sidebar) / Narrow (&lt; 760dip Floating Glass Capsule)
/// responsive browser shell for Wedged with zero-teardown WebView persistence and 120Hz spring motion.
/// </summary>
public sealed partial class MainPage : Page
{
    private const double ResponsiveBreakpointDip = 760.0;
    private const double SidebarWidthDip = 264.0;

    private readonly ResponsiveMotionController _motion = new();
    private HardwareRoundedClipHandle? _viewportClip;
    private HardwareRoundedClipHandle? _capsuleClip;

    private Window? _hostWindow;
    private BrowserViewModel _currentViewModel;
    private bool _isNarrowMode;
    private bool _isSidebarCollapsed;
    private bool _isDevToolsOpen;
    private bool _isDevToolsDockedBottom;
    private double _devToolsPaneSize = 360.0;
    private bool _platformInitialized;

    private double _lastPreviewScrollOffset;
    private string? _pendingLocalHtmlPath;
    private PwaManifestCandidate? _detectedPwaManifest;
    private bool _settingsDialogOpen;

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

        OmniBarOverlayControl.SetQueryProvider(q => CoreService.QueryOmniBar(q, 10));
        OmniBarOverlayControl.SuggestionCommitted += OnOmniBarSuggestionCommitted;
        OmniBarOverlayControl.RawInputCommitted += OnOmniBarRawInputCommitted;

        NarrowTabDrawer.CloseRequested += () => _motion.SetDrawerOpen(false);

        _motion.TabScrubCommitted += OnTabScrubCommitted;
        _motion.TabScrubPreviewChanged += OnTabScrubPreviewChanged;
        _motion.DrawerOpenStateChanged += OnDrawerOpenStateChanged;
        _motion.SpaceSwipeCommitted += OnSpaceSwipeCommitted;

        Loaded += OnPageLoaded;
        Unloaded += OnPageUnloaded;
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

        // Hardware DWM rounded clips for viewport and floating bottom glass capsule
        _viewportClip?.Dispose();
        _viewportClip = ResponsiveMotionController.ApplyHardwareRoundedClip(ViewportFrameBorder, 10f);
        _capsuleClip?.Dispose();
        _capsuleClip = ResponsiveMotionController.ApplyHardwareRoundedClip(FloatingCapsule, 26f);

        // Attach 120Hz interactive spring motion engine
        _motion.AttachNarrowCapsuleAndDrawer(
            FloatingCapsule,
            ScrubFeedbackPill,
            NarrowTabDrawer,
            NarrowTabDrawer.HandleRegion,
            DrawerScrim);

        // Attach identical horizontal Space swipe physics to BOTH Wide Sidebar & Narrow Drawer
        _motion.AttachSpaceSwipeSurface(WideWorkspaceView.SwipeGestureRegion, WideWorkspaceView.SwipeAnimatedContent);
        _motion.AttachSpaceSwipeSurface(
            NarrowTabDrawer.IsomorphicWorkspaceView.SwipeGestureRegion,
            NarrowTabDrawer.IsomorphicWorkspaceView.SwipeAnimatedContent);

        CoreService.StateChanged += OnCoreStateChanged;

        ApplyResponsiveLayout(ActualWidth, ActualHeight);
        RenderViewModel(CoreService.GetViewModel());

        await InitializePlatformServicesIfPresentAsync();
    }

    private void OnPageUnloaded(object sender, RoutedEventArgs e)
    {
        CoreService.StateChanged -= OnCoreStateChanged;

        if (PlatformServices is not null)
        {
            PlatformServices.WebViewHost.ActiveViewportScrollChanged -= OnActiveViewportScrollChanged;
            PlatformServices.WebViewHost.LocalResourcePermissionSuggested -= OnLocalResourcePermissionSuggested;
            PlatformServices.WebViewHost.NewTabRequested -= OnWebViewNewTabRequested;
            PlatformServices.WebViewHost.PwaManifestDetected -= OnPwaManifestDetected;
            PlatformServices.DevTools.OpenStateChanged -= OnDevToolsServiceOpenStateChanged;
        }

        _viewportClip?.Dispose();
        _viewportClip = null;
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

            // Mount PersistentViewportHost ONCE inside ViewportHostSlot (zero teardown across breakpoints)
            var persistentHost = webViewHost.PersistentViewportHost;
            if (!ViewportHostSlot.Children.Contains(persistentHost))
            {
                ViewportHostSlot.Children.Add(persistentHost);
            }
            PreviewCanvasScroll.Visibility = Visibility.Collapsed;
            webViewHost.SetViewportCornerRadius(_isNarrowMode ? 0f : 10f);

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
            // Keep preview canvas visible if WebView2 initialization fails in an isolated test environment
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

    private void ApplyResponsiveLayout(double width, double height)
    {
        if (width <= 0)
        {
            return;
        }

        var nextNarrow = width < ResponsiveBreakpointDip;
        _isNarrowMode = nextNarrow;

        // Drawer height adapts cleanly to viewport height
        var drawerHeight = Math.Clamp(height * 0.72, 320.0, 620.0);
        NarrowTabDrawer.Height = drawerHeight;
        _motion.UpdateDrawerBounds(drawerHeight);

        if (_isNarrowMode)
        {
            // Narrow Mode (< 760dip): Hide left sidebar; expand SAME ViewportHostSlot edge-to-edge
            SidebarColumn.Width = new GridLength(0);
            WideSidebarHost.Visibility = Visibility.Collapsed;
            CollapsedSidebarFloatingBar.Visibility = Visibility.Collapsed;

            ViewportFrameBorder.Margin = new Thickness(0);
            ViewportFrameBorder.CornerRadius = new CornerRadius(0);
            ViewportFrameBorder.BorderThickness = new Thickness(0);
            _viewportClip?.UpdateCornerRadius(0f);
            PlatformServices?.WebViewHost.SetViewportCornerRadius(0f);

            FloatingCapsule.Visibility = Visibility.Visible;
            ScrubFeedbackPill.Visibility = Visibility.Visible;
            NarrowTabDrawer.Visibility = Visibility.Visible;
        }
        else
        {
            // Wide Mode (>= 760dip): Zen/Arc left sidebar + framed pure web viewport
            if (_motion.IsDrawerOpen)
            {
                _motion.SetDrawerOpen(false);
            }

            FloatingCapsule.Visibility = Visibility.Collapsed;
            ScrubFeedbackPill.Visibility = Visibility.Collapsed;
            NarrowTabDrawer.Visibility = Visibility.Collapsed;
            DrawerScrim.IsHitTestVisible = false;

            if (_isSidebarCollapsed)
            {
                SidebarColumn.Width = new GridLength(0);
                WideSidebarHost.Visibility = Visibility.Collapsed;
                CollapsedSidebarFloatingBar.Visibility = Visibility.Visible;
                ViewportFrameBorder.Margin = new Thickness(10, 4, 10, 10);
            }
            else
            {
                SidebarColumn.Width = new GridLength(SidebarWidthDip);
                WideSidebarHost.Visibility = Visibility.Visible;
                CollapsedSidebarFloatingBar.Visibility = Visibility.Collapsed;
                ViewportFrameBorder.Margin = new Thickness(0, 4, 10, 10);
            }

            ViewportFrameBorder.CornerRadius = new CornerRadius(10);
            ViewportFrameBorder.BorderThickness = new Thickness(1);
            _viewportClip?.UpdateCornerRadius(10f);
            PlatformServices?.WebViewHost.SetViewportCornerRadius(10f);
        }

        SyncAutomationIdsForLayout();
        ApplyDevToolsLayout();
    }

    private void SyncAutomationIdsForLayout()
    {
        // Guarantee deterministic AutomationIds point to the currently visible interactive control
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
        _currentViewModel = vm;

        // Bind BOTH Wide Sidebar and Narrow Drawer from the exact same immutable ViewModel
        WideWorkspaceView.BindViewModel(vm);
        NarrowTabDrawer.IsomorphicWorkspaceView.BindViewModel(vm);

        var activeSpace = vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();
        var activeTab = FindActiveTab(vm);

        var hostLabel = WedgedUiHelpers.ExtractDisplayHost(activeTab?.Url);
        WideOmniBarText.Text = hostLabel;
        CapsuleDomainText.Text = hostLabel;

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
    private async void OnTabScrubCommitted(int delta)
    {
        var tabs = GetOrderedTabsInActiveSpace(_currentViewModel);
        if (tabs.Count < 2)
        {
            return;
        }

        var currentIdx = tabs.FindIndex(t => t.Id == _currentViewModel.ActiveTabId);
        if (currentIdx < 0)
        {
            currentIdx = 0;
        }

        var nextIdx = Math.Clamp(currentIdx + delta, 0, tabs.Count - 1);
        if (nextIdx == currentIdx)
        {
            return;
        }

        var target = tabs[nextIdx];
        var vm = CoreService.ActivateTab(target.Id);
        await SyncActiveTabToWebViewAsync(vm);
    }

    private void OnTabScrubPreviewChanged(float normalizedProgress)
    {
        if (Math.Abs(normalizedProgress) < 0.08f)
        {
            return;
        }

        var tabs = GetOrderedTabsInActiveSpace(_currentViewModel);
        if (tabs.Count < 2)
        {
            ScrubFeedbackText.Text = "Single Tab";
            return;
        }

        var currentIdx = tabs.FindIndex(t => t.Id == _currentViewModel.ActiveTabId);
        if (currentIdx < 0)
        {
            currentIdx = 0;
        }

        var targetIdx = normalizedProgress < 0 ? currentIdx + 1 : currentIdx - 1;
        if (targetIdx < 0 || targetIdx >= tabs.Count)
        {
            ScrubFeedbackText.Text = normalizedProgress < 0 ? "End of Space" : "First Tab";
        }
        else
        {
            var arrow = normalizedProgress < 0 ? "→ " : "← ";
            ScrubFeedbackText.Text = $"{arrow}{tabs[targetIdx].Title}";
        }
    }

    private void OnDrawerOpenStateChanged(bool isOpen)
    {
        DrawerScrim.IsHitTestVisible = isOpen;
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
            DevToolsPaneBorder.Margin = _isNarrowMode
                ? new Thickness(0, 0, 0, 72)
                : new Thickness(0, 0, 10, 10);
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
            DevToolsPaneBorder.Margin = new Thickness(0, 4, 10, 10);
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
        var activeTab = FindActiveTab(_currentViewModel);
        OmniBarOverlayControl.Open(activeTab?.Url);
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

        // Graceful fallback in preview mode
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
        }
    }

    private async void OnPageKeyDown(object sender, KeyRoutedEventArgs e)
    {
        // Ctrl+, (VirtualKey 188 / OEM Comma) opens Settings Dialog
        var ctrlState = Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
        var ctrlDown = (ctrlState & global::Windows.UI.Core.CoreVirtualKeyStates.Down) != 0;
        if (ctrlDown && (int)e.Key == 188)
        {
            e.Handled = true;
            await OpenSettingsDialogAsync();
        }
    }

    private void OnFocusOmniBarAccelerator(KeyboardAccelerator sender, KeyboardAcceleratorInvokedEventArgs args)
    {
        var activeTab = FindActiveTab(_currentViewModel);
        OmniBarOverlayControl.Open(activeTab?.Url);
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
