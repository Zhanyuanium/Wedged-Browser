using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.Web.WebView2.Core;
using Windows.Foundation;
using Windows.System;
using Mouse = Microsoft.Web.WebView2.Core.CoreWebView2MouseEventKind;
using Keys = Microsoft.Web.WebView2.Core.CoreWebView2MouseEventVirtualKeys;
using Contact = Microsoft.Web.WebView2.Core.CoreWebView2PointerEventKind;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService
{
    private sealed partial class Viewport : Grid
    {
        public Viewport()
        {
            Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent);
            IsTabStop = true;
        }

        internal void SetCursor(CoreWebView2CompositionController controller) =>
            ProtectedCursor = InputCursor.CreateFromCoreCursor(controller.Cursor);
    }

    private (Mouse Kind, ulong Time, Point Point) _click;

    internal event Action<VirtualKey>? BrowserShortcutRequested;
    internal delegate void AcceleratorHandler(VirtualKey key, bool ctrl, bool shift, bool alt);
    internal event AcceleratorHandler? AcceleratorRequested;

    private void RequestShortcut(VirtualKey key, bool ctrl, bool shift, bool alt)
    {
        AcceleratorRequested?.Invoke(key, ctrl, shift, alt);
        BrowserShortcutRequested?.Invoke(key);
    }

    private static bool KeyDown(VirtualKey key) =>
        (InputKeyboardSource.GetKeyStateForCurrentThread(key) & global::Windows.UI.Core.CoreVirtualKeyStates.Down) != 0;

    private static bool IsBrowserShortcut(VirtualKey key, bool ctrl, bool shift, bool alt) => key switch
    {
        VirtualKey.Left or VirtualKey.Right => alt && !ctrl && !shift,
        VirtualKey.F5 or VirtualKey.F12 => !ctrl && !shift && !alt,
        VirtualKey.N => ctrl && !alt,
        VirtualKey.P => ctrl && shift && !alt,
        VirtualKey.L or VirtualKey.T or VirtualKey.W or VirtualKey.S or VirtualKey.F or
            VirtualKey.H or VirtualKey.J or VirtualKey.R or (VirtualKey)188 => ctrl && !shift && !alt,
        _ => false,
    };

    private void WireFocus(CoreWebView2CompositionController controller)
    {
        controller.AcceleratorKeyPressed += (_, args) =>
        {
            if (args.KeyEventKind is not (CoreWebView2KeyEventKind.KeyDown or CoreWebView2KeyEventKind.SystemKeyDown) ||
                _active?.Controller != controller || _active.IsComposing || !_foreground ||
                KeyDown(VirtualKey.LeftWindows) || KeyDown(VirtualKey.RightWindows)) return;

            var key = (VirtualKey)args.VirtualKey;
            var ctrl = KeyDown(VirtualKey.Control);
            var shift = KeyDown(VirtualKey.Shift);
            var alt = KeyDown(VirtualKey.Menu);
            if (!IsBrowserShortcut(key, ctrl, shift, alt)) return;
            args.Handled = true;
            if (args.PhysicalKeyStatus.WasKeyDown != 0) return;

            // Leave the synchronous accelerator callback before invoking WebView2 again.
            _viewport.DispatcherQueue.TryEnqueue(() =>
            {
                if (!_disposed && _active?.Controller == controller && _foreground)
                    RequestShortcut(key, ctrl, shift, alt);
            });
        };
        controller.CursorChanged += (_, _) =>
        {
            if (_active?.Controller == controller) _viewport.SetCursor(controller);
        };
        controller.MoveFocusRequested += (_, args) =>
        {
            var direction = args.Reason == CoreWebView2MoveFocusReason.Next
                ? FocusNavigationDirection.Next : FocusNavigationDirection.Previous;
            args.Handled = FocusManager.TryMoveFocus(direction, new FindNextElementOptions { SearchRoot = _root?.Content });
        };
    }

    private void WireInput()
    {
        // MoveFocus transfers keyboard, IME and accelerator handling to Chromium.
        _viewport.GotFocus += (_, _) =>
        {
            var reason = _viewport.FocusState == FocusState.Keyboard
                ? CoreWebView2MoveFocusReason.Next : CoreWebView2MoveFocusReason.Programmatic;
            _active?.Controller?.MoveFocus(reason);
        };
        void Listen(RoutedEvent routedEvent, Contact kind, bool wheel = false)
        {
            _viewport.AddHandler(routedEvent, new PointerEventHandler((_, e) => Forward(e, kind, wheel)), true);
        }
        Listen(UIElement.PointerEnteredEvent, Contact.Enter);
        Listen(UIElement.PointerPressedEvent, Contact.Down);
        Listen(UIElement.PointerMovedEvent, Contact.Update);
        Listen(UIElement.PointerReleasedEvent, Contact.Up);
        Listen(UIElement.PointerExitedEvent, Contact.Leave);
        _viewport.AddHandler(UIElement.PointerCanceledEvent,
            new PointerEventHandler((_, e) => Forward(e, Contact.Up, false, canceled: true)), true);
        _viewport.AddHandler(UIElement.PointerCaptureLostEvent, new PointerEventHandler((_, e) =>
        {
            if (_contacts.ContainsKey(e.Pointer.PointerId)) Forward(e, Contact.Up, false, canceled: true);
        }), true);
        Listen(UIElement.PointerWheelChangedEvent, Contact.Update, wheel: true);
    }

    private readonly Dictionary<uint, ulong> _contacts = [];

    private void Forward(PointerRoutedEventArgs e, Contact kind, bool wheel, bool canceled = false)
    {
        // The WinUI WebView2 bridge already forwarded its own routed input.
        if (_active?.Controller is not { } controller) return;
        var point = e.GetCurrentPoint(_viewport);
        var p = point.Properties;
        var touch = point.PointerDeviceType == PointerDeviceType.Touch;
        if (touch && wheel) return;
        if (kind == Contact.Down)
        {
            _viewport.Focus(FocusState.Pointer);
            controller.MoveFocus(CoreWebView2MoveFocusReason.Programmatic);
            _viewport.CapturePointer(e.Pointer);
        }
        var scale = controller.RasterizationScale;
        var location = new Point(point.Position.X * scale, point.Position.Y * scale);
        var keys = (p.IsLeftButtonPressed ? Keys.LeftButton : 0) |
                   (p.IsMiddleButtonPressed ? Keys.MiddleButton : 0) |
                   (p.IsRightButtonPressed ? Keys.RightButton : 0) |
                   (p.IsXButton1Pressed ? Keys.XButton1 : 0) |
                   (p.IsXButton2Pressed ? Keys.XButton2 : 0) |
                   (e.KeyModifiers.HasFlag(VirtualKeyModifiers.Shift) ? Keys.Shift : 0) |
                   (e.KeyModifiers.HasFlag(VirtualKeyModifiers.Control) ? Keys.Control : 0);
        if (wheel || point.PointerDeviceType == PointerDeviceType.Mouse)
        {
            var mouse = kind switch
            {
                _ when wheel => p.IsHorizontalMouseWheel ? Mouse.HorizontalWheel : Mouse.Wheel,
                Contact.Leave => Mouse.Leave,
                Contact.Up or Contact.Down => p.PointerUpdateKind switch
                {
                    PointerUpdateKind.RightButtonPressed => Mouse.RightButtonDown,
                    PointerUpdateKind.RightButtonReleased => Mouse.RightButtonUp,
                    PointerUpdateKind.MiddleButtonPressed => Mouse.MiddleButtonDown,
                    PointerUpdateKind.MiddleButtonReleased => Mouse.MiddleButtonUp,
                    PointerUpdateKind.XButton1Pressed or PointerUpdateKind.XButton2Pressed => Mouse.XButtonDown,
                    PointerUpdateKind.XButton1Released or PointerUpdateKind.XButton2Released => Mouse.XButtonUp,
                    _ => kind == Contact.Down ? Mouse.LeftButtonDown : Mouse.LeftButtonUp
                },
                _ => Mouse.Move
            };
            if (kind == Contact.Down)
            {
                if (_click.Kind == mouse && point.Timestamp - _click.Time < GetDoubleClickTime() * 1000UL &&
                    Math.Abs(_click.Point.X - location.X) <= 4 && Math.Abs(_click.Point.Y - location.Y) <= 4)
                {
                    mouse = (Mouse)((int)mouse + 2);
                    _click = default;
                }
                else _click = (mouse, point.Timestamp, location);
            }
            var data = wheel ? unchecked((uint)p.MouseWheelDelta) :
                p.PointerUpdateKind is PointerUpdateKind.XButton1Pressed or PointerUpdateKind.XButton1Released ? 1u :
                p.PointerUpdateKind is PointerUpdateKind.XButton2Pressed or PointerUpdateKind.XButton2Released ? 2u : 0u;
            controller.SendMouseInput(mouse, keys, data, location);
        }
        else
        {
            if (touch)
            {
                var id = point.PointerId;
                if (kind == Contact.Down) _contacts[id] = point.Timestamp;
                if (kind == Contact.Update)
                {
                    if (!_contacts.TryGetValue(id, out var last)) return;
                    // XAML returns newest first, including the current point.
                    // Forward every sample immediately, without timer or frame batching.
                    var history = e.GetIntermediatePoints(_viewport);
                    for (var i = history.Count - 1; i >= 0; i--)
                    {
                        var sample = history[i];
                        if (sample.Timestamp <= last || !sample.IsInContact) continue;
                        SendContact(controller, sample, kind, scale, keys, false);
                        last = sample.Timestamp;
                    }
                    if (last < point.Timestamp) SendContact(controller, point, kind, scale, keys, false);
                    _contacts[id] = Math.Max(last, point.Timestamp);
                    e.Handled = true;
                    return;
                }
                if (kind == Contact.Up && !_contacts.Remove(id)) return;
            }
            SendContact(controller, point, kind, scale, keys, canceled);
        }
        if (kind == Contact.Up) _viewport.ReleasePointerCapture(e.Pointer);
        e.Handled = true;
    }

    private void SendContact(CoreWebView2CompositionController controller, PointerPoint point,
        Contact kind, double scale, Keys keys, bool canceled)
    {
        var touch = point.PointerDeviceType == PointerDeviceType.Touch;
        var p = point.Properties;
        var contact = point.IsInContact && kind != Contact.Up;
        var location = new Point(Math.Round(point.Position.X * scale), Math.Round(point.Position.Y * scale));
        var info = _environment!.CreateCoreWebView2PointerInfo();
        info.PointerKind = touch ? 2u : 3u; // PT_TOUCH / PT_PEN
        info.PointerId = point.PointerId;
        info.FrameId = point.FrameId;
        info.Time = (uint)(point.Timestamp / 1000);
        info.HistoryCount = 1;
        info.PixelLocation = info.PixelLocationRaw = location;
        info.KeyStates = (uint)keys;
        info.ButtonChangeKind = (int)p.PointerUpdateKind;
        // POINTER_FLAGS from winuser.h
        info.PointerFlags = (kind == Contact.Down ? 0x10001u : kind == Contact.Up ? 0x40000u : 0x20000u)
            | (p.IsInRange ? 2u : 0) | (contact ? 4u : 0)
            | ((touch ? contact : p.IsLeftButtonPressed) ? 0x10u : 0)
            | (p.IsRightButtonPressed ? 0x20u : 0) | (p.IsPrimary ? 0x2000u : 0)
            | (p.TouchConfidence ? 0x4000u : 0) | (canceled || p.IsCanceled ? 0x8000u : 0);
        if (touch)
        {
            var rect = p.ContactRect;
            info.TouchContact = info.TouchContactRaw = new Rect(
                location.X - rect.Width * scale / 2, location.Y - rect.Height * scale / 2,
                rect.Width * scale, rect.Height * scale);
            info.TouchMask = 7;
            info.TouchOrientation = (uint)p.Orientation;
            info.TouchPressure = (uint)(p.Pressure * 1024);
        }
        else
        {
            info.PenMask = 15;
            info.PenFlags = (p.IsBarrelButtonPressed ? 1u : 0) | (p.IsInverted ? 2u : 0) | (p.IsEraser ? 4u : 0);
            info.PenPressure = (uint)(p.Pressure * 1024);
            info.PenRotation = (uint)p.Twist;
            info.PenTiltX = (int)p.XTilt;
            info.PenTiltY = (int)p.YTilt;
        }
        controller.SendPointerInput(kind, info);
    }

    [System.Runtime.InteropServices.LibraryImport("user32.dll")]
    private static partial uint GetDoubleClickTime();
}
