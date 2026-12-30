using System.Numerics;
using Microsoft.UI.Composition.Interactions;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;

namespace Wedged.WinUI.Motion;

/// <summary>One precision touchpad source. Touch and mouse capture stay with DragInput.</summary>
internal sealed partial class TouchpadInput : IInteractionTrackerOwner, IDisposable
{
    private readonly InteractionTracker _tracker;
    private readonly VisualInteractionSource _source;
    private readonly Func<bool> _canBegin;
    private readonly Func<DragAxis> _interrupt;
    private readonly Action<DragAxis> _begin;
    private readonly Action<float> _move;
    private readonly Action<float> _release;
    private readonly bool _vertical;
    private Vector3 _position;
    private Vector3 _origin;
    private DragAxis _axis;
    private bool _disposed;

    public bool Interacting { get; private set; }

    public TouchpadInput(UIElement region, bool vertical, Func<bool> canBegin,
        Func<DragAxis> interrupt, Action<DragAxis> begin, Action<float> move, Action<float> release)
    {
        _canBegin = canBegin;
        _interrupt = interrupt;
        _begin = begin;
        _move = move;
        _release = release;
        _vertical = vertical;

        var visual = ElementCompositionPreview.GetElementVisual(region);
        _tracker = InteractionTracker.CreateWithOwner(visual.Compositor, this);
        _tracker.MinPosition = new Vector3(-100000, vertical ? -100000 : 0, 0);
        _tracker.MaxPosition = -_tracker.MinPosition;
        _source = VisualInteractionSource.Create(visual);
        _source.ManipulationRedirectionMode = VisualInteractionSourceRedirectionMode.CapableTouchpadOnly;
        _source.IsPositionXRailsEnabled = true;
        _source.IsPositionYRailsEnabled = true;
        _source.PositionXSourceMode = InteractionSourceMode.EnabledWithInertia;
        _source.PositionYSourceMode = vertical ? InteractionSourceMode.EnabledWithInertia : InteractionSourceMode.Disabled;
        _tracker.InteractionSources.Add(_source);
    }

    public void InteractingStateEntered(InteractionTracker sender, InteractionTrackerInteractingStateEnteredArgs args)
    {
        if (_disposed || Interacting || !_canBegin()) return;
        Interacting = true;
        _origin = _position;
        // An interrupted flight already owns an axis. Otherwise wait for the first delta.
        _axis = _interrupt();
        if (_axis == DragAxis.None && !_vertical) _axis = DragAxis.Horizontal;
        if (_axis != DragAxis.None) _begin(_axis);
    }

    public void ValuesChanged(InteractionTracker sender, InteractionTrackerValuesChangedArgs args)
    {
        _position = args.Position;
        if (!Interacting) return;
        var delta = _position - _origin;
        if (_axis == DragAxis.None)
        {
            if (delta.X == 0 && delta.Y == 0) return;
            _axis = Math.Abs(delta.X) >= Math.Abs(delta.Y) ? DragAxis.Horizontal : DragAxis.Vertical;
            _begin(_axis);
            if (!Interacting) return;
        }
        // Tracker reports scroll offset in the source visual's coordinates.
        // DragInput uses positive-right for paging and positive-up for the drawer.
        _move(_axis == DragAxis.Horizontal ? -delta.X : delta.Y);
    }

    public void InertiaStateEntered(InteractionTracker sender, InteractionTrackerInertiaStateEnteredArgs args)
    {
        var velocity = args.PositionVelocityInPixelsPerSecond;
        Finish(_axis == DragAxis.Horizontal ? -velocity.X : velocity.Y);
    }

    public void IdleStateEntered(InteractionTracker sender, InteractionTrackerIdleStateEnteredArgs args)
    {
        Finish(0);
        if (!_disposed && (Math.Abs(_position.X) > 40000 || Math.Abs(_position.Y) > 40000))
            _tracker.TryUpdatePosition(Vector3.Zero);
    }

    private void Finish(float velocity)
    {
        if (!Interacting) return;
        Cancel();
        if (_axis != DragAxis.None) _release(velocity);
    }

    // Keep sampling residual inertia as the next contact's baseline. Writing
    // Position during the inertia transition can swallow a rapid re-touch.
    public void Cancel() => Interacting = false;

    public void CustomAnimationStateEntered(InteractionTracker sender, InteractionTrackerCustomAnimationStateEnteredArgs args) { }
    public void RequestIgnored(InteractionTracker sender, InteractionTrackerRequestIgnoredArgs args) { }

    public void Dispose()
    {
        _disposed = true;
        Interacting = false;
        _tracker.InteractionSources.Remove(_source);
        _source.Dispose();
        _tracker.Dispose();
    }
}
