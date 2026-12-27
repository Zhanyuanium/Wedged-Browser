using System.Numerics;
using Microsoft.UI.Xaml;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

internal enum AddressBarVisualState { WideDocked, WideFocused, NarrowCapsule, NarrowFocused }

/// <summary>Root coordinates and chrome weights, sampled together on each presentation frame.</summary>
internal readonly record struct AddressBarMorphAnchor(Vector4 Bounds, float Radius, float Narrow, float Edit, float Visible)
{
    internal static AddressBarMorphAnchor Dock(FrameworkElement slot, UIElement stage, bool compact)
    {
        var p = slot.TransformToVisual(stage).TransformPoint(default);
        return new(new((float)p.X, (float)p.Y, (float)slot.ActualWidth, (float)slot.ActualHeight),
            compact ? 10 : 12, 0, 0, compact ? 0 : 1);
    }

    internal static AddressBarMorphAnchor Floating(AddressBarVisualState state, float width, float height, float keyboard)
    {
        var narrow = state != AddressBarVisualState.WideFocused;
        var edit = state != AddressBarVisualState.NarrowCapsule;
        var w = Math.Max(1, state switch
        {
            AddressBarVisualState.NarrowCapsule => Math.Min(520, width - 48),
            AddressBarVisualState.NarrowFocused => width - 24,
            _ => Math.Min(620, width - 64)
        });
        var h = narrow ? 52 : 46;
        var y = narrow ? Math.Max(0, height - 14 - h - (edit ? keyboard : 0)) : Math.Min(64, height * 0.15f);
        return new(new((width - w) / 2, y, w, h), narrow ? edit ? 16 : 26 : 14, narrow ? 1 : 0, edit ? 1 : 0, 1);
    }

    internal static AddressBarMorphAnchor Lerp(AddressBarMorphAnchor a, AddressBarMorphAnchor b, float t) =>
        new(Vector4.Lerp(a.Bounds, b.Bounds, t), float.Lerp(a.Radius, b.Radius, t),
            float.Lerp(a.Narrow, b.Narrow, t), float.Lerp(a.Edit, b.Edit, t), float.Lerp(a.Visible, b.Visible, t));
}
