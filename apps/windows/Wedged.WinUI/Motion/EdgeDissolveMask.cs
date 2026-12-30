using System.Numerics;
using Microsoft.UI;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Media;

namespace Wedged.WinUI.Motion;

/// <summary>Samples a viewport below its opacity gate. XAML retains all input and focus.</summary>
public sealed class EdgeDissolveMask
{
    public const double Depth = 24;
    private readonly Grid _overlay;
    private readonly UIElement? _target;
    private readonly CompositionVisualSurface _surface;
    private readonly CompositionLinearGradientBrush _gradient;
    private readonly SpriteVisual _sprite;
    private readonly CompositionColorGradientStop[] _stops;
    private CompositionPropertySet? _scroller;
    private CompositionPropertySet? _metrics;
    private (float Extent, float? Row, float Height) _scrollLayout;
    private Visual? _source;
    private Visual? _gate;
    private Orientation _orientation;
    private double _startFade, _endFade, _startCut, _endCut;

    public EdgeDissolveMask(Grid overlay, Orientation orientation, UIElement? targetContent = null)
    {
        _overlay = overlay;
        _target = targetContent;
        overlay.IsHitTestVisible = false;
        var compositor = ElementCompositionPreview.GetElementVisual(overlay).Compositor;
        _surface = compositor.CreateVisualSurface();
        var brush = compositor.CreateSurfaceBrush(_surface);
        _gradient = compositor.CreateLinearGradientBrush();
        _gradient.StartPoint = Vector2.Zero;
        _stops = [
            compositor.CreateColorGradientStop(0, Colors.Transparent),
            compositor.CreateColorGradientStop(0, Colors.White),
            compositor.CreateColorGradientStop(1, Colors.White),
            compositor.CreateColorGradientStop(1, Colors.Transparent)
        ];
        foreach (var stop in _stops) _gradient.ColorStops.Add(stop);
        var mask = compositor.CreateMaskBrush();
        mask.Source = brush;
        mask.Mask = _gradient;
        _sprite = compositor.CreateSpriteVisual();
        _sprite.Brush = mask;
        _sprite.IsVisible = false;
        ElementCompositionPreview.SetElementChildVisual(overlay, _sprite);
        overlay.SizeChanged += (_, _) => Refresh();
        overlay.Loaded += (_, _) => Attach();
        overlay.Unloaded += (_, _) =>
        {
            BindScrollManipulation(null, 0, null);
            ShowOriginal();
            _source = _gate = null;
        };
        SetOrientation(orientation);
        if (overlay.IsLoaded) Attach();
    }

    private void Attach()
    {
        // Explicit viewports have a dedicated wrapper. For a ListView sibling
        // the control itself gates the root of its fully applied template.
        var content = _target;
        var wrapper = (content as FrameworkElement)?.Parent as UIElement;
        if ((content is null || wrapper == _overlay.Parent) && _overlay.Parent is Panel parent)
        {
            var index = parent.Children.IndexOf(_overlay);
            if (index <= 0) return;
            wrapper = content ?? parent.Children[index - 1];
            if (wrapper is Control control) control.ApplyTemplate();
            if (VisualTreeHelper.GetChildrenCount(wrapper) == 0) return;
            content = VisualTreeHelper.GetChild(wrapper, 0) as UIElement;
        }
        if (content is null || wrapper is null || wrapper == _overlay.Parent) return;
        _source = ElementCompositionPreview.GetElementVisual(content);
        _gate = ElementCompositionPreview.GetElementVisual(wrapper);
        Refresh();
    }

    public void SetOrientation(Orientation orientation)
    {
        _orientation = orientation;
        _gradient.EndPoint = orientation == Orientation.Vertical ? Vector2.UnitY : Vector2.UnitX;
        Refresh();
    }

    public void Update(double distanceFromStart, double distanceFromEnd) =>
        SetEdges(distanceFromStart, distanceFromEnd, 0, 0);

    public void UpdateScroll(double offset, double scrollableExtent,
        double startDockedCutDip = 0, double endDockedCutDip = 0) =>
        SetEdges(offset, scrollableExtent - offset, startDockedCutDip, endDockedCutDip);

    public void BindScrollManipulation(CompositionPropertySet? scroller, float scrollableExtent,
        float? mergedActiveRowBaseY, float mergedRowHeight = 52f)
    {
        if (scrollableExtent <= 0.5f) scroller = null;
        var layout = (scrollableExtent, mergedActiveRowBaseY, mergedRowHeight);
        var changed = _scroller != scroller;
        if (!changed && (scroller is null || _scrollLayout == layout)) return;

        _scroller = scroller;
        _scrollLayout = layout;
        if (scroller is null)
        {
            foreach (var stop in _stops) stop.StopAnimation("Offset");
        }
        else
        {
            _metrics ??= _sprite.Compositor.CreatePropertySet();
            if (changed)
            {
                UpdateScrollMetrics(Math.Max(1, _overlay.ActualSize.Y));
                StartScrollAnimations(scroller, _metrics);
            }
        }
        Refresh();
    }

    private void UpdateScrollMetrics(float length)
    {
        // Precompute the offsets at which the row docks. The unmerged range
        // [0, extent] never docks. Keep each expression below the runtime limit.
        var (extent, row, height) = _scrollLayout;
        var cut = row.HasValue ? Math.Min(length, height) : 0;
        var metrics = _metrics!;
        metrics.InsertScalar("Extent", extent);
        metrics.InsertScalar("Length", length);
        metrics.InsertScalar("Top", row ?? extent);
        metrics.InsertScalar("Bottom", row.HasValue ? row.Value + height - length : 0);
        metrics.InsertScalar("Cut", cut);
        metrics.InsertScalar("Depth", Math.Min((float)Depth, length / 2));
        metrics.InsertScalar("CutDepth", Math.Min((float)Depth, (length - cut) / 2));
    }

    private void StartScrollAnimations(CompositionPropertySet scroller, CompositionPropertySet metrics)
    {
        // Translation is in DIPs and negative as content moves up. Each stop
        // reads the same manipulation sample, with no ViewChanged dependency.
        const string y = "Clamp(-scroller.Translation.Y, 0, m.Extent)";
        const string up = $"({y} - m.Top)";
        const string down = $"(m.Bottom - {y})";
        const string cutBottom = $"(({down} > 0) && ({up} <= 0))";
        const string start = $"({up} > 0 ? m.Cut : 0)";
        const string end = $"(m.Length - ({cutBottom} ? m.Cut : 0))";
        const string depth = $"((({up} > 0) || ({down} > 0)) ? m.CutDepth : m.Depth)";
        const string ft = $"Clamp(({up} > 0 ? {up} : {y}), 0, {depth})";
        // Both edges can overflow only when the row fills the viewport.
        // CutDepth is then zero, so the bottom fade needs no priority test.
        const string fb = $"Clamp(({down} > 0 ? {down} : m.Extent - {y}), 0, {depth})";

        // Coincident outer stops leave white on the interior side at rest.
        // A nonzero cut extends the outer transparent color up to the row edge.
        _stops[0].Color = _stops[3].Color = Colors.Transparent;
        Animate(0, start);
        Animate(1, $"({start} + {ft})");
        Animate(2, $"({end} - {fb})");
        Animate(3, end);

        void Animate(int index, string offset)
        {
            using var expression = _sprite.Compositor.CreateExpressionAnimation($"{offset} / m.Length");
            expression.SetReferenceParameter("scroller", scroller);
            expression.SetReferenceParameter("m", metrics);
            _stops[index].StartAnimation("Offset", expression);
        }
    }

    public void UpdatePaging(float progress, float strideDip)
    {
        var fraction = MathF.Abs(progress - MathF.Round(progress));
        var distance = fraction <= 0.005f ? 0f : fraction * strideDip;
        Update(distance, distance);
    }

    private void SetEdges(double start, double end, double startCut, double endCut)
    {
        var ft = Math.Clamp(start, 0, Depth);
        var fb = Math.Clamp(end, 0, Depth);
        if ((_startFade, _endFade, _startCut, _endCut) == (ft, fb, startCut, endCut)) return;
        (_startFade, _endFade, _startCut, _endCut) = (ft, fb, startCut, endCut);
        Refresh();
    }

    private void ShowOriginal()
    {
        if (_gate is not null) _gate.Opacity = 1;
        _sprite.IsVisible = false;
        _surface.SourceVisual = null;
    }

    private void Refresh()
    {
        if (_gate is null || _source is null) return;
        var size = _overlay.ActualSize;
        if (size.X > 0 && size.Y > 0 && _sprite.Size != size)
            _surface.SourceSize = _sprite.Size = size;
        if (_scroller is not null && size.X > 0 && size.Y > 0)
        {
            UpdateScrollMetrics(size.Y);
            _sprite.Opacity = 1;
            ShowMasked();
            return;
        }
        if (size.X <= 0 || size.Y <= 0 ||
            (_startFade <= 0.5 && _endFade <= 0.5 && _startCut <= 0.5 && _endCut <= 0.5))
        {
            ShowOriginal();
            return;
        }

        var length = _orientation == Orientation.Vertical ? size.Y : size.X;
        var start = Math.Clamp(_startCut, 0, length);
        var end = Math.Clamp(length - _endCut, start, length);
        var scale = Math.Min(1, (end - start) / Math.Max(1, _startFade + _endFade));
        _stops[0].Offset = (float)(start / length);
        _stops[1].Offset = (float)((start + scale * _startFade) / length);
        _stops[2].Offset = (float)((end - scale * _endFade) / length);
        _stops[3].Offset = (float)(end / length);
        _stops[0].Color = start == 0 && _startFade == 0 ? Colors.White : Colors.Transparent;
        _stops[3].Color = end == length && _endFade == 0 ? Colors.White : Colors.Transparent;
        _sprite.Opacity = end > start ? 1 : 0;
        ShowMasked();
    }

    private void ShowMasked()
    {
        if (!_sprite.IsVisible && _gate is not null)
        {
            _surface.SourceVisual = _source;
            _gate.Opacity = 0;
            _sprite.IsVisible = true;
        }
    }
}
