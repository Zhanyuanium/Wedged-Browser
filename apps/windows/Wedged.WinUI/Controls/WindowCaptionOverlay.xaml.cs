using Windows.Foundation;
using Windows.Graphics;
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
    private const double RevealDistance = 16;
    private const double DragThreshold = 5;
    private bool _inline;
    private float _visibility;
    private bool _dragging;
    private Point _start;
    private Button? _pressed;
    private bool _fromEdge;
    private bool _pwa;
    private bool _settled;
    internal event Action? EdgeReached;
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
    internal void ConfigureApp(string name, WebView2 view)
    {
        _pwa = true;
        AppControls.Visibility = Visibility.Visible;
        AppName.Text = name;
        Back.IsEnabled = false;
        Back.Click += (_, _) => { if (view.CanGoBack) view.GoBack(); };
        Reload.Click += (_, _) => view.CoreWebView2?.Reload();
        view.CoreWebView2Initialized += (_, args) =>
        {
            if (args.Exception == null)
                view.CoreWebView2.HistoryChanged += (_, _) => Back.IsEnabled = view.CanGoBack;
        };
        SizeChanged += (_, _) => SizeAppIsland();
    }

    private void SizeAppIsland()
    {
        var width = Math.Clamp(ActualWidth - 32, 200, OnePanelGeometry.IslandWidth + 180);
        CaptionPillBorder.Width = TopRightHoverSensor.Width = width;
        AppName.Width = Math.Max(0, width - 246);
    }

    internal void Place(OnePanelGeometryFrame frame)
    {
        if (frame.InlineCaption != _inline)
        {
            _inline = frame.InlineCaption;
            _hideTimer.Stop();
            CompositionTarget.Rendering -= OnRevealFrame;
            _revealSpring = default;
            _isRevealed = false;
            if (IslandReveal != 0)
            {
                IslandReveal = 0;
                DispatcherQueue.TryEnqueue(() => IslandRevealChanged?.Invoke(0));
            }
        }
        var width = frame.CaptionWidth;
        if (CaptionPillBorder.Width != width) CaptionPillBorder.Width = width;
        TopRightHoverSensor.Width = _inline ? OnePanelGeometry.InlineWidth : OnePanelGeometry.IslandWidth;
        Handle.Visibility = width > OnePanelGeometry.InlineWidth + 30 ? Visibility.Visible : Visibility.Collapsed;
        _visibility = _inline ? frame.CaptionVisibility : IslandReveal;
        ApplyVisibility();
    }

    public WindowCaptionOverlay()
    {
        _rootPressedHandler = OnRootPressed;
        _rootMovedHandler = OnRootMoved;
        _rootReleasedHandler = OnRootReleased;
        InitializeComponent();
        TopRightHoverSensor.Width = OnePanelGeometry.IslandWidth;
        WedgedStrings.Localize(this, () =>
        {
            Label(MinimizeButton, WedgedStrings.Get("window.minimize"));
            Label(CloseButton, WedgedStrings.Get("window.close"));
            Label(Back, WedgedStrings.Back);
            Label(Reload, WedgedStrings.Reload);
            UpdateMaximizeRestoreVisual();
        });
        _hideTimer.Tick += OnHideTimerTick;
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    public void AttachWindow(Window? hostWindow)
    {
        if (_hook != null) DetachSnap();
        DetachWindowEvents();
        _hostWindow = hostWindow;
        _appWindow = hostWindow?.AppWindow;

        if (_appWindow is not null)
        {
            if (_root != null) AttachSnap();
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

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        ElementCompositionPreview.SetIsTranslationEnabled(CaptionPillBorder, true);
        _pillVisual = ElementCompositionPreview.GetElementVisual(CaptionPillBorder);

        _pillClip?.Dispose();
        _pillClip = ResponsiveMotionController.ApplyHardwareRoundedClip(CaptionPillBorder, 8f);

        CaptionPillBorder.Opacity = 1;
        if (_pwa) SizeAppIsland();
        ApplyVisibility();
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
        DetachSnap();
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
            ? WedgedStrings.Get("window.restore") : WedgedStrings.Get("window.maximize"));
    }

    private static void Label(Button button, string label)
    {
        AutomationProperties.SetName(button, label);
        ToolTipService.SetToolTip(button, label);
    }

    private void OnHotzonePointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType != PointerDeviceType.Mouse) return;
        if (_inline) { EdgeReached?.Invoke(); return; }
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

    private void OnRootPressed(object sender, PointerRoutedEventArgs e)
    {
        if (_appWindow == null || _pillContact != null) return;
        var point = e.GetCurrentPoint(_root);
        if (!point.Properties.IsPrimary || !point.Properties.IsLeftButtonPressed) return;
        _pressed = null;
        for (var node = e.OriginalSource as DependencyObject; node != null && node != _root;
             node = VisualTreeHelper.GetParent(node))
        {
            if (node is Button button) _pressed = button;
            if (node != CaptionPillBorder) continue;
            _pillContact = e.Pointer.PointerId;
            _hideTimer.Stop();
            _start = point.Position;
            if (_pressed == null) CaptionPillBorder.CapturePointer(e.Pointer);
            return;
        }
        _pressed = null;
        DismissIfRevealed();
        if (!_inline && e.Pointer.PointerDeviceType != PointerDeviceType.Mouse &&
            point.Position.Y <= 16 && point.Position.X >= ActualWidth - TopRightHoverSensor.Width)
        {
            _touchId = e.Pointer.PointerId;
            _start = point.Position;
            TopRightHoverSensor.CapturePointer(e.Pointer);
        }
    }

    private void OnRootMoved(object sender, PointerRoutedEventArgs e)
    {
        if (_appWindow == null || !e.Pointer.IsInContact) return;
        var id = e.Pointer.PointerId;
        if (id != _touchId && id != _pillContact) return;
        var p = e.GetCurrentPoint(_root).Position;
        if (id == _touchId)
        {
            if (p.Y - _start.Y < RevealDistance) return;
            _touchId = null;
            _pillContact = id;
            _fromEdge = true;
            _start = p;
            SetRevealed(true);
            return;
        }

        var dx = p.X - _start.X;
        var dy = p.Y - _start.Y;
        if (!_dragging)
        {
            if (Math.Max(Math.Abs(dx), Math.Abs(dy)) < (_fromEdge ? RevealDistance : DragThreshold)) return;
            _dragging = true;
            _pressed?.ReleasePointerCapture(e.Pointer);
            _pressed = null;
            if (!_fromEdge) CaptionPillBorder.CapturePointer(e.Pointer);
            if (_appWindow.Presenter is OverlappedPresenter { State: OverlappedPresenterState.Maximized } presenter)
            {
                presenter.Restore();
                _start = new Point(_appWindow.Size.Width / XamlRoot.RasterizationScale - 80, 32);
            }
        }
        var scale = XamlRoot.RasterizationScale;
        var current = _appWindow.Position;
        var destination = new PointInt32(current.X + (int)Math.Round(dx * scale), current.Y + (int)Math.Round(dy * scale));
        _appWindow.Move(destination);
        e.Handled = true;
    }

    private void OnRootReleased(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerId == _touchId) _touchId = null;
        if (e.Pointer.PointerId == _pillContact) FinishDrag();
    }

    private void FinishDrag()
    {
        _pressed = null;
        _dragging = _fromEdge = false;
        _pillContact = null;
        if (_isRevealed) ScheduleHideIfOutside(TouchRevealAutoHideMs);
    }

    private void OnHandleDoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        if (_settled)
            OnMaximizeRestoreClick(sender, e);
    }

    private void OnSystemMenu(object sender, RightTappedRoutedEventArgs e)
    {
        if (!_settled) return;
        var p = e.GetPosition(_root);
        var scale = XamlRoot.RasterizationScale;
        var screen = new ScreenPoint((int)(p.X * scale), (int)(p.Y * scale));
        ClientToScreen(_hwnd, ref screen);
        var command = TrackPopupMenu(GetSystemMenu(_hwnd, false), 0x102, screen.X, screen.Y, 0, _hwnd, 0);
        if (command != 0) PostMessageW(_hwnd, 0x112, command, 0);
        e.Handled = true;
    }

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
        if (_inline) return;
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

        _visibility = IslandReveal;
        ApplyVisibility();
        IslandRevealChanged?.Invoke(IslandReveal);
    }

    private void ApplyVisibility()
    {
        if (_pillVisual == null) return;
        var hidden = 1 - _visibility;
        _pillVisual.Properties.InsertVector3("Translation",
            new Vector3(((float)CaptionPillBorder.Width + 8) * hidden, -22 * hidden, 0));
        _pillVisual.Opacity = _visibility;
        _settled = _visibility == 1 && (_inline || !_revealSpring.Active);
        if (CaptionPillBorder.IsHitTestVisible != _settled)
        {
            CaptionPillBorder.IsHitTestVisible = _settled;
            UpdateSnapRegion(null, EventArgs.Empty);
        }
        MinimizeButton.IsTabStop = MaximizeButton.IsTabStop = CloseButton.IsTabStop = _settled;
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
