using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Foundation;
using Windows.UI;

namespace Wedged.WinUI.Controls;

public sealed partial class SpaceSwitcherStrip : UserControl
{
    private readonly EdgeDissolveMask _edges;
    private readonly Visual _track;
    private readonly Visual _lens;
    private readonly SolidColorBrush _accentBrush = new();
    private bool _embedded;
    private float _fold;
    private float _lensMid;
    private float _stripHeight;
    private readonly SolidColorBrush _lensBrush = new();
    private readonly List<Button> _buttons = [];
    private IReadOnlyList<SpaceSnapshot> _spaces = Array.Empty<SpaceSnapshot>();
    private Color[] _colors = [];
    private float[] _centers = [];
    private float[] _lengths = [];
    private float _extent;
    private float _progress;
    private WheelAccumulator _wheelX;
    private WheelAccumulator _wheelY;
    private bool _compact;
    private DragInput? _drag;
    private TouchpadInput? _pad;
    private float _origin;
    private float _scrub;
    private float _direction;

    public event Action<float>? StripScrubMoved;
    public event Action<float, float>? StripScrubReleased;
    public event Action<int>? SpaceClicked;
    public event Action<int>? SpaceWheelStepped;
    public event Action? CreateSpaceRequested;

    public Orientation Orientation
    {
        get => ItemsTrack.Orientation;
        set
        {
            if (value == ItemsTrack.Orientation) return;
            ItemsTrack.Orientation = value;
            _edges.SetOrientation(value);
            UpdateSurface();
            Rebuild();
            if (IsLoaded) AttachInputs();
        }
    }

    public bool IsEmbeddedFlat
    {
        get => _embedded;
        set
        {
            if (_embedded == value) return;
            _embedded = value;
            UpdateSurface();
        }
    }

    private void UpdateSurface()
    {
        FlatSurface.Visibility = !Vertical && _embedded ? Visibility.Visible : Visibility.Collapsed;
        FloatingSurface.Visibility = !Vertical && !_embedded ? Visibility.Visible : Visibility.Collapsed;
        var blend = Vertical ? 1 : _fold;
        FloatingSurface.Opacity = FlatSurface.Opacity = 1 - blend;
        AccentIndicator.Opacity = blend;
        CentralLens.Background = blend >= 0.9f
            ? WedgedUiHelpers.TryGetThemeBrush("WedgedRowSelectedBrush", Microsoft.UI.Colors.Transparent)
            : _lensBrush;
    }

    internal void SetFold(float fold)
    {
        if (_fold == fold) return;
        _fold = fold;
        UpdateSurface();
        if (_compact != UseCompactLayout()) Rebuild();
    }

    internal void SetVerticalLens(float height, float mid)
    {
        if (_stripHeight == height && _lensMid == mid) return;
        _stripHeight = height;
        _lensMid = mid;
        Place();
    }

    private bool Vertical => Orientation == Orientation.Vertical;
    private float Length => Vertical && _stripHeight > 0 ? _stripHeight : (float)(Vertical ? ActualHeight : ActualWidth);

    public SpaceSwitcherStrip()
    {
        InitializeComponent();
        AccentIndicator.Background = _accentBrush;
        ElementCompositionPreview.SetIsTranslationEnabled(CentralLens, true);
        _lens = ElementCompositionPreview.GetElementVisual(CentralLens);
        UpdateSurface();
        ActualThemeChanged += (_, _) => UpdateSurface();
        WedgedStrings.Localize(this, () =>
        {
            AutomationProperties.SetName(NewSpaceButton, WedgedStrings.NewSpace);
            ToolTipService.SetToolTip(NewSpaceButton, WedgedStrings.NewSpace);
        });

        _edges = new EdgeDissolveMask(TrackEdges, Orientation, StripContent);
        ElementCompositionPreview.SetIsTranslationEnabled(ItemsTrack, true);
        _track = ElementCompositionPreview.GetElementVisual(ItemsTrack);
        var viewport = ElementCompositionPreview.GetElementVisual(StripViewport);
        viewport.Clip = viewport.Compositor.CreateInsetClip();
        AddHandler(PointerWheelChangedEvent, new PointerEventHandler(OnWheel), true);
        Loaded += (_, _) => AttachInputs();
        Unloaded += (_, _) => DetachInputs();
        SizeChanged += (_, _) =>
        {
            if (_compact != UseCompactLayout()) Rebuild();
            else Place();
        };
        Rebuild();
    }

    public void SetSpaces(IReadOnlyList<SpaceSnapshot> spaces)
    {
        var changed = _spaces.Count != spaces.Count;
        for (var i = 0; !changed && i < spaces.Count; i++)
        {
            var old = _spaces[i];
            var next = spaces[i];
            changed = old.Id != next.Id || old.Name != next.Name ||
                old.IconGlyph != next.IconGlyph || old.AccentHex != next.AccentHex;
        }
        _spaces = spaces;
        if (changed) Rebuild();
    }

    public void SetContinuousProgress(float spaceProgress)
    {
        _progress = spaceProgress;
        Place();
    }

    // Both orientations use identical content and pitch in the hand-off square.
    private bool UseCompactLayout() => Vertical || _fold > 0.9f || Length <= OnePanelGeometry.RailItemWidth + 0.01f;

    private TextBlock Label(string text) => new()
    {
        Text = text,
        FontSize = _compact ? 12 : 13,
        FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
        TextWrapping = TextWrapping.NoWrap,
    };

    private void Rebuild()
    {
        _compact = UseCompactLayout();
        foreach (var button in _buttons) ItemsTrack.Children.Remove(button);
        _buttons.Clear();
        var count = _spaces.Count;
        _colors = new Color[count + 1];
        _centers = new float[count + 1];
        _lengths = new float[count + 1];
        _extent = 0;

        var names = new TextBlock[count];
        var allFit = true;
        for (var i = 0; i < count; i++)
        {
            names[i] = Label(_spaces[i].Name);
            names[i].Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
            allFit &= names[i].DesiredSize.Width <= OnePanelGeometry.RailItemWidth - 6;
        }

        for (var i = 0; i < count; i++)
        {
            var space = _spaces[i];
            UIElement content = names[i];
            if (_compact && !allFit)
            {
                content = string.IsNullOrWhiteSpace(space.IconGlyph)
                    ? Label(WedgedUiHelpers.ExtractSpaceInitial(space.Name))
                    : new FontIcon { Glyph = space.IconGlyph, FontSize = 16 };
            }

            var length = Vertical ? 42f : _compact ? OnePanelGeometry.RailItemWidth
                : Math.Max(42f, (float)Math.Ceiling(names[i].DesiredSize.Width) + 26f);
            var button = new Button
            {
                Content = content,
                Style = NewSpaceButton.Style,
                Width = Vertical ? OnePanelGeometry.RailItemWidth : length,
                Height = Vertical ? length : 42,
                Padding = new Thickness(0),
                BorderThickness = new Thickness(0),
                CornerRadius = new CornerRadius(5),
                Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent),
                Tag = i,
            };
            AutomationProperties.SetName(button, space.Name);
            ToolTipService.SetToolTip(button, space.Name);
            button.Click += OnSpaceClick;
            ItemsTrack.Children.Insert(i, button);
            _buttons.Add(button);
            AddSlot(i, length, WedgedUiHelpers.ParseHexColor(space.AccentHex, Microsoft.UI.Colors.SteelBlue));
        }

        const float addLength = 42f;
        NewSpaceButton.Width = Vertical ? OnePanelGeometry.RailItemWidth : addLength;
        NewSpaceButton.Height = Vertical ? addLength : 42;
        AddSlot(count, addLength, count > 0 ? _colors[count - 1] : Microsoft.UI.Colors.SteelBlue);
        Place();
    }

    private void AddSlot(int index, float length, Color accent)
    {
        _centers[index] = _extent + length / 2;
        _lengths[index] = length;
        _colors[index] = accent;
        _extent += length;
    }

    private float CenterAt(float z)
    {
        var i = Math.Clamp((int)MathF.Floor(z), 0, _centers.Length - 1);
        var next = Math.Min(i + 1, _centers.Length - 1);
        return float.Lerp(_centers[i], _centers[next], z - i);
    }

    private void Place()
    {
        var length = Length;
        if (length <= 0) return;
        var z = Math.Clamp(_progress, 0, _spaces.Count);
        var i = (int)z;
        var j = Math.Min(i + 1, _spaces.Count);
        var size = Math.Clamp(float.Lerp(_lengths[i], _lengths[j], z - i),
            0f, Math.Max(0f, length - (_compact ? 0 : 6f)));
        var mid = Vertical && _stripHeight > 0 ? _lensMid : length / 2;
        var translation = mid - CenterAt(_progress);
        _track.Properties.InsertVector3("Translation", Vertical
            ? new Vector3(0, translation, 0)
            : new Vector3(translation, 0, 0));
        CentralLens.VerticalAlignment = Vertical ? VerticalAlignment.Top : VerticalAlignment.Center;
        CentralLens.Width = Vertical ? OnePanelGeometry.RailItemWidth : size;
        CentralLens.Height = Vertical ? size : 36 + 6 * _fold;
        _lens.Properties.InsertVector3("Translation", new Vector3(0, Vertical ? mid - size / 2 : 0, 0));
        var accent = _colors[(int)(z + 0.5f)];
        _accentBrush.Color = accent;
        _lensBrush.Color = WedgedUiHelpers.WithAlpha(accent, 96);

        for (var k = 0; k < _buttons.Count; k++)
            _buttons[k].Opacity = 0.55 + 0.45 * Math.Max(0, 1 - Math.Abs(k - z));
        NewSpaceButton.Opacity = 0.65 + 0.35 * Math.Max(0, 1 - Math.Abs(_spaces.Count - z));
        // At the hand-off square there are no neighboring items to dissolve.
        var strength = Math.Clamp((length - 42f) / 90f, 0f, 1f);
        _edges.Update(Math.Min(-translation, EdgeDissolveMask.Depth * strength),
            Math.Min(translation + _extent - length, EdgeDissolveMask.Depth * strength));
    }

    private void AttachInputs()
    {
        DetachInputs();
        var root = XamlRoot?.Content ?? this;
        _drag = new DragInput(root, [StripViewport],
            (_, dx, dy) => Vertical ? (dy >= dx ? DragAxis.Vertical : DragAxis.None)
                : (dx >= dy ? DragAxis.Horizontal : DragAxis.None),
            Begin, Move, Release, () => false, trackOnRoot: true);
        _pad = new TouchpadInput(StripViewport, Vertical, () => _drag?.IsDragging != true,
            () => DragAxis.None, Begin, Move, Release);
    }

    private void DetachInputs()
    {
        _pad?.Dispose();
        _pad = null;
        _drag?.Dispose();
        _drag = null;
    }

    private void Begin(DragAxis axis)
    {
        if (_drag?.IsDragging == true) _pad?.Cancel();
        _direction = axis == DragAxis.Vertical ? 1f : -1f;
        _scrub = Math.Clamp(_progress, 0, _spaces.Count);
        _origin = CenterAt(_scrub);
        StripScrubMoved?.Invoke(_scrub);
    }

    private void Move(float distance)
    {
        // Invert the measured center positions so a finger tracks the same
        // glyph even across a run of names of very different widths.
        var position = _origin + _direction * distance;
        var index = Array.BinarySearch(_centers, position);
        if (index >= 0) _scrub = index;
        else
        {
            var right = ~index;
            _scrub = right == 0 ? 0 : right == _centers.Length ? _spaces.Count
                : right - 1 + (position - _centers[right - 1]) / (_centers[right] - _centers[right - 1]);
        }
        StripScrubMoved?.Invoke(_scrub);
    }

    private void Release(float velocity)
    {
        var i = Math.Clamp((int)_scrub, 0, Math.Max(0, _spaces.Count - 1));
        var pitch = _spaces.Count > 0 ? _centers[i + 1] - _centers[i] : 42f;
        var speed = _direction * velocity / pitch;
        var projected = Math.Clamp(_scrub + 0.1f * speed, 0, _spaces.Count);
        var create = _scrub >= _spaces.Count - 0.5f && projected >= _spaces.Count - 0.5f;
        // The final slot is a command. Settle the pager on an existing space.
        StripScrubReleased?.Invoke(Math.Min(projected, Math.Max(0, _spaces.Count - 1)), speed);
        if (create) CreateSpaceRequested?.Invoke();
    }

    private void OnWheel(object sender, PointerRoutedEventArgs e)
    {
        if (_pad?.Interacting == true || _drag?.IsDragging == true) return;
        var properties = e.GetCurrentPoint(this).Properties;
        var horizontal = properties.IsHorizontalMouseWheel;
        ref var wheel = ref (horizontal ? ref _wheelX : ref _wheelY);
        var steps = wheel.Consume(horizontal ? properties.MouseWheelDelta : -properties.MouseWheelDelta);
        e.Handled = true;
        if (steps != 0) SpaceWheelStepped?.Invoke(steps);
    }

    private void OnSpaceClick(object sender, RoutedEventArgs e)
    {
        if (sender is Button { Tag: int index }) SpaceClicked?.Invoke(index);
    }

    private void OnCreateClick(object sender, RoutedEventArgs e) => CreateSpaceRequested?.Invoke();
}
