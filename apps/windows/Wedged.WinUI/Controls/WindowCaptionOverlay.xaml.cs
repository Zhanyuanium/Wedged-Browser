using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Input;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Wedged.WinUI.Motion;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Auto-revealing translucent floating window caption pill (Minimize / Maximize-Restore / Close)
/// for Wedged's 100% frameless zero-titlebar Windows 11 shell.
/// </summary>
public sealed partial class WindowCaptionOverlay : UserControl
{
    private const float HiddenSlideOffsetY = -22f;
    private const double TouchSwipeRevealThresholdDip = 16.0;
    private const int PointerLeaveGraceMs = 320;
    private const int TouchRevealAutoHideMs = 3000;

    private Window? _hostWindow;
    private AppWindow? _appWindow;
    private Visual? _pillVisual;
    private Compositor? _compositor;
    private HardwareRoundedClipHandle? _pillClip;

    private readonly DispatcherTimer _hideTimer = new();
    private bool _isRevealed;
    private bool _isPointerInSensor;
    private bool _isPointerInPill;
    private bool _isTouchSwipeTracking;

    public bool IsRevealed => _isRevealed;

    public WindowCaptionOverlay()
    {
        InitializeComponent();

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
    /// Hides the caption pill immediately (e.g., when user taps outside after touch reveal).
    /// </summary>
    public void DismissIfRevealed()
    {
        if (_isRevealed && !_isPointerInPill && !_isPointerInSensor)
        {
            _hideTimer.Stop();
            SetRevealed(false);
        }
    }

    /// <summary>
    /// Updates the left margin of the top-edge touch strip so it never overlaps the
    /// Wide Mode left sidebar native Caption drag area.
    /// </summary>
    public void UpdateSidebarClearance(double leftClearanceDip)
    {
        TopEdgeTouchStrip.Margin = new Thickness(Math.Max(0, leftClearanceDip), 0, 0, 0);
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        ElementCompositionPreview.SetIsTranslationEnabled(CaptionPillBorder, true);
        _pillVisual = ElementCompositionPreview.GetElementVisual(CaptionPillBorder);
        _compositor = _pillVisual.Compositor;

        _pillClip?.Dispose();
        _pillClip = ResponsiveMotionController.ApplyHardwareRoundedClip(CaptionPillBorder, 12f);

        // Start completely hidden & slid up at rest
        _pillVisual.Properties.InsertVector3("Translation", new Vector3(0f, HiddenSlideOffsetY, 0f));
        _pillVisual.Opacity = 0f;
        CaptionPillBorder.Opacity = 1.0; // Let Composition Visual.Opacity drive smooth 120Hz fades
        CaptionPillBorder.IsHitTestVisible = false;
        _isRevealed = false;

        UpdateMaximizeRestoreVisual();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _hideTimer.Stop();
        DetachWindowEvents();
        _pillClip?.Dispose();
        _pillClip = null;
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
        var label = isMaximized ? "Restore" : "Maximize";
        AutomationProperties.SetName(MaximizeButton, label);
        ToolTipService.SetToolTip(MaximizeButton, label);
    }

    private void OnHotzonePointerEntered(object sender, PointerRoutedEventArgs e)
    {
        _isPointerInSensor = true;
        _hideTimer.Stop();
        SetRevealed(true);
    }

    private void OnHotzonePointerExited(object sender, PointerRoutedEventArgs e)
    {
        _isPointerInSensor = false;
        ScheduleHideIfOutside(PointerLeaveGraceMs);
    }

    private void OnPillPointerEntered(object sender, PointerRoutedEventArgs e)
    {
        _isPointerInPill = true;
        _hideTimer.Stop();
        if (!_isRevealed)
        {
            SetRevealed(true);
        }
    }

    private void OnPillPointerExited(object sender, PointerRoutedEventArgs e)
    {
        _isPointerInPill = false;
        ScheduleHideIfOutside(PointerLeaveGraceMs);
    }

    private void OnTopStripPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        var device = e.Pointer.PointerDeviceType;
        _isTouchSwipeTracking = device == PointerDeviceType.Touch || device == PointerDeviceType.Pen;
    }

    private void OnTopStripManipulationStarted(object sender, ManipulationStartedRoutedEventArgs e)
    {
        var device = e.PointerDeviceType;
        _isTouchSwipeTracking = device == PointerDeviceType.Touch || device == PointerDeviceType.Pen;
    }

    private void OnTopStripManipulationDelta(object sender, ManipulationDeltaRoutedEventArgs e)
    {
        if (!_isTouchSwipeTracking)
        {
            return;
        }

        if (e.Cumulative.Translation.Y >= TouchSwipeRevealThresholdDip)
        {
            _isTouchSwipeTracking = false;
            SetRevealed(true);
            ScheduleHideIfOutside(TouchRevealAutoHideMs);
            e.Handled = true;
        }
    }

    private void ScheduleHideIfOutside(int delayMs)
    {
        if (_isPointerInSensor || _isPointerInPill)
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
        if (!_isPointerInSensor && !_isPointerInPill)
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
        CaptionPillBorder.IsHitTestVisible = revealed;

        if (_pillVisual is null || _compositor is null)
        {
            CaptionPillBorder.Opacity = revealed ? 1.0 : 0.0;
            return;
        }

        var spring = _compositor.CreateSpringVector3Animation();
        spring.DampingRatio = revealed ? 0.78f : 0.90f;
        spring.Period = TimeSpan.FromMilliseconds(revealed ? 44 : 40);
        spring.FinalValue = new Vector3(0f, revealed ? 0f : HiddenSlideOffsetY, 0f);
        _pillVisual.StartAnimation("Translation", spring);

        var fade = _compositor.CreateScalarKeyFrameAnimation();
        fade.InsertKeyFrame(1f, revealed ? 1f : 0f);
        fade.Duration = TimeSpan.FromMilliseconds(revealed ? 150 : 140);
        _pillVisual.StartAnimation("Opacity", fade);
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
