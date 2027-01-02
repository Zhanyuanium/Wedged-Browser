using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Controls;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

/// <summary>
/// Unified 120Hz One-Panel spring choreography &amp; gesture engine for 07 — Interaction &amp; Visual Design Standard.
/// Drives a single panel across wide and narrow widths, continuous horizontal/vertical toolbar transformation
/// (350/325 hysteresis, zero cross-fade), in-slot squashing tab swipe, synchronized Space switcher &amp; list paging,
/// in-place address bar editing, and webpage scroll minimization.
/// </summary>
public sealed class ResponsiveMotionController : IDisposable
{
    private const float DefaultSidebarWidthDip = 276f;
    private const float MinSidebarWidthDip = 200f;
    private const float MaxSidebarWidthDip = 460f;
    private const float CollapseThresholdDip = 130f;
    private const float ScrollShrinkFullDistanceDip = 80f;
    private const float ScrollExpandFullDistanceDip = 64f;
    private static readonly TimeSpan ScrollSettleIdleDelay = TimeSpan.FromMilliseconds(140);

    private readonly PointerEventHandler _addressWheelHandler;
    private readonly PointerEventHandler _listWheelHandler;
    private FrameworkElement? _stageRoot;
    private Border? _panelBorder;
    private Visual? _panelVisual;
    private FrameworkElement? _verticalColumnTint;
    private Visual? _verticalColumnVisual;
    private FrameworkElement? _panelGrabHandle;
    private FrameworkElement? _pageDimScrim;
    private Visual? _pageDimVisual;
    private FrameworkElement? _sidebarEdgeGrip;

    private Button? _backButton;
    private Visual? _backVisual;
    private Button? _forwardButton;
    private Visual? _forwardVisual;
    private Button? _moreButton;
    private Visual? _moreVisual;
    private SpaceSwitcherStrip? _horizontalStrip;
    private Visual? _horizontalStripVisual;
    private SpaceSwitcherStrip? _verticalStrip;
    private Visual? _verticalStripVisual;

    private WorkspaceTabTreeView? _workspaceView;
    private UnifiedAddressBar? _addressBar;
    private ParallaxViewportStage? _parallaxStage;
    private Action<OnePanelGeometryFrame>? _frameApplied;
    private Action<double, double, double, double>? _settledClearanceCallback;

    // 120Hz continuous state variables & springs
    private bool _isWide = true;
    private bool _widePanelCollapsed;
    private bool _sidebarCollapsible = true;
    private bool _stageMeasured;
    private bool _liftedPanelOpen;
    private float _panelPoseVal;
    private Spring _panelPoseSpring;
    private float _islandReveal;
    private bool _verticalToolbarTarget;
    private bool _canGoForwardTarget;
    private bool _editingTarget;

    private AddressBarStyle _style = AddressBarStyle.Independent;
    private AddressBarPosition _position = AddressBarPosition.Bottom;
    private ChromeInputMode _inputMode = ChromeInputMode.Pointer;

    private float _panelOpenVal = 1f;
    private float _liftedExpansion;
    private bool _highStop;
    private Spring _panelOpenSpring;

    private float _sidebarWidthVal = DefaultSidebarWidthDip;
    private Spring _sidebarWidthSpring;

    private float _verticalToolbarVal;
    private Spring _verticalToolbarSpring;

    private float _forwardVal;
    private Spring _forwardSpring;

    private float _editingVal;
    private Spring _editingSpring;

    private float _minimizedVal;
    private float _minimizedTarget;
    private Spring _minimizedSpring;
    private int _scrollDirection;
    private double _reverseScrollAccum;
    private DispatcherQueueTimer? _scrollSettleTimer;

    private float _rowHandoverDyVal;
    private Spring _rowHandoverDySpring;

    private float _tabProgressVal;
    private int _tabFlightTargetIndex = -1;
    private Spring _tabSpring;
    private bool _tabScrubActive;

    private float _spaceProgressVal;
    private int _spaceFlightTargetIndex = -1;
    private Spring _spaceSpring;
    private bool _spaceScrubActive;

    private float _keyboardHeightDip;
    private (double, double, double, double)? _lastSettledClearance;

    // Input channels
    private DragInput? _addressDrag;
    private TouchpadInput? _addressPad;
    private DragInput? _handleDrag;
    private DragInput? _listDrag;
    private TouchpadInput? _listPad;
    private DragInput? _edgeGripDrag;

    private enum ActiveGestureKind
    {
        None,
        AddressTabSwipe,
        AddressSpaceSwipe,
        AddressListScroll,
        PanelVerticalPull,
        ListSpaceSwipe,
        StripSpaceScrub,
        SidebarEdgeResize,
    }

    private ActiveGestureKind _gesture = ActiveGestureKind.None;
    private float _gestureStartValue;
    private int _gestureBaseIndex;
    private WheelAccumulator _addressWheel;
    private WheelAccumulator _listWheel;
    private int _tabFlightVersion;
    private bool _edgeGripMoved;

    private bool _renderingHooked;
    private bool _disposed;

    public ResponsiveMotionController()
    {
        _addressWheelHandler = OnAddressWheel;
        _listWheelHandler = OnListWheel;
    }

    public event Action<int>? TabScrubPreparingNeighbor;
    public event Func<int, bool>? TabSwipeCommittedToIndex;
    public event Action? NewTabSwipeCommitted;
    public event Action<int>? SpaceIndexCommitted;
    public event Action? MotionSettled;

    public bool IsWideMode => _isWide;
    public bool CanTogglePanel => !_isWide || _sidebarCollapsible;
    public bool IsSidebarDockedOpen => _isWide && !_widePanelCollapsed && !_liftedPanelOpen;
    public bool IsLiftedPose => _panelPoseVal > 0.5f && !IsSidebarDockedOpen;
    public bool IsLiftedPanelOpen => _liftedPanelOpen;
    public bool IsPanelOpen => IsSidebarDockedOpen || _liftedPanelOpen;
    public bool IsVerticalToolbar => LastFrame.VerticalStripOpacity > 0.5f;
    public float PanelOpenProgress => _panelOpenVal;
    public float SidebarWidthDip => _sidebarWidthVal;
    public OnePanelGeometryFrame LastFrame { get; set; }

    /// <summary>
    /// Applies a DWM hardware-accelerated rounded rectangle clip bound directly to the visual's live Size.
    /// </summary>
    public static HardwareRoundedClipHandle ApplyHardwareRoundedClip(UIElement element, float cornerRadiusDip)
    {
        var visual = ElementCompositionPreview.GetElementVisual(element);
        var compositor = visual.Compositor;

        var geometry = compositor.CreateRoundedRectangleGeometry();
        geometry.CornerRadius = new Vector2(cornerRadiusDip, cornerRadiusDip);

        var sizeExpr = compositor.CreateExpressionAnimation("host.Size");
        sizeExpr.SetReferenceParameter("host", visual);
        geometry.StartAnimation("Size", sizeExpr);

        var clip = compositor.CreateGeometricClip(geometry);
        visual.Clip = clip;

        return new HardwareRoundedClipHandle(geometry, clip, visual);
    }

    public void AttachShell(
        FrameworkElement stageRoot,
        Border panelBorder,
        FrameworkElement verticalColumnTint,
        FrameworkElement panelGrabHandle,
        FrameworkElement pageDimScrim,
        FrameworkElement sidebarEdgeGrip,
        Button backButton,
        Button forwardButton,
        Button moreButton,
        SpaceSwitcherStrip horizontalStrip,
        SpaceSwitcherStrip verticalStrip,
        WorkspaceTabTreeView workspaceView,
        UnifiedAddressBar addressBar,
        ParallaxViewportStage parallaxStage,
        Action<OnePanelGeometryFrame> frameApplied,
        Action<double, double, double, double> settledClearanceCallback)
    {
        _stageRoot = stageRoot;
        _panelBorder = panelBorder;
        _verticalColumnTint = verticalColumnTint;
        _panelGrabHandle = panelGrabHandle;
        _pageDimScrim = pageDimScrim;
        _sidebarEdgeGrip = sidebarEdgeGrip;
        _backButton = backButton;
        _forwardButton = forwardButton;
        _moreButton = moreButton;
        _horizontalStrip = horizontalStrip;
        _verticalStrip = verticalStrip;
        _workspaceView = workspaceView;
        _addressBar = addressBar;
        _parallaxStage = parallaxStage;
        _frameApplied = frameApplied;
        _settledClearanceCallback = settledClearanceCallback;

        foreach (UIElement el in new UIElement[]
        {
            panelBorder, verticalColumnTint, pageDimScrim,
            backButton, forwardButton, moreButton,
            horizontalStrip, verticalStrip
        })
        {
            ElementCompositionPreview.SetIsTranslationEnabled(el, true);
        }

        _panelVisual = ElementCompositionPreview.GetElementVisual(panelBorder);
        _verticalColumnVisual = ElementCompositionPreview.GetElementVisual(verticalColumnTint);
        _pageDimVisual = ElementCompositionPreview.GetElementVisual(pageDimScrim);
        _backVisual = ElementCompositionPreview.GetElementVisual(backButton);
        _forwardVisual = ElementCompositionPreview.GetElementVisual(forwardButton);
        _moreVisual = ElementCompositionPreview.GetElementVisual(moreButton);
        _horizontalStripVisual = ElementCompositionPreview.GetElementVisual(horizontalStrip);
        _verticalStripVisual = ElementCompositionPreview.GetElementVisual(verticalStrip);

        _scrollSettleTimer?.Stop();
        _scrollSettleTimer = stageRoot.DispatcherQueue.CreateTimer();
        _scrollSettleTimer.Interval = ScrollSettleIdleDelay;
        _scrollSettleTimer.IsRepeating = false;
        _scrollSettleTimer.Tick += OnScrollSettleTimerTick;

        WireGestureChannels();
    }

    private void WireGestureChannels()
    {
        if (_stageRoot is null || _addressBar is null || _workspaceView is null || _panelBorder is null ||
            _panelGrabHandle is null || _sidebarEdgeGrip is null ||
            _horizontalStrip is null || _verticalStrip is null)
        {
            return;
        }

        // 1. Address Bar gestures (07 §5: horizontal = switch tab when closed, switch Space when open; vertical while undocked = open/close panel)
        _addressDrag = new DragInput(
            _stageRoot,
            [_addressBar.InputRegion],
            (_, dx, dy) =>
            {
                if (_addressBar.IsOpen || _addressPad?.Interacting == true) return DragAxis.None;
                if (IsLiftedPose && dy > dx * 1.15f) return DragAxis.Vertical;
                return dx > dy ? DragAxis.Horizontal : DragAxis.None;
            },
            OnAddressDragBegin,
            OnAddressDragMove,
            OnAddressDragSettle,
            () => !_addressBar.IsOpen && (_tabSpring.Active || _spaceSpring.Active),
            trackOnRoot: true);

        _addressPad = new TouchpadInput(
            _addressBar.InputRegion,
            vertical: true,
            canBegin: () => !_addressBar.IsOpen && _addressDrag?.IsDragging != true,
            interrupt: () => DragAxis.None,
            begin: OnAddressDragBegin,
            move: OnAddressDragMove,
            release: OnAddressDragSettle);

        _addressBar.InputRegion.AddHandler(UIElement.PointerWheelChangedEvent, _addressWheelHandler, true);

        // 2. Lifted panel free-edge grab handle (vertical drag to close)
        _handleDrag = new DragInput(
            _stageRoot,
            [_panelGrabHandle],
            (_, dx, dy) => IsLiftedPose && dy >= dx * 0.7f ? DragAxis.Vertical : DragAxis.None,
            _ => BeginPanelVerticalPull(),
            MovePanelVerticalPull,
            SettlePanelVerticalPull,
            () => false,
            trackOnRoot: true);

        // 3. Panel tab list horizontal swipe -> Space paging (1 Space per swipe, shared progress with SpaceSwitcherStrip!)
        _listDrag = new DragInput(
            _stageRoot,
            [_panelBorder, _verticalStrip, _moreButton!, _backButton!, _forwardButton!],
            (region, dx, dy) =>
            {
                if (region != _panelBorder && !IsSidebarDockedOpen) return DragAxis.None;
                if (_listPad?.Interacting == true) return DragAxis.None;
                if (IsLiftedPose && _panelOpenVal > 0.9f && dy > dx && _workspaceView.CanPullList)
                    return DragAxis.Vertical;
                return dx > 8f && dx > dy * 1.35f ? DragAxis.Horizontal : DragAxis.None;
            },
            axis =>
            {
                if (axis == DragAxis.Vertical) BeginPanelVerticalPull();
                else BeginListSpaceSwipe();
            },
            distance =>
            {
                if (_gesture == ActiveGestureKind.PanelVerticalPull) MovePanelVerticalPull(distance);
                else MoveListSpaceSwipe(distance);
            },
            velocity =>
            {
                if (_gesture == ActiveGestureKind.PanelVerticalPull) SettlePanelVerticalPull(velocity);
                else SettleListSpaceSwipe(velocity);
            },
            () => _spaceSpring.Active && _gesture != ActiveGestureKind.StripSpaceScrub,
            trackOnRoot: true);

        _listPad = new TouchpadInput(
            _panelBorder,
            vertical: false,
            canBegin: () => _listDrag?.IsDragging != true,
            interrupt: () => _spaceSpring.Active ? DragAxis.Horizontal : DragAxis.None,
            begin: _ => BeginListSpaceSwipe(),
            move: MoveListSpaceSwipe,
            release: SettleListSpaceSwipe);

        _panelBorder.AddHandler(UIElement.PointerWheelChangedEvent, _listWheelHandler, true);

        // 4. Both Horizontal & Vertical SpaceSwitcherStrips share the exact same continuous Space progress z
        foreach (var strip in new[] { _horizontalStrip, _verticalStrip })
        {
            strip.StripScrubMoved += OnStripScrubMoved;
            strip.StripScrubReleased += OnStripScrubReleased;
            strip.SpaceClicked += OnStripSpaceClicked;
            strip.SpaceWheelStepped += StepSpaceByDelta;
        }

        // 5. Wide sidebar right-edge resize & collapse/expand grip (continuous 200..460dip + 350/325 vertical toolbar hysteresis)
        _edgeGripDrag = new DragInput(
            _stageRoot,
            [_sidebarEdgeGrip],
            (_, dx, dy) => _isWide && dx >= dy * 0.6f ? DragAxis.Horizontal : DragAxis.None,
            _ => BeginEdgeResize(),
            MoveEdgeResize,
            SettleEdgeResize,
            () => false,
            trackOnRoot: true);
    }

    // =========================================================================
    // Public State Setters & Choreographed Transitions
    // =========================================================================
    public void UpdateStageSize(double width, double height)
    {
        if (width <= 1 || height <= 1) return;
        var nextWide = width >= OnePanelGeometry.WideBreakpoint;
        if (!_stageMeasured)
        {
            _stageMeasured = true;
            _isWide = nextWide;
            _panelOpenVal = nextWide ? 1 : 0;
            _panelPoseVal = nextWide ? 0 : 1;
        }
        else if (nextWide != _isWide)
        {
            _isWide = nextWide;
            CancelActiveTabScrub();
            if (!CanTogglePanel)
            {
                if (_gesture == ActiveGestureKind.PanelVerticalPull) _gesture = ActiveGestureKind.None;
                Dock();
            }
            else if (_liftedPanelOpen || _gesture == ActiveGestureKind.PanelVerticalPull)
            {
                // A real sheet survives the breakpoint, including a held pull.
                if (_isWide) _widePanelCollapsed = true;
            }
            else if (_isWide && !_widePanelCollapsed)
            {
                Dock();
            }
            else if (_panelPoseVal < 1)
            {
                // Finish the sidebar's horizontal exit before rearming the
                // hidden sheet. A resize never opens a sheet or its scrim.
                AnimatePanelOpen(0);
                UpdateVerticalToolbarTarget();
            }
        }
        EvaluateAndApplyFrame();
    }

    public void SetIslandReveal(float reveal)
    {
        _islandReveal = reveal;
        EvaluateAndApplyFrame();
    }

    public void SetPreferences(AddressBarStyle style, AddressBarPosition position)
    {
        if (_style == style && _position == position) return;
        _style = style;
        _position = position;
        _workspaceView?.SetAddressBarPreferences(style, position);
        _rowHandoverDyVal = 0f;
        _rowHandoverDySpring = default;
        EvaluateAndApplyFrame();
    }

    public void SetInputMode(ChromeInputMode mode)
    {
        if (_inputMode == mode) return;
        _inputMode = mode;
        _workspaceView?.SetInputMode(mode);
        EvaluateAndApplyFrame();
    }

    public void SetSidebarCollapsible(bool collapsible)
    {
        if (_sidebarCollapsible == collapsible) return;
        _sidebarCollapsible = collapsible;
        if (!collapsible)
        {
            _widePanelCollapsed = false;
            if (_isWide && _stageMeasured && (_liftedPanelOpen || _panelOpenVal < 1 || _panelOpenSpring.Active))
            {
                if (_gesture == ActiveGestureKind.PanelVerticalPull) _gesture = ActiveGestureKind.None;
                Dock();
            }
        }
        EvaluateAndApplyFrame();
    }

    public void SetCanGoForward(bool canGoForward)
    {
        if (_canGoForwardTarget == canGoForward) return;
        _canGoForwardTarget = canGoForward;
        var target = canGoForward ? 1f : 0f;
        var speed = _forwardSpring.Active ? _forwardSpring.Speed : 0f;
        _forwardSpring = new Spring(_forwardVal, target, speed);
        EnsureLoop();
    }

    public void SetKeyboardHeight(double heightDip)
    {
        var next = (float)Math.Max(0, heightDip);
        if (Math.Abs(_keyboardHeightDip - next) < 0.5f) return;
        _keyboardHeightDip = next;
        EvaluateAndApplyFrame();
    }

    public void SetEditing(bool editing)
    {
        if (_editingTarget == editing && (_editingSpring.Active || Math.Abs(_editingVal - (editing ? 1f : 0f)) < 0.001f))
        {
            EvaluateAndApplyFrame();
            return;
        }

        if (editing)
        {
            CancelActiveTabScrub();
            ResetScrollShrinkWithSpring();
        }

        _editingTarget = editing;
        var target = editing ? 1f : 0f;
        var speed = _editingSpring.Active ? _editingSpring.Speed : 0f;
        _editingSpring = new Spring(_editingVal, target, speed);
        EnsureLoop();
        EvaluateAndApplyFrame();
    }

    private void Dock()
    {
        _widePanelCollapsed = false;
        _liftedPanelOpen = false;
        if (_panelOpenVal <= 0.001f)
        {
            _panelPoseSpring = default;
            _panelPoseVal = 0;
        }
        else if (_panelPoseVal > 0)
        {
            // Geometry drives the fold from the landing spring itself.
            _panelPoseSpring = new Spring(_panelPoseVal, 0, _panelPoseSpring.Speed);
            _verticalToolbarTarget = OnePanelGeometry.ResolveVerticalToolbarTarget(_sidebarWidthVal, _verticalToolbarTarget);
            _verticalToolbarSpring = default;
            _verticalToolbarVal = _verticalToolbarTarget ? 1 : 0;
        }
        AnimatePanelOpen(1);
        UpdateVerticalToolbarTarget();
    }

    private void Lift()
    {
        _panelPoseSpring = default;
        _panelPoseVal = 1;
        _verticalToolbarSpring = default;
        _verticalToolbarTarget = false;
        _verticalToolbarVal = 0;
        if (_isWide) _widePanelCollapsed = true;
    }

    public void SetPanelOpen(bool open)
    {
        if (!open && !CanTogglePanel) return;
        CancelActiveTabScrub();
        if (_editingTarget) _addressBar?.Close();
        if (open) ResetScrollShrinkWithSpring();
        if (open && _isWide)
        {
            Dock();
            return;
        }
        if (open) Lift();
        if (!open && IsSidebarDockedOpen) _widePanelCollapsed = true;
        _liftedPanelOpen = open;
        AnimatePanelOpen(open ? 1 : 0);
        UpdateVerticalToolbarTarget();
    }

    public void TogglePanel() => SetPanelOpen(_isWide ? !IsSidebarDockedOpen : !_liftedPanelOpen);

    public void ToggleOrDockSidebar() => SetPanelOpen(!IsSidebarDockedOpen);

    /// <summary>
    /// Captures the active merged row's previous Y before a tab switch so the single address bar
    /// glides smoothly from the old active row to the new active row instead of jumping.
    /// </summary>
    public Rect? CaptureCurrentAddressBounds() =>
        _style == AddressBarStyle.Integrated && _panelOpenVal > 0.5f ? LastFrame.OpenBounds : null;

    public void NotifyActiveTabSwitched(Rect? previousMergedBounds, int activeSwipeIndex)
    {
        if (!_tabScrubActive)
        {
            _tabSpring = default;
            _tabProgressVal = activeSwipeIndex;
        }

        ResetScrollShrinkWithSpring();

        // A second switch may land at the same viewport edge while the previous spring is still moving.
        _rowHandoverDyVal = 0;
        _rowHandoverDySpring = default;
        if (!PagingMergedRows && previousMergedBounds is { Height: > 0 } prev &&
            _style == AddressBarStyle.Integrated &&
            _panelOpenVal > 0.5f &&
            TryResolveActiveMergedRowInStage(includeDy: false) is { Height: > 0 } next)
        {
            var deltaY = (float)(prev.Y - next.Y);
            if (MathF.Abs(deltaY) > 1f)
            {
                _rowHandoverDyVal = deltaY;
                _rowHandoverDySpring = new Spring(deltaY, 0f, 0f);
                EnsureLoop();
            }
        }

        EvaluateAndApplyFrame();
    }

    public void SyncActiveSpaceIndex(int activeSpaceIndex, bool animate)
    {
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        var clamped = Math.Clamp(activeSpaceIndex, 0, count - 1);
        if (_spaceScrubActive || (_spaceSpring.Active && _spaceFlightTargetIndex == clamped)) return;

        if (!animate || MathF.Abs(_spaceProgressVal - clamped) < 0.002f)
        {
            _spaceSpring = default;
            _spaceFlightTargetIndex = -1;
            ApplySpaceProgress(clamped);
        }
        else
        {
            _spaceFlightTargetIndex = clamped;
            var speed = _spaceSpring.Active ? _spaceSpring.Speed : 0f;
            _spaceSpring = new Spring(_spaceProgressVal, clamped, speed);
            EnsureLoop();
        }
    }

    // =========================================================================
    // Webpage Scroll Minimization (07 §2.3: 12dip deadzone + critically damped follower)
    // =========================================================================
    public void OnViewportScrolled(double deltaY, double scrollTopY)
    {
        if (_panelOpenVal > 0.05f || _editingVal > 0.05f || _gesture != ActiveGestureKind.None)
        {
            return;
        }

        if (scrollTopY <= 1.0 || deltaY == 0)
        {
            ResetScrollShrinkWithSpring();
            return;
        }

        var dir = Math.Sign(deltaY);
        if (_scrollDirection != 0 && dir != _scrollDirection)
        {
            _reverseScrollAccum += Math.Abs(deltaY);
            if (_reverseScrollAccum < 12.0) return;
            deltaY = dir * (_reverseScrollAccum - 12.0);
        }

        _reverseScrollAccum = 0;
        _scrollDirection = dir;
        var dist = dir > 0 ? ScrollShrinkFullDistanceDip : ScrollExpandFullDistanceDip;
        var nextTarget = Math.Clamp(_minimizedTarget + (float)(deltaY / dist), 0f, 1f);
        SetMinimizedTarget(nextTarget);
        if (nextTarget is > 0.001f and < 0.999f)
        {
            _scrollSettleTimer?.Start();
        }
        else
        {
            _scrollSettleTimer?.Stop();
        }
    }

    public void ResetScrollShrinkWithSpring()
    {
        _scrollSettleTimer?.Stop();
        _scrollDirection = 0;
        _reverseScrollAccum = 0;
        SetMinimizedTarget(0f);
    }

    private void OnScrollSettleTimerTick(DispatcherQueueTimer sender, object args)
    {
        if (_disposed || _panelOpenVal > 0.05f || _editingVal > 0.05f || _gesture != ActiveGestureKind.None)
        {
            return;
        }

        if (_minimizedTarget is > 0.001f and < 0.999f)
        {
            var snapToMinimized = _scrollDirection >= 0
                ? _minimizedTarget >= 0.22f
                : _minimizedTarget > 0.78f;
            SetMinimizedTarget(snapToMinimized ? 1f : 0f);
        }
    }

    /// <summary>
    /// 07 §5: Tapping the minimized address bar restores it first; returns true if it consumed the tap to restore.
    /// </summary>
    public bool TryRestoreFromMinimizedOnTap()
    {
        if (_minimizedVal > 0.45f && _panelOpenVal < 0.25f)
        {
            ResetScrollShrinkWithSpring();
            return true;
        }
        return false;
    }

    private void SetMinimizedTarget(float target)
    {
        if (MathF.Abs(target - _minimizedTarget) < 0.0005f && (_minimizedSpring.Active || MathF.Abs(target - _minimizedVal) < 0.0005f))
        {
            return;
        }

        if (_minimizedSpring.Active)
        {
            _minimizedVal = _minimizedSpring.Step(0.0005f);
        }

        _minimizedTarget = target;
        var limit = Spring.Omega * (target - _minimizedVal);
        var speed = Math.Clamp(_minimizedSpring.Speed, Math.Min(0f, limit), Math.Max(0f, limit));
        _minimizedSpring = new Spring(_minimizedVal, target, speed);
        EnsureLoop();
    }

    // =========================================================================
    // Address Bar Gestures (Tab Swipe when Closed / Space Swipe when Open / Vertical Panel Pull)
    // =========================================================================
    private void OnAddressDragBegin(DragAxis axis)
    {
        if (axis == DragAxis.Vertical)
        {
            if (IsLiftedPose) BeginPanelVerticalPull();
            else if (_style == AddressBarStyle.Integrated && _panelOpenVal > 0.85f)
            {
                _gesture = ActiveGestureKind.AddressListScroll;
                _gestureStartValue = 0;
            }
            else _addressPad?.Cancel();
            return;
        }

        if (_panelOpenVal > 0.5f)
        {
            BeginAddressSpaceSwipe();
        }
        else
        {
            BeginAddressTabSwipe();
        }
    }

    private void OnAddressDragMove(float distance)
    {
        switch (_gesture)
        {
            case ActiveGestureKind.AddressListScroll:
                // InteractionTracker reports cumulative offset since contact.
                _workspaceView?.ScrollActiveListBy(distance - _gestureStartValue);
                _gestureStartValue = distance;
                break;
            case ActiveGestureKind.PanelVerticalPull:
                MovePanelVerticalPull(distance);
                break;
            case ActiveGestureKind.AddressSpaceSwipe:
                MoveListSpaceSwipe(distance);
                break;
            case ActiveGestureKind.AddressTabSwipe:
                MoveAddressTabSwipe(distance);
                break;
        }
    }

    private void OnAddressDragSettle(float velocity)
    {
        switch (_gesture)
        {
            case ActiveGestureKind.AddressListScroll:
                _gesture = ActiveGestureKind.None;
                break;
            case ActiveGestureKind.PanelVerticalPull:
                SettlePanelVerticalPull(velocity);
                break;
            case ActiveGestureKind.AddressSpaceSwipe:
                SettleListSpaceSwipe(velocity);
                break;
            case ActiveGestureKind.AddressTabSwipe:
                SettleAddressTabSwipe(velocity);
                break;
        }
    }

    private void BeginAddressTabSwipe()
    {
        if (_addressBar is null) return;
        _tabFlightVersion++;
        if (!_tabScrubActive)
        {
            _tabProgressVal = _addressBar.ActiveIndex;
        }

        _tabSpring = default;
        _gesture = ActiveGestureKind.AddressTabSwipe;
        _tabScrubActive = true;
        _gestureStartValue = _tabProgressVal;
        _gestureBaseIndex = _addressBar.ActiveIndex;
        ResetScrollShrinkWithSpring();
        TabScrubPreparingNeighbor?.Invoke(_gestureBaseIndex);
    }

    private void MoveAddressTabSwipe(float distancePx)
    {
        if (_addressBar is null) return;
        var slotUnit = Math.Max(120f, (float)LastFrame.AddressBounds.Width + 8f);
        var maxIdx = Math.Max(0, _addressBar.SwipeCount - 1);

        // A committed pin disappears from the sequence. Rebase on the
        // destination's identity before applying this contact's displacement.
        var target = _tabFlightTargetIndex;
        if (target >= 0 && target < maxIdx &&
            (target - _addressBar.ActiveIndex) * -distancePx > 4f &&
            _addressBar.SwipeTabAt(target) is { } destination)
        {
            _tabFlightTargetIndex = -1;
            if (TabSwipeCommittedToIndex?.Invoke(target) == true)
            {
                var index = _addressBar.FindSwipeIndex(destination.Id);
                _gestureBaseIndex = index >= 0 ? index : _addressBar.ActiveIndex;
                _gestureStartValue += _gestureBaseIndex - target;
                maxIdx = Math.Max(0, _addressBar.SwipeCount - 1);
                TabScrubPreparingNeighbor?.Invoke(_gestureBaseIndex);
            }
        }

        // Dragging left (distancePx < 0) advances index towards next tab / New Tab
        var raw = _gestureStartValue - (distancePx / slotUnit);
        if (raw < 0f)
        {
            raw /= 1f + MathF.Abs(raw) * 3f;
        }
        else if (raw > maxIdx)
        {
            raw = maxIdx; // Hard stop at the + New Tab slot (07 §2.3)
        }

        _tabProgressVal = raw;
        _parallaxStage?.ApplyParallaxProgress(_addressBar.ActiveIndex - _tabProgressVal);
        EvaluateAndApplyFrame();
    }

    private void SettleAddressTabSwipe(float velocityPxPerSec)
    {
        _gesture = ActiveGestureKind.None;
        if (_addressBar is null) return;

        var slotUnit = Math.Max(120f, (float)LastFrame.AddressBounds.Width + 8f);
        var indexVelocity = -velocityPxPerSec / slotUnit;
        var projected = _tabProgressVal + indexVelocity * 0.16f;
        var maxIdx = Math.Max(0, _addressBar.SwipeCount - 1);
        var target = (int)MathF.Round(projected);
        target = Math.Clamp(target, Math.Max(0, _gestureBaseIndex - 1), Math.Min(maxIdx, _gestureBaseIndex + 1));

        _tabFlightTargetIndex = target;
        _tabSpring = new Spring(_tabProgressVal, target, indexVelocity);
        EnsureLoop();
    }

    private void CancelActiveTabScrub()
    {
        if (!_tabScrubActive && !_tabSpring.Active) return;
        _tabFlightVersion++;
        _tabScrubActive = false;
        _tabSpring = default;
        _tabFlightTargetIndex = -1;
        _tabProgressVal = _addressBar?.ActiveIndex ?? 0;
        _parallaxStage?.CancelImmediate();
    }

    // =========================================================================
    // Lifted Panel Vertical Pull (Open / Close 1:1)
    // =========================================================================
    private void BeginPanelVerticalPull()
    {
        CancelActiveTabScrub();
        Lift();
        _panelOpenSpring = default;
        _gesture = ActiveGestureKind.PanelVerticalPull;
        var (low, high) = LiftedStops();
        _gestureStartValue = _panelOpenVal * low + _liftedExpansion * (high - low);
        ResetScrollShrinkWithSpring();
        EvaluateAndApplyFrame();
    }

    private void MovePanelVerticalPull(float upwardDistancePx)
    {
        if (_gesture != ActiveGestureKind.PanelVerticalPull) return;
        var signed = _position == AddressBarPosition.Top ? -upwardDistancePx : upwardDistancePx;
        var (low, high) = LiftedStops();
        ApplyTravel((_gestureStartValue + signed) / low, high / low);
        EvaluateAndApplyFrame();
    }

    private (float Low, float High) LiftedStops() => OnePanelGeometry.LiftedStops(
        (float)_stageRoot!.ActualHeight, _position);

    // One continuous distance in units of the low height. Above the first
    // stop only the free edge moves. The toolbar and scrim are fully open.
    private void ApplyTravel(float travel, float high)
    {
        _panelOpenVal = Math.Clamp(travel, 0, 1);
        _liftedExpansion = high > 1 ? Math.Clamp((travel - 1) / (high - 1), 0, 1) : 0;
    }

    private void SettlePanelVerticalPull(float upwardVelocityPxPerSec)
    {
        if (_gesture != ActiveGestureKind.PanelVerticalPull) return;
        _gesture = ActiveGestureKind.None;
        var (low, high) = LiftedStops();
        var velocity = (_position == AddressBarPosition.Top ? -upwardVelocityPxPerSec : upwardVelocityPxPerSec) / low;
        var travel = _panelOpenVal + _liftedExpansion * (high / low - 1);
        var projected = travel + velocity * 0.15f;
        // A short opening flick stops low. A second pull or dragging past
        // the low stop can reach the far edge in the same contact.
        _highStop = high > low && (_liftedPanelOpen || travel > 1) && projected > (1 + high / low) / 2;
        _liftedPanelOpen = projected > (_liftedPanelOpen ? 0.45f : 0.52f);
        var target = _highStop ? high / low : _liftedPanelOpen ? 1 : 0;
        _panelOpenSpring = new Spring(travel, target, velocity);
        EnsureLoop();
    }

    // =========================================================================
    // Space Paging (Shared 1:1 Continuous Progress between Strip & List)
    // =========================================================================
    private void BeginAddressSpaceSwipe()
    {
        BeginListSpaceSwipe();
        _gesture = ActiveGestureKind.AddressSpaceSwipe;
    }

    private void BeginListSpaceSwipe()
    {
        CancelActiveTabScrub();
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        _spaceFlightTargetIndex = -1;
        _spaceSpring = default;
        _gesture = ActiveGestureKind.ListSpaceSwipe;
        _spaceScrubActive = true;
        _gestureStartValue = _spaceProgressVal;
        _gestureBaseIndex = Math.Clamp((int)MathF.Round(_spaceProgressVal), 0, count - 1);
    }

    private void MoveListSpaceSwipe(float distancePx)
    {
        var stride = Math.Max(160f, _workspaceView?.PagingStrideDip ?? 260f);
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        var maxIdx = count - 1;

        var raw = _gestureStartValue - (distancePx / stride);
        if (raw < 0f) raw *= 0.28f;
        else if (raw > maxIdx) raw = maxIdx + (raw - maxIdx) * 0.28f;

        ApplySpaceProgress(raw);
    }

    private void SettleListSpaceSwipe(float velocityPxPerSec)
    {
        _gesture = ActiveGestureKind.None;
        var stride = Math.Max(160f, _workspaceView?.PagingStrideDip ?? 260f);
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        var vel = -velocityPxPerSec / stride;
        var projected = _spaceProgressVal + vel * 0.16f;
        var target = (int)MathF.Round(projected);
        // 07 §4: A swipe on the list moves one Space at a time
        target = Math.Clamp(target, Math.Max(0, _gestureBaseIndex - 1), Math.Min(count - 1, _gestureBaseIndex + 1));

        _spaceScrubActive = false;
        StartSpaceFlight(target, vel);
    }

    private void OnStripScrubMoved(float continuousZ)
    {
        CancelActiveTabScrub();
        _spaceSpring = default;
        _gesture = ActiveGestureKind.StripSpaceScrub;
        _spaceScrubActive = true;
        ApplySpaceProgress(continuousZ);
    }

    private void OnStripScrubReleased(float projectedZ, float speedInSpacesPerSec)
    {
        _gesture = ActiveGestureKind.None;
        _spaceScrubActive = false;
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        // 07 §4: A drag on the strip may cross several Spaces
        var target = Math.Clamp((int)MathF.Round(projectedZ), 0, count - 1);
        StartSpaceFlight(target, speedInSpacesPerSec);
    }

    private void OnStripSpaceClicked(int index)
    {
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        var target = Math.Clamp(index, 0, count - 1);
        var same = target == (_workspaceView?.ActiveSpaceIndex ?? 0);
        StartSpaceFlight(target, _spaceSpring.Speed);
        if (IsLiftedPose && (same || !_liftedPanelOpen))
        {
            _liftedPanelOpen = !_liftedPanelOpen;
            ResetScrollShrinkWithSpring();
            AnimatePanelOpen(_liftedPanelOpen ? 1 : 0);
        }
    }

    private void StepSpaceByDelta(int step)
    {
        var count = Math.Max(1, _workspaceView?.SpaceCount ?? 1);
        if (count <= 1 || step == 0) return;
        var baseIdx = _spaceSpring.Active && _spaceFlightTargetIndex >= 0
            ? _spaceFlightTargetIndex
            : (_workspaceView?.ActiveSpaceIndex ?? 0);
        var target = Math.Clamp(baseIdx + step, 0, count - 1);
        if (target == baseIdx) return;

        StartSpaceFlight(target, _spaceSpring.Speed);
    }

    // Commit from the input event. Rendering only advances the resulting flight.
    private void StartSpaceFlight(int target, float velocity)
    {
        CancelActiveTabScrub();
        _spaceFlightTargetIndex = target;
        _spaceSpring = new Spring(_spaceProgressVal, target, velocity);
        EnsureLoop();
        if (target != _workspaceView?.ActiveSpaceIndex) SpaceIndexCommitted?.Invoke(target);
    }

    private void ApplySpaceProgress(float z)
    {
        // The strip's trailing + is a command, not an extra page.
        var last = Math.Max(0, (_workspaceView?.SpaceCount ?? 1) - 1);
        _spaceProgressVal = z = Math.Clamp(z, -0.35f, last + 0.35f);
        _workspaceView?.SetContinuousSpaceProgress(z);
        _horizontalStrip?.SetContinuousProgress(z);
        _verticalStrip?.SetContinuousProgress(z);
        if (_spaceScrubActive && PagingMergedRows != _pagingFaces)
            EvaluateAndApplyFrame();
    }

    // =========================================================================
    // Wide Sidebar Edge Resize & Collapse Grip (350 / 325 Hysteresis)
    // =========================================================================
    private void BeginEdgeResize()
    {
        _gesture = ActiveGestureKind.SidebarEdgeResize;
        _edgeGripMoved = false;
        _sidebarWidthSpring = default;
        _gestureStartValue = IsSidebarDockedOpen ? _sidebarWidthVal : 0f;
    }

    private void MoveEdgeResize(float dx)
    {
        _edgeGripMoved = true;
        var rawWidth = _gestureStartValue + dx;
        var shouldOpen = !_sidebarCollapsible || rawWidth > CollapseThresholdDip;
        if (_liftedPanelOpen && !shouldOpen) return;
        _sidebarWidthVal = Math.Clamp(rawWidth, MinSidebarWidthDip, MaxSidebarWidthDip);
        if (shouldOpen != IsSidebarDockedOpen) SetPanelOpen(shouldOpen);
        UpdateVerticalToolbarTarget(_sidebarWidthVal);
        EvaluateAndApplyFrame();
    }

    private void SettleEdgeResize(float velocity)
    {
        _gesture = ActiveGestureKind.None;
        if (!_edgeGripMoved || _liftedPanelOpen) return;

        if (_widePanelCollapsed)
        {
            _sidebarWidthSpring = new Spring(_sidebarWidthVal, DefaultSidebarWidthDip, 0f);
            UpdateVerticalToolbarTarget(DefaultSidebarWidthDip);
        }
        else
        {
            var clamped = Math.Clamp(_sidebarWidthVal, MinSidebarWidthDip, MaxSidebarWidthDip);
            _sidebarWidthSpring = new Spring(_sidebarWidthVal, clamped, 0f);
            UpdateVerticalToolbarTarget(clamped);
        }
        EnsureLoop();
    }

    private void UpdateVerticalToolbarTarget(float? widthOverride = null)
    {
        var width = widthOverride ?? _sidebarWidthVal;
        var nextVertical = IsSidebarDockedOpen &&
                           OnePanelGeometry.ResolveVerticalToolbarTarget(width, _verticalToolbarTarget);
        if (nextVertical == _verticalToolbarTarget &&
            (_verticalToolbarSpring.Active || MathF.Abs(_verticalToolbarVal - (nextVertical ? 1f : 0f)) < 0.001f))
        {
            return;
        }

        _verticalToolbarTarget = nextVertical;
        var target = nextVertical ? 1f : 0f;
        var speed = _verticalToolbarSpring.Active ? _verticalToolbarSpring.Speed : 0f;
        _verticalToolbarSpring = new Spring(_verticalToolbarVal, target, speed);
        EnsureLoop();
    }

    private void AnimatePanelOpen(float target)
    {
        var speed = _panelOpenSpring.Speed;
        var travel = _panelOpenVal;
        if (_liftedExpansion > 0 && _panelPoseVal == 1 && !_panelPoseSpring.Active)
        {
            var (low, high) = LiftedStops();
            travel += _liftedExpansion * (high / low - 1);
        }
        _highStop = false;
        _panelOpenSpring = new Spring(travel, target, speed);
        EnsureLoop();
    }

    // =========================================================================
    // Notched Mouse Wheel Handlers (Address Bar & Panel List)
    // =========================================================================
    private void OnAddressWheel(object sender, PointerRoutedEventArgs e)
    {
        if (_stageRoot is null || _addressBar is null || _addressBar.IsOpen ||
            _addressPad?.Interacting == true || _addressDrag?.IsDragging == true)
        {
            return;
        }

        var props = e.GetCurrentPoint(_stageRoot).Properties;
        if (!props.IsHorizontalMouseWheel)
        {
            if (_style == AddressBarStyle.Integrated && _panelOpenVal > 0.85f)
            {
                _workspaceView?.ScrollActiveListBy(-props.MouseWheelDelta * 0.45);
                e.Handled = true;
            }
            return;
        }
        e.Handled = true;
        var step = _addressWheel.Consume(props.MouseWheelDelta);
        if (step == 0) return;
        if (_panelOpenVal > 0.5f)
        {
            StepSpaceByDelta(step);
        }
        else
        {
            var maxIdx = Math.Max(0, _addressBar.SwipeCount - 1);
            var baseIdx = _tabScrubActive && _tabFlightTargetIndex >= 0 ? _tabFlightTargetIndex : _addressBar.ActiveIndex;
            var target = Math.Clamp(baseIdx + step, 0, maxIdx);
            if (target != baseIdx)
            {
                if (!_tabScrubActive) _tabProgressVal = _addressBar.ActiveIndex;
                _tabFlightVersion++;
                _tabScrubActive = true;
                TabScrubPreparingNeighbor?.Invoke(_addressBar.ActiveIndex);
                _tabFlightTargetIndex = target;
                _tabSpring = new Spring(_tabProgressVal, target, _tabSpring.Speed);
                EnsureLoop();
            }
        }
    }

    private void OnListWheel(object sender, PointerRoutedEventArgs e)
    {
        if (_stageRoot is null || _listPad?.Interacting == true || _listDrag?.IsDragging == true)
        {
            return;
        }

        var props = e.GetCurrentPoint(_stageRoot).Properties;
        if (!props.IsHorizontalMouseWheel) return;
        StepSpaceByDelta(_listWheel.Consume(props.MouseWheelDelta));
        e.Handled = true;
    }

    // =========================================================================
    // 120Hz Compositor Frame Evaluation & Placement
    // =========================================================================
    private void EnsureLoop()
    {
        if (!_renderingHooked && !_disposed)
        {
            _renderingHooked = true;
            CompositionTarget.Rendering += OnCompositionRendering;
        }
    }

    private void OnCompositionRendering(object? sender, object e)
    {
        var pagingOnly = _spaceSpring.Active &&
            !_panelOpenSpring.Active && !_panelPoseSpring.Active && !_sidebarWidthSpring.Active &&
            !_verticalToolbarSpring.Active && !_forwardSpring.Active && !_editingSpring.Active &&
            !_minimizedSpring.Active && !_rowHandoverDySpring.Active && !_tabSpring.Active;
        var active = false;

        if (_panelOpenSpring.Active)
        {
            var travel = _panelOpenSpring.Step(0.0008f);
            if (_panelPoseVal == 1 && !_panelPoseSpring.Active)
            {
                var (low, high) = LiftedStops();
                ApplyTravel(travel, high / low);
                if (!_panelOpenSpring.Active && _highStop) _liftedExpansion = 1;
            }
            else _panelOpenVal = Math.Clamp(travel, 0, 1);
            active |= _panelOpenSpring.Active;
        }

        if (_panelPoseSpring.Active)
        {
            _panelPoseVal = Math.Clamp(_panelPoseSpring.Step(0.0008f), 0, 1);
            active |= _panelPoseSpring.Active;
        }
        if (_panelOpenVal == 0 && !_panelOpenSpring.Active && _panelPoseVal != 1)
        {
            _panelPoseVal = 1;
            _panelPoseSpring = default;
            _liftedExpansion = 0;
        }

        if (_sidebarWidthSpring.Active)
        {
            _sidebarWidthVal = _sidebarWidthSpring.Step(0.05f);
            active |= _sidebarWidthSpring.Active;
        }

        if (_verticalToolbarSpring.Active)
        {
            _verticalToolbarVal = _verticalToolbarSpring.Step(0.0008f);
            active |= _verticalToolbarSpring.Active;
        }

        if (_forwardSpring.Active)
        {
            _forwardVal = _forwardSpring.Step(0.0008f);
            active |= _forwardSpring.Active;
        }

        if (_editingSpring.Active)
        {
            _editingVal = _editingSpring.Step(0.0008f);
            active |= _editingSpring.Active;
        }

        if (_minimizedSpring.Active)
        {
            _minimizedVal = _minimizedSpring.Step(0.0008f);
            active |= _minimizedSpring.Active;
        }

        if (_rowHandoverDySpring.Active)
        {
            _rowHandoverDyVal = _rowHandoverDySpring.Step(0.05f);
            active |= _rowHandoverDySpring.Active;
        }

        if (_tabSpring.Active)
        {
            _tabProgressVal = _tabSpring.Step(0.001f);
            if (_addressBar is not null)
            {
                _parallaxStage?.ApplyParallaxProgress(_addressBar.ActiveIndex - _tabProgressVal);
            }

            if (!_tabSpring.Active)
            {
                // Hold the final preview until the UI queue can start the handoff.
                // Core notifications are synchronous and may start new springs.
                var version = _tabFlightVersion;
                _stageRoot?.DispatcherQueue.TryEnqueue(() => CompleteTabFlight(version));
            }
            else
            {
                active = true;
            }
        }

        if (_spaceSpring.Active)
        {
            ApplySpaceProgress(_spaceSpring.Step(0.001f));
            if (!_spaceSpring.Active)
            {
                _spaceFlightTargetIndex = -1;
            }
            else
            {
                active = true;
            }
        }

        if (!pagingOnly || _pagingFaces != PagingMergedRows) EvaluateAndApplyFrame();

        if (!active && _gesture == ActiveGestureKind.None)
        {
            _renderingHooked = false;
            CompositionTarget.Rendering -= OnCompositionRendering;
            NotifySettled();
        }
    }

    private void CompleteTabFlight(int version)
    {
        if (_disposed || version != _tabFlightVersion || _addressBar is null) return;
        var target = _tabFlightTargetIndex;
        _tabFlightTargetIndex = -1;
        _tabScrubActive = false;
        if (target >= 0 && target != _addressBar.ActiveIndex)
        {
            if (target == _addressBar.SwipeCount - 1) NewTabSwipeCommitted?.Invoke();
            else TabSwipeCommittedToIndex?.Invoke(target);
        }
        _parallaxStage?.CancelImmediate();
        EvaluateAndApplyFrame();
    }

    private bool _pagingFaces;
    private bool PagingMergedRows =>
        _style == AddressBarStyle.Integrated && _panelOpenVal > 0.95f && _editingVal < 0.05f &&
        (_spaceScrubActive || _spaceSpring.Active);

    private Rect? TryResolveActiveMergedRowInStage(bool includeDy = true)
    {
        if (_style != AddressBarStyle.Integrated || _workspaceView is null || _panelBorder is null)
        {
            return null;
        }

        if (!_workspaceView.TryGetActiveRowDockedBounds(_workspaceView, out var local))
        {
            return null;
        }

        var panel = LastFrame.PanelBounds;
        var dy = includeDy ? _rowHandoverDyVal : 0f;
        var padding = LastFrame.PanelPadding;
        return new Rect(panel.X + padding.Left + local.X, panel.Y + padding.Top + local.Y + dy,
            Math.Max(1, panel.Width - padding.Left - padding.Right - local.X), local.Height);
    }

    private MergedRowScroll? GetScrollBinding()
    {
        if (_style != AddressBarStyle.Integrated || _panelOpenVal <= 0.98f || _editingVal >= 0.01f ||
            _editingTarget || _gesture == ActiveGestureKind.PanelVerticalPull || !IsPanelOpen ||
            _panelPoseSpring.Active || _rowHandoverDySpring.Active || _spaceScrubActive ||
            _spaceSpring.Active || PagingMergedRows) return null;

        return _workspaceView?.GetMergedRowScroll(LastFrame.PanelBounds.Y + LastFrame.PanelPadding.Top);
    }

    internal void OnListScroll()
    {
        if (_style != AddressBarStyle.Integrated || _panelOpenVal <= 0) return;
        // Keep native caption holes and handover geometry current. The bound
        // visual follows the manipulation independently of this UI sample.
        if (_addressBar is not null && _panelOpenVal == 1 && _editingVal == 0 &&
            !_rowHandoverDySpring.Active && !PagingMergedRows &&
            TryResolveActiveMergedRowInStage() is { } row &&
            row.Width == LastFrame.AddressBounds.Width && row.Height == LastFrame.AddressBounds.Height)
        {
            LastFrame = LastFrame with { OpenBounds = row, AddressBounds = row };
            _addressBar.MoveMergedRow(row, GetScrollBinding());
            return;
        }
        EvaluateAndApplyFrame();
    }

    public void EvaluateAndApplyFrame()
    {
        if (_stageRoot is null || _panelBorder is null || _addressBar is null ||
            _stageRoot.ActualWidth <= 1 || _stageRoot.ActualHeight <= 1)
        {
            return;
        }

        var w = (float)_stageRoot.ActualWidth;
        var h = (float)_stageRoot.ActualHeight;

        var input = new OnePanelGeometryInput(
            StageWidth: w,
            StageHeight: h,
            IsWide: _isWide,
            Style: _style,
            Position: _position,
            PanelOpen: _panelOpenVal,
            SidebarWidth: _sidebarWidthVal,
            VerticalToolbar: _verticalToolbarVal,
            CanGoForward: _forwardVal,
            Editing: _editingVal,
            ScrollMinimized: _minimizedVal,
            KeyboardHeight: _keyboardHeightDip,
            SuggestionsHeight: _addressBar.DesiredSuggestionsHeight,
            MinimizedTextWidth: _addressBar.CurrentAddressTextWidth,
            PanelPose: _panelPoseVal,
            IslandReveal: _islandReveal,
            LiftedExpansion: _liftedExpansion);

        var frame = OnePanelGeometry.Solve(in input);
        LastFrame = frame;

        // 1. Panel & Vertical Toolbar Column Partition
        Canvas.SetLeft(_panelBorder, frame.PanelBounds.X);
        Canvas.SetTop(_panelBorder, frame.PanelBounds.Y);
        SetSize(_panelBorder, frame.PanelBounds.Width, frame.PanelBounds.Height);
        _workspaceView?.PlaceList(frame);
        if (TryResolveActiveMergedRowInStage() is { } mergedRow)
        {
            input = input with { ActiveMergedRowInStage = mergedRow };
            LastFrame = frame = OnePanelGeometry.Solve(in input);
        }
        _panelVisual?.Properties.InsertVector3("Translation",
            new Vector3(frame.PanelTranslateX, frame.PanelTranslateY, 24 * frame.PanelPose));
        _panelBorder.IsHitTestVisible = _panelOpenVal > 0.35f || _gesture == ActiveGestureKind.PanelVerticalPull;
        _panelBorder.Visibility = _panelOpenVal > 0 || _gesture == ActiveGestureKind.PanelVerticalPull
            ? Visibility.Visible : Visibility.Collapsed;

        if (_verticalColumnTint is not null && _verticalColumnVisual is not null)
        {
            _verticalColumnVisual.Scale = new Vector3(frame.VerticalColumnOpacity, 1, 1);
            _verticalColumnVisual.Opacity = frame.VerticalColumnOpacity;
            _verticalColumnTint.Visibility = frame.VerticalColumnOpacity > 0.005f ? Visibility.Visible : Visibility.Collapsed;
        }

        if (_panelGrabHandle is not null)
        {
            _panelGrabHandle.Visibility = frame.PanelPose > 0.01f ? Visibility.Visible : Visibility.Collapsed;
            _panelGrabHandle.Opacity = frame.PanelPose;
            _panelGrabHandle.IsHitTestVisible = IsLiftedPose;
            _panelGrabHandle.VerticalAlignment = _position == AddressBarPosition.Top
                ? VerticalAlignment.Bottom
                : VerticalAlignment.Top;
        }

        if (_pageDimScrim is not null && _pageDimVisual is not null)
        {
            _pageDimVisual.Opacity = frame.PageDimOpacity;
            var dimActive = IsLiftedPose && _panelOpenVal > 0.25f;
            _pageDimScrim.IsHitTestVisible = dimActive;
            _pageDimScrim.Visibility = frame.PageDimOpacity > 0.005f ? Visibility.Visible : Visibility.Collapsed;
        }

        // 2. Sidebar Edge Grip (Wide Mode)
        if (_sidebarEdgeGrip is not null)
        {
            Canvas.SetLeft(_sidebarEdgeGrip, frame.EdgeGripBounds.X);
            Canvas.SetTop(_sidebarEdgeGrip, frame.EdgeGripBounds.Y);
            _sidebarEdgeGrip.Width = frame.EdgeGripBounds.Width;
            _sidebarEdgeGrip.Height = frame.EdgeGripBounds.Height;
            _sidebarEdgeGrip.Visibility = _isWide && _sidebarCollapsible && _editingVal < 0.5f
                ? Visibility.Visible : Visibility.Collapsed;
        }

        // 3. Continuous Transforming Toolbar Controls (Back, Forward, Horizontal/Vertical Space Strip, More)
        PlaceFloatingElement(_backButton, _backVisual, frame.BackBounds, frame.ToolbarOpacity, frame.ToolbarScale);
        PlaceFloatingElement(_forwardButton, _forwardVisual, frame.ForwardBounds, frame.ForwardOpacity, frame.ForwardScale);
        PlaceFloatingElement(_moreButton, _moreVisual, frame.MoreBounds, frame.ToolbarOpacity, frame.ToolbarScale);

        if (_horizontalStrip is not null && _horizontalStripVisual is not null)
        {
            _horizontalStrip.IsEmbeddedFlat = frame.IsEmbeddedFlat;
            _horizontalStrip.SetFold(frame.StripFold);
            PlaceFloatingElement(_horizontalStrip, _horizontalStripVisual, frame.HorizontalStripBounds, frame.HorizontalStripOpacity, 1f);
        }

        if (_verticalStrip is not null && _verticalStripVisual is not null)
        {
            _verticalStrip.SetVerticalLens((float)frame.VerticalStripBounds.Height, frame.VerticalLensMid);
            PlaceFloatingElement(_verticalStrip, _verticalStripVisual, frame.VerticalStripBounds, frame.VerticalStripOpacity, 1f);
        }

        // 4. Single Rounded-Rectangle Address Bar
        var swap = _pagingFaces = PagingMergedRows;
        _workspaceView?.ShowMergedRows(swap, frame.IsEmbeddedFlat);
        var addressFrame = new AddressBarLayoutFrame(
            SlotBounds: frame.AddressBounds,
            CornerRadius: frame.AddressCornerRadius,
            EditBlend: frame.SuggestionsOpacity,
            MergedRowBlend: frame.MergedRowBlend,
            MinimizedBlend: frame.MinimizedBlend,
            IsEmbeddedFlat: frame.IsEmbeddedFlat,
            SuggestionsBounds: frame.SuggestionsBounds,
            SuggestionsAbove: frame.SuggestionsAbove,
            IsVisible: !swap,
            RestWidth: frame.RestWidth);

        var swipeProgress = _tabScrubActive ? _tabProgressVal : _addressBar.ActiveIndex;
        var embedded = Math.Clamp(_panelOpenVal, 0, 1) * (1 - frame.PanelPose) * (1 - frame.SuggestionsOpacity);
        var overList = _style == AddressBarStyle.Integrated && _panelOpenVal > 0;
        _addressBar.ApplyLayoutFrame(in addressFrame, swipeProgress, _inputMode, GetScrollBinding(), embedded, overList);

        _frameApplied?.Invoke(frame);

        if (!_renderingHooked && _gesture == ActiveGestureKind.None)
        {
            NotifySettled();
        }
    }

    private static void SetSize(FrameworkElement element, double width, double height)
    {
        var w = Math.Max(0, width);
        var h = Math.Max(0, height);
        if (double.IsNaN(element.Width) || Math.Abs(element.Width - w) > 0.1) element.Width = w;
        if (double.IsNaN(element.Height) || Math.Abs(element.Height - h) > 0.1) element.Height = h;
    }

    private static void PlaceFloatingElement(
        FrameworkElement? element,
        Visual? visual,
        Rect bounds,
        float opacity,
        float scale)
    {
        if (element is null || visual is null) return;
        SetSize(element, bounds.Width, bounds.Height);
        visual.CenterPoint = new Vector3((float)bounds.Width * 0.5f, (float)bounds.Height * 0.5f, 0f);
        visual.Properties.InsertVector3("Translation", new Vector3((float)bounds.X, (float)bounds.Y, 0f));
        visual.Scale = new Vector3(scale, scale, 1f);
        visual.Opacity = Math.Clamp(opacity, 0f, 1f);
        var visible = opacity > 0.01f && bounds.Width > 0.5 && bounds.Height > 0.5;
        element.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
        element.IsHitTestVisible = opacity > 0.5f;
    }

    private void NotifySettled()
    {
        MotionSettled?.Invoke();
        var topLayout = LastFrame.SettledTopLayoutClearanceDip;
        var topFixed = LastFrame.SettledTopFixedClearanceDip;
        var bottomLayout = LastFrame.SettledBottomLayoutClearanceDip;
        var bottomFixed = LastFrame.SettledBottomFixedClearanceDip;
        var clearance = (topLayout, topFixed, bottomLayout, bottomFixed);
        if (_lastSettledClearance == clearance) return;
        _lastSettledClearance = clearance;
        _settledClearanceCallback?.Invoke(topLayout, topFixed, bottomLayout, bottomFixed);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;

        if (_renderingHooked)
        {
            _renderingHooked = false;
            CompositionTarget.Rendering -= OnCompositionRendering;
        }

        if (_scrollSettleTimer is not null)
        {
            _scrollSettleTimer.Stop();
            _scrollSettleTimer.Tick -= OnScrollSettleTimerTick;
            _scrollSettleTimer = null;
        }

        _addressDrag?.Dispose();
        _addressPad?.Dispose();
        _handleDrag?.Dispose();
        _listDrag?.Dispose();
        _listPad?.Dispose();
        _edgeGripDrag?.Dispose();

        _addressBar?.InputRegion.RemoveHandler(UIElement.PointerWheelChangedEvent, _addressWheelHandler);
        _panelBorder?.RemoveHandler(UIElement.PointerWheelChangedEvent, _listWheelHandler);

        foreach (var strip in new[] { _horizontalStrip, _verticalStrip })
        {
            if (strip is null) continue;
            strip.StripScrubMoved -= OnStripScrubMoved;
            strip.StripScrubReleased -= OnStripScrubReleased;
            strip.SpaceClicked -= OnStripSpaceClicked;
            strip.SpaceWheelStepped -= StepSpaceByDelta;
        }
    }
}

public sealed class HardwareRoundedClipHandle : IDisposable
{
    private readonly CompositionRoundedRectangleGeometry _geometry;
    private readonly CompositionGeometricClip _clip;
    private readonly Visual _visual;

    public HardwareRoundedClipHandle(
        CompositionRoundedRectangleGeometry geometry,
        CompositionGeometricClip clip,
        Visual visual)
    {
        _geometry = geometry;
        _clip = clip;
        _visual = visual;
    }

    public void UpdateCornerRadius(float radiusDip)
    {
        _geometry.CornerRadius = new Vector2(radiusDip, radiusDip);
    }

    public void Dispose()
    {
        if (_visual.Clip == _clip)
        {
            _visual.Clip = null;
        }
        _clip.Dispose();
        _geometry.Dispose();
    }
}
