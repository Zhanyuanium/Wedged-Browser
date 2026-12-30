using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Motion;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Floating caption island for the frameless Windows shell.
/// </summary>
public sealed partial class WindowCaptionOverlay : UserControl
{
    public const double TopAddressBarRightClearanceDip = 144.0;
    private const float HiddenSlideOffsetY = -22f;
    private const double TouchSwipeRevealThresholdDip = 16.0;
    private const int PointerLeaveGraceMs = 320;
    private const int TouchRevealAutoHideMs = 3000;

    private readonly PointerEventHandler _rootPressedHandler;
    private readonly PointerEventHandler _rootMovedHandler;
    private readonly PointerEventHandler _rootReleasedHandler;
    private Window? _hostWindow;
    private AppWindow? _appWindow;
    private Visual? _pillVisual;
    private Spring _revealSpring;
    public float IslandReveal { get; private set; }
    public event Action<float>? IslandRevealChanged;
    private HardwareRoundedClipHandle? _pillClip;

    private readonly DispatcherTimer _hideTimer = new();
    private bool _isRevealed;
    private bool _isPointerInSensor;
    private bool _isPointerInPill;
    private UIElement? _root;
    private uint? _touchId;
    private uint? _pillContact;
    private double _touchStartY;
    private double _leftClearance;

    public bool IsRevealed => _isRevealed;

    public WindowCaptionOverlay()
    {
        _rootPressedHandler = OnRootPressed;
        _rootMovedHandler = OnRootMoved;
        _rootReleasedHandler = OnRootReleased;
        InitializeComponent();
        TopRightHoverSensor.Width = TopAddressBarRightClearanceDip;
        AutomationProperties.SetName(CaptionPillBorder, WedgedStrings.Pick("窗口控件", "Window controls"));
        Label(MinimizeButton, WedgedStrings.Pick("最小化", "Minimize"));
        Label(CloseButton, WedgedStrings.Pick("关闭", "Close"));

        _hideTimer.Tick += OnHideTimerTick;
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    public void AttachWindow(Window? hostWindow)
    {
        DetachWindowEvents();
        _hostWindow = hostWindow;
        _appWindow = hostWindow?.AppWindow;

        if (_appWindow is not null)
        {
            _appWindow.Changed += OnAppWindowChanged;
            UpdateMaximizeRestoreVisual();
        }
    }

    /// <summary>
    /// Hide on an outside tap after a touch reveal.
    /// </summary>
    private void DismissIfRevealed()
    {
        if (_isRevealed && _pillContact is null && !_isPointerInPill && !_isPointerInSensor)
        {
            _hideTimer.Stop();
            SetRevealed(false);
        }
    }

    /// <summary>
    /// Exclude the sidebar's native caption area from top-edge touch gestures.
    /// </summary>
    public void UpdateSidebarClearance(double leftClearanceDip)
    {
        _leftClearance = Math.Max(0, leftClearanceDip);
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        ElementCompositionPreview.SetIsTranslationEnabled(CaptionPillBorder, true);
        _pillVisual = ElementCompositionPreview.GetElementVisual(CaptionPillBorder);

        _pillClip?.Dispose();
        _pillClip = ResponsiveMotionController.ApplyHardwareRoundedClip(CaptionPillBorder, 8f);

        // Start completely hidden & slid up at rest
        _pillVisual.Properties.InsertVector3("Translation", new Vector3(0f, HiddenSlideOffsetY, 0f));

        CaptionPillBorder.Opacity = 1.0; // Let Composition Visual.Opacity drive smooth 120Hz fades
        _pillVisual.Opacity = 0f;
        CaptionPillBorder.IsHitTestVisible = false;
        SetTabStops(false);
        _root = XamlRoot.Content;
        _root.AddHandler(PointerPressedEvent, _rootPressedHandler, true);
        _root.AddHandler(PointerMovedEvent, _rootMovedHandler, true);
        _root.AddHandler(PointerReleasedEvent, _rootReleasedHandler, true);
        _root.AddHandler(PointerCanceledEvent, _rootReleasedHandler, true);
        _isRevealed = false;
        _isPointerInPill = _isPointerInSensor = false;
        AttachWindow(_hostWindow);

        UpdateMaximizeRestoreVisual();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _hideTimer.Stop();
        CompositionTarget.Rendering -= OnRevealFrame;
        _revealSpring = default;
        IslandReveal = 0;
        IslandRevealChanged?.Invoke(0);
        DetachWindowEvents();
        _pillClip?.Dispose();
        _pillClip = null;
        _root?.RemoveHandler(PointerPressedEvent, _rootPressedHandler);
        _root?.RemoveHandler(PointerMovedEvent, _rootMovedHandler);
        _root?.RemoveHandler(PointerReleasedEvent, _rootReleasedHandler);
        _root?.RemoveHandler(PointerCanceledEvent, _rootReleasedHandler);
        _root = null;
        _touchId = _pillContact = null;
    }

    private void DetachWindowEvents()
    {
        if (_appWindow is not null)
        {
            _appWindow.Changed -= OnAppWindowChanged;
        }
    }

    private void OnAppWindowChanged(AppWindow sender, AppWindowChangedEventArgs args)
    {
        if (args.DidPresenterChange || args.DidSizeChange)
        {
            if (DispatcherQueue.HasThreadAccess)
            {
                UpdateMaximizeRestoreVisual();
            }
            else
            {
                DispatcherQueue.TryEnqueue(UpdateMaximizeRestoreVisual);
            }
        }
    }

    private void UpdateMaximizeRestoreVisual()
    {
        var isMaximized = _appWindow?.Presenter is OverlappedPresenter overlapped &&
                          overlapped.State == OverlappedPresenterState.Maximized;

        MaximizeIcon.Glyph = isMaximized ? "\uE923" : "\uE922";
        Label(MaximizeButton, isMaximized
            ? WedgedStrings.Pick("还原", "Restore") : WedgedStrings.Pick("最大化", "Maximize"));
    }

    private static void Label(Button button, string label)
    {
        AutomationProperties.SetName(button, label);
        ToolTipService.SetToolTip(button, label);
    }

    private void OnHotzonePointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType != PointerDeviceType.Mouse) return;
        _isPointerInSensor = true;
        _hideTimer.Stop();
        SetRevealed(true);
    }

    private void OnHotzonePointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType != PointerDeviceType.Mouse) return;
        _isPointerInSensor = false;
        ScheduleHideIfOutside(PointerLeaveGraceMs);
    }

    private void OnPillPointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType != PointerDeviceType.Mouse) return;
        _isPointerInPill = true;
        _hideTimer.Stop();
        if (!_isRevealed)
        {
            SetRevealed(true);
        }
    }

    private void OnPillPointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType != PointerDeviceType.Mouse) return;
        _isPointerInPill = false;
        ScheduleHideIfOutside(PointerLeaveGraceMs);
    }

    private bool IsPillPress(PointerRoutedEventArgs e)
    {
        // During the reveal slide the routed target can precede the next
        // coordinate sample. Honor a button hit even on that frame.
        for (var node = e.OriginalSource as DependencyObject; node != null && node != _root;
             node = VisualTreeHelper.GetParent(node))
        {
            if (node == CaptionPillBorder) return true;
        }
        var local = e.GetCurrentPoint(CaptionPillBorder).Position;
        return local.X >= 0 && local.X < CaptionPillBorder.ActualWidth &&
               local.Y >= 0 && local.Y < CaptionPillBorder.ActualHeight;
    }

    // Observe routed input instead of covering the top address bar with a touch strip.
    private void OnRootPressed(object sender, PointerRoutedEventArgs e)
    {
        var touch = e.Pointer.PointerDeviceType is PointerDeviceType.Touch or PointerDeviceType.Pen;
        if (CaptionPillBorder.IsHitTestVisible && IsPillPress(e))
        {
            if (touch)
            {
                _pillContact = e.Pointer.PointerId;
                _hideTimer.Stop();
            }
            return;
        }

        DismissIfRevealed();
        var rootWidth = _root?.ActualSize.X ?? ActualWidth;
        var p = e.GetCurrentPoint(_root).Position;
        if (touch && p.Y <= 18 && p.X >= rootWidth - 220 && p.X >= _leftClearance)
        {
            _touchId = e.Pointer.PointerId;
            _touchStartY = p.Y;
        }
    }

    private void OnRootMoved(object sender, PointerRoutedEventArgs e)
    {
        if (_touchId != e.Pointer.PointerId || !e.Pointer.IsInContact ||
            e.GetCurrentPoint(_root).Position.Y - _touchStartY < TouchSwipeRevealThresholdDip) return;
        _touchId = null;
        SetRevealed(true);
        ScheduleHideIfOutside(TouchRevealAutoHideMs);
    }

    private void OnRootReleased(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerId == _touchId) _touchId = null;
        if (e.Pointer.PointerId == _pillContact)
        {
            _pillContact = null;
            if (_isRevealed) ScheduleHideIfOutside(TouchRevealAutoHideMs);
        }
    }

    private void SetTabStops(bool enabled) =>
        MinimizeButton.IsTabStop = MaximizeButton.IsTabStop = CloseButton.IsTabStop = enabled;

    private void ScheduleHideIfOutside(int delayMs)
    {
        if (_pillContact.HasValue || _isPointerInSensor || _isPointerInPill)
        {
            return;
        }

        _hideTimer.Stop();
        _hideTimer.Interval = TimeSpan.FromMilliseconds(delayMs);
        _hideTimer.Start();
    }

    private void OnHideTimerTick(object? sender, object e)
    {
        _hideTimer.Stop();
        if (!_pillContact.HasValue && !_isPointerInSensor && !_isPointerInPill)
        {
            SetRevealed(false);
        }
    }

    private void SetRevealed(bool revealed)
    {
        if (_isRevealed == revealed && _pillVisual is not null)
        {
            return;
        }

        _isRevealed = revealed;
        if (_pillVisual is null) return;
        _revealSpring = new Spring(IslandReveal, revealed ? 1 : 0, _revealSpring.Speed, 36);
        CompositionTarget.Rendering -= OnRevealFrame;
        CompositionTarget.Rendering += OnRevealFrame;
    }

    private void OnRevealFrame(object? sender, object args)
    {
        IslandReveal = Math.Clamp(_revealSpring.Step(0.0005f), 0, 1);
        if (!_revealSpring.Active) CompositionTarget.Rendering -= OnRevealFrame;
        if (_pillVisual is null) return;

        // Slide the island into exactly the horizontal space yielded this frame.
        var hidden = 1 - IslandReveal;
        _pillVisual.Properties.InsertVector3("Translation", new Vector3(130 * hidden, HiddenSlideOffsetY * hidden, 0));
        _pillVisual.Opacity = IslandReveal;
        var interactive = _isRevealed && IslandReveal > 0.5f;
        if (CaptionPillBorder.IsHitTestVisible != interactive)
        {
            CaptionPillBorder.IsHitTestVisible = interactive;
            SetTabStops(interactive);
        }
        IslandRevealChanged?.Invoke(IslandReveal);
    }

    private void OnMinimizeClick(object sender, RoutedEventArgs e)
    {
        if (_appWindow?.Presenter is OverlappedPresenter overlapped)
        {
            overlapped.Minimize();
        }
        SetRevealed(false);
    }

    private void OnMaximizeRestoreClick(object sender, RoutedEventArgs e)
    {
        if (_appWindow?.Presenter is OverlappedPresenter overlapped)
        {
            if (overlapped.State == OverlappedPresenterState.Maximized)
            {
                overlapped.Restore();
            }
            else
            {
                overlapped.Maximize();
            }
            UpdateMaximizeRestoreVisual();
        }
    }

    private void OnCloseClick(object sender, RoutedEventArgs e)
    {
        _hostWindow?.Close();
    }
}
