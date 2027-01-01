using System.Runtime.InteropServices;
using Microsoft.UI.Xaml;
using Microsoft.UI.Input;
using Windows.Graphics;

namespace Wedged.WinUI.Controls;

public sealed partial class WindowCaptionOverlay
{
    [StructLayout(LayoutKind.Sequential)]
    private struct ScreenPoint(int x, int y)
    {
        public int X = x;
        public int Y = y;
    }

    private const int HtMaxButton = 9;
    private const int WmNcLeftDown = 0xA1;
    private nint _hwnd;
    private InputNonClientPointerSource? _nonClient;
    private RectInt32 _snapBounds;
    private bool _maxPressed;
    private ScreenPoint _maxStart;
    private SubclassProc? _hook;

    private void AttachSnap()
    {
        if (_hostWindow is null) return;
        _hwnd = WinRT.Interop.WindowNative.GetWindowHandle(_hostWindow);
        _nonClient = InputNonClientPointerSource.GetForWindowId(_hostWindow.AppWindow.Id);
        LayoutUpdated += UpdateSnapRegion;
        _hook = WindowProc;
        SetWindowSubclass(_hwnd, Marshal.GetFunctionPointerForDelegate(_hook), 1, 0);
    }

    private void DetachSnap()
    {
        LayoutUpdated -= UpdateSnapRegion;
        if (_snapBounds.Width > 0) _nonClient?.ClearRegionRects(NonClientRegionKind.Maximize);
        _snapBounds = default;
        _nonClient = null;
        if (_hook != null) RemoveWindowSubclass(_hwnd, Marshal.GetFunctionPointerForDelegate(_hook), 1);
        _hook = null;
    }

    private void UpdateSnapRegion(object? sender, object e)
    {
        if (_nonClient is null || XamlRoot is null || _root is null) return;
        if (!_settled)
        {
            if (_snapBounds.Width != 0) _nonClient.ClearRegionRects(NonClientRegionKind.Maximize);
            _snapBounds = default;
            return;
        }
        var p = MaximizeButton.TransformToVisual(_root).TransformPoint(default);
        var scale = XamlRoot.RasterizationScale;
        var bounds = new RectInt32((int)Math.Round(p.X * scale), (int)Math.Round(p.Y * scale),
            (int)Math.Round(MaximizeButton.ActualWidth * scale), (int)Math.Round(MaximizeButton.ActualHeight * scale));
        if (bounds == _snapBounds) return;
        _nonClient.SetRegionRects(NonClientRegionKind.Maximize, [bounds]);
        _snapBounds = bounds;
    }

    private void BeginNativeMove()
    {
        ReleaseCapture();
        GetCursorPos(out var cursor);
        PostMessageW(_hwnd, WmNcLeftDown, 2, (cursor.Y << 16) | (cursor.X & 0xffff));
    }

    private bool OnMaxButton(ScreenPoint screen)
    {
        if (!_settled || _root is null || XamlRoot is null) return false;
        ScreenToClient(_hwnd, ref screen);
        return screen.X >= _snapBounds.X && screen.X < _snapBounds.X + _snapBounds.Width &&
            screen.Y >= _snapBounds.Y && screen.Y < _snapBounds.Y + _snapBounds.Height;
    }

    // Report a real HTMAXBUTTON to the shell for Snap Layouts. A press
    // belongs to us until it becomes either a caption drag or a release.
    private nint WindowProc(nint hwnd, uint message, nuint w, nint l, nuint id, nuint data)
    {
        switch (message)
        {
            case 0x1A: // WM_SETTINGCHANGE
            case 0x51: // WM_INPUTLANGCHANGE
                DispatcherQueue.TryEnqueue(App.CurrentApp.RefreshLanguage);
                break;
            case 0x84 when _settled: // WM_NCHITTEST
                if (OnMaxButton(new ScreenPoint((short)l, (short)(l >> 16)))) return HtMaxButton;
                break;
            case 0xA0 when w == HtMaxButton: // WM_NCMOUSEMOVE
                _hideTimer.Stop();
                break;
            case 0x2A2: // WM_NCMOUSELEAVE
                if (!_inline && _isRevealed) ScheduleHideIfOutside(PointerLeaveGraceMs);
                break;
            case WmNcLeftDown when w == HtMaxButton:
                GetCursorPos(out _maxStart);
                _maxPressed = true;
                SetCapture(hwnd);
                return 0;
            case 0x200 when _maxPressed:
                GetCursorPos(out var p);
                if (Math.Max(Math.Abs(p.X - _maxStart.X), Math.Abs(p.Y - _maxStart.Y)) >=
                    DragThreshold * XamlRoot.RasterizationScale)
                {
                    _maxPressed = false;
                    BeginNativeMove();
                }
                return 0;
            case 0x202 when _maxPressed:
                _maxPressed = false;
                ReleaseCapture();
                GetCursorPos(out var end);
                if (OnMaxButton(end)) OnMaximizeRestoreClick(this, new RoutedEventArgs());
                return 0;
            case 0x215: // WM_CAPTURECHANGED
                _maxPressed = false;
                break;
            case 0x82: // WM_NCDESTROY
                DetachSnap();
                break;
        }
        return DefSubclassProc(hwnd, message, w, l);
    }

    private delegate nint SubclassProc(nint hwnd, uint msg, nuint w, nint l, nuint id, nuint data);
    [LibraryImport("comctl32")] private static partial int SetWindowSubclass(nint hwnd, nint hook, nuint id, nuint data);
    [LibraryImport("comctl32")] private static partial int RemoveWindowSubclass(nint hwnd, nint hook, nuint id);
    [LibraryImport("comctl32")] private static partial nint DefSubclassProc(nint hwnd, uint msg, nuint w, nint l);
    [LibraryImport("user32")] private static partial int GetCursorPos(out ScreenPoint point);
    [LibraryImport("user32")] private static partial int ClientToScreen(nint hwnd, ref ScreenPoint point);
    [LibraryImport("user32")] private static partial int ScreenToClient(nint hwnd, ref ScreenPoint point);
    [LibraryImport("user32")] private static partial nint SetCapture(nint hwnd);
    [LibraryImport("user32")] private static partial int ReleaseCapture();
    [LibraryImport("user32")] private static partial int PostMessageW(nint hwnd, uint message, nuint w, nint l);
    [LibraryImport("user32")] private static partial nint GetSystemMenu(nint hwnd, [MarshalAs(UnmanagedType.Bool)] bool revert);
    [LibraryImport("user32")] private static partial uint TrackPopupMenu(nint menu, uint flags, int x, int y, int reserved, nint hwnd, nint rect);
}
