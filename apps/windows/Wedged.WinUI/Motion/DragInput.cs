using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Controls;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

internal enum DragAxis { None, Horizontal, Vertical }

internal struct WheelAccumulator
{
    private int _remainder;

    public int Consume(int delta)
    {
        _remainder += delta;
        var steps = _remainder / 120;
        _remainder %= 120;
        return steps;
    }
}

/// <summary>
/// A press belongs to the child (usually a Button) until direction is known.
/// Only an acquired capture can interrupt a spring. All terminal events consume
/// that capture exactly once, including synchronous capture changes in WinUI.
/// </summary>
internal sealed class DragInput : IDisposable
{
    private readonly PointerEventHandler _pressedHandler;
    private readonly PointerEventHandler _movedHandler;
    private readonly PointerEventHandler _releasedHandler;
    private readonly PointerEventHandler _canceledHandler;
    private readonly UIElement _root;
    private readonly UIElement[] _regions;
    private readonly UIElement[] _trackingSurfaces;
    private readonly Func<UIElement, float, float, DragAxis> _choose;
    private readonly Action<DragAxis> _begin;
    private readonly Func<bool> _catchFlight;
    private readonly Action<float> _move;
    private readonly Action<float> _release;
    private readonly VelocityEstimator _velocity = new();
    private Pointer? _pointer;
    private UIElement? _region;
    private DependencyObject? _source;
    private Point _origin;
    private DragAxis _axis;
    private bool _transferring;

    public bool IsDragging => _axis != DragAxis.None;

    public DragInput(UIElement root, UIElement[] regions,
        Func<UIElement, float, float, DragAxis> choose, Action<DragAxis> begin,
        Action<float> move, Action<float> release, Func<bool> catchFlight, bool trackOnRoot = false)
    {
        _pressedHandler = Pressed;
        _movedHandler = Moved;
        _releasedHandler = Released;
        _canceledHandler = Canceled;
        _root = root;
        _regions = regions;
        _trackingSurfaces = trackOnRoot ? [root] : regions;
        _choose = choose;
        _begin = begin;
        _catchFlight = catchFlight;
        _move = move;
        _release = release;

        foreach (var region in regions)
            region.AddHandler(UIElement.PointerPressedEvent, _pressedHandler, true);

        // A fast first move can leave the thin handle before crossing slop.
        // Observe the stage only after a press in a registered narrow surface.
        foreach (var region in _trackingSurfaces)
        {
            region.AddHandler(UIElement.PointerMovedEvent, _movedHandler, true);
            region.AddHandler(UIElement.PointerReleasedEvent, _releasedHandler, true);
            region.AddHandler(UIElement.PointerCanceledEvent, _canceledHandler, true);
            region.AddHandler(UIElement.PointerCaptureLostEvent, _canceledHandler, true);
        }
    }

    private void Pressed(object sender, PointerRoutedEventArgs e)
    {
        var point = e.GetCurrentPoint(_root);
        if (IsDragging || !point.Properties.IsLeftButtonPressed || !point.Properties.IsPrimary)
            return;

        _pointer = e.Pointer;
        _region = (UIElement)sender;
        _source = e.OriginalSource as DependencyObject;
        _origin = point.Position;
        _velocity.Reset();
        _velocity.Record(0);
        // A fresh press catches the page before slop or a child click can
        // let the old spring finish. Resting controls keep normal tap behavior.
        if (_catchFlight() && Capture(e, DragAxis.Horizontal)) e.Handled = true;
    }

    private void Moved(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerId != _pointer?.PointerId || _region is null)
            return;

        var point = e.GetCurrentPoint(_root);
        if (!point.IsInContact)
        {
            Finish();
            return;
        }

        var dx = (float)(point.Position.X - _origin.X);
        var dy = (float)(point.Position.Y - _origin.Y);
        if (!IsDragging)
        {
            if (Math.Max(Math.Abs(dx), Math.Abs(dy)) <= 6) return;
            var axis = _choose(_region, Math.Abs(dx), Math.Abs(dy));
            if (axis == DragAxis.None)
            {
                // Yield vertical intent permanently to the native ScrollViewer.
                if (Math.Abs(dy) > 8 && Math.Abs(dx) <= Math.Abs(dy) * 1.4f)
                    Finish();
                return;
            }

            if (!Capture(e, axis)) return;
        }

        Track(dx, dy);
        e.Handled = true;
    }

    private bool Capture(PointerRoutedEventArgs e, DragAxis axis)
    {
        _transferring = true;
        try
        {
            // Buttons can synchronously raise CaptureLost during transfer.
            for (var node = _source; node != null; node = VisualTreeHelper.GetParent(node))
            {
                if (node is TabActionButton button) button.CancelTap();
                if (node is UIElement child && child.PointerCaptures?.Any(p => p.PointerId == e.Pointer.PointerId) == true)
                    child.ReleasePointerCapture(e.Pointer);
                if (node == _region) break;
            }
            // Cancel the ScrollViewer above the original row. The stationary
            // capture surface is outside both the list and pin scrollers.
            (_source as UIElement ?? _region!).CancelDirectManipulations();
            if (!_region!.CapturePointer(e.Pointer))
            {
                Finish();
                return false;
            }
        }
        finally
        {
            _transferring = false;
        }
        _axis = axis;
        _begin(axis);
        return true;
    }

    private void Track(float dx, float dy)
    {
        var distance = _axis == DragAxis.Horizontal ? dx : -dy;
        _velocity.Record(distance);
        _move(distance);
    }

    private void Released(object sender, PointerRoutedEventArgs e)
    {
        if (_pointer?.PointerId != e.Pointer.PointerId) return;
        if (IsDragging)
        {
            var p = e.GetCurrentPoint(_root).Position;
            Track((float)(p.X - _origin.X), (float)(p.Y - _origin.Y));
            e.Handled = true;
        }
        Finish(canceled: false);
    }

    private void Canceled(object sender, PointerRoutedEventArgs e)
    {
        if (_transferring || _pointer?.PointerId != e.Pointer.PointerId) return;
        Finish(canceled: true);
    }

    public void Finish(bool canceled = true)
    {
        var captured = IsDragging;
        var pointer = _pointer;
        var region = _region;
        _axis = DragAxis.None;
        _pointer = null;
        _region = null;
        _source = null;
        if (!captured) return;

        try
        {
            if (region!.PointerCaptures?.Any(p => p.PointerId == pointer!.PointerId) == true)
                region.ReleasePointerCapture(pointer!);
        }
        finally
        {
            _release(canceled ? 0 : _velocity.Speed);
        }
    }

    public void Dispose()
    {
        Finish();
        foreach (var region in _regions)
            region.RemoveHandler(UIElement.PointerPressedEvent, _pressedHandler);
        foreach (var region in _trackingSurfaces)
        {
            region.RemoveHandler(UIElement.PointerMovedEvent, _movedHandler);
            region.RemoveHandler(UIElement.PointerReleasedEvent, _releasedHandler);
            region.RemoveHandler(UIElement.PointerCanceledEvent, _canceledHandler);
            region.RemoveHandler(UIElement.PointerCaptureLostEvent, _canceledHandler);
        }
    }
}

internal sealed class VelocityEstimator
{
    private readonly Queue<(float Position, long Time)> _samples = new();

    public float Speed { get; private set; }

    public void Reset()
    {
        _samples.Clear();
        Speed = 0;
    }

    public void Record(float position)
    {
        var now = Stopwatch.GetTimestamp();
        while (_samples.TryPeek(out var oldest) && Stopwatch.GetElapsedTime(oldest.Time, now).TotalMilliseconds > 90)
            _samples.Dequeue();
        _samples.Enqueue((position, now));
        var first = _samples.Peek();
        var seconds = (float)Stopwatch.GetElapsedTime(first.Time, now).TotalSeconds;
        Speed = seconds < 0.004f ? 0 : Math.Clamp((position - first.Position) / seconds, -4500, 4500);
    }
}
