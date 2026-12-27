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

    private readonly Dictionary<uint, double> _touchY = new();
    private (Mouse Kind, ulong Time, Point Point) _click;

    private void WireFocus(CoreWebView2CompositionController controller)
    {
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
        Listen(UIElement.PointerCanceledEvent, Contact.Up);
        Listen(UIElement.PointerWheelChangedEvent, Contact.Update, wheel: true);
    }

    private void Forward(PointerRoutedEventArgs e, Contact kind, bool wheel)
    {
        if (_active is not { } tab) return;
        var point = e.GetCurrentPoint(_viewport);
        var p = point.Properties;
        var touch = point.PointerDeviceType == PointerDeviceType.Touch;
        if (wheel && !p.IsHorizontalMouseWheel && !e.KeyModifiers.HasFlag(VirtualKeyModifiers.Control))
            PredictScroll(tab, -p.MouseWheelDelta);
        else if (touch)
        {
            if (kind == Contact.Down) _touchY[point.PointerId] = point.Position.Y;
            if (kind == Contact.Up) _touchY.Remove(point.PointerId);
            if (kind == Contact.Update && _touchY.TryGetValue(point.PointerId, out var y))
            {
                PredictScroll(tab, y - point.Position.Y);
                _touchY[point.PointerId] = point.Position.Y;
            }
        }
        if (tab.Controller is not { } controller) return;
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
                | (p.IsInRange ? 2u : 0) | (point.IsInContact ? 4u : 0)
                | (p.IsLeftButtonPressed || (touch && point.IsInContact) ? 0x10u : 0)
                | (p.IsRightButtonPressed ? 0x20u : 0) | (p.IsPrimary ? 0x2000u : 0)
                | (p.TouchConfidence ? 0x4000u : 0) | (p.IsCanceled ? 0x8000u : 0);
            if (touch)
            {
                var rect = p.ContactRect;
                info.TouchContact = info.TouchContactRaw = new Rect(rect.X * scale, rect.Y * scale, rect.Width * scale, rect.Height * scale);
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
        if (kind == Contact.Up) _viewport.ReleasePointerCapture(e.Pointer);
        e.Handled = true;
    }

    [System.Runtime.InteropServices.LibraryImport("user32.dll")]
    private static partial uint GetDoubleClickTime();

    private void PredictScroll(Tab tab, double delta)
    {
        if (delta == 0) return;
        tab.Scroll = Math.Max(0, tab.Scroll + delta);
        ActiveViewportScrollChanged?.Invoke(delta, tab.Scroll);
    }
}
