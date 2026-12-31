using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Foundation;
using Windows.UI;

namespace Wedged.WinUI.Controls;

// A native Button captures a finger on press and can synthesize Click before
// the paging ancestor sees release. Leave touch to the tap/scroll recognizers.
public sealed partial class TabActionButton : Button
{
    private bool _allowTap;
    public event RoutedEventHandler? Invoked;

    public TabActionButton()
    {
        Click += (_, e) => Invoked?.Invoke(this, e);
        Tapped += (_, e) =>
        {
            if (e.PointerDeviceType != Microsoft.UI.Input.PointerDeviceType.Touch) return;
            if (_allowTap) Invoked?.Invoke(this, e);
            e.Handled = true;
        };
    }

    protected override void OnPointerPressed(PointerRoutedEventArgs e)
    {
        _allowTap = e.Pointer.PointerDeviceType == Microsoft.UI.Input.PointerDeviceType.Touch;
        if (!_allowTap) base.OnPointerPressed(e);
    }

    internal void CancelTap() => _allowTap = false;
}

internal readonly record struct MergedRowScroll(
    CompositionPropertySet Scroller, double RowContentY, double Gravity, double ViewportTopInStage,
    double ViewportHeight, double RowHeight, double ScrollableHeight)
{
    public void Follow(Visual visual, float x)
    {
        using var follow = visual.Compositor.CreateExpressionAnimation(
            "Vector3(barX, Clamp(viewportTop + gravity + rowTop + scroller.Translation.Y, " +
            "viewportTop, viewportTop + maxLocalY), 0)");
        follow.SetReferenceParameter("scroller", Scroller);
        follow.SetScalarParameter("barX", x);
        follow.SetScalarParameter("viewportTop", (float)ViewportTopInStage);
        follow.SetScalarParameter("gravity", (float)Gravity);
        follow.SetScalarParameter("rowTop", (float)RowContentY);
        follow.SetScalarParameter("maxLocalY", (float)Math.Max(0, ViewportHeight - RowHeight));
        visual.StartAnimation("Translation", follow);
    }
}

public sealed partial class SpacePaneContent : UserControl
{
    private readonly SpacePaneLayout _pins = new(pinned: true);
    private readonly SpacePaneLayout _rows = new(pinned: false);
    private readonly Dictionary<Grid, Button> _closeButtons = [];
    private readonly EdgeDissolveMask _listEdges;
    private readonly EdgeDissolveMask _pinEdges;
    private SpaceSnapshot? _space;
    private AddressBarStyle _style;
    private AddressBarPosition _position;
    private ChromeInputMode _mode;
    private Grid? _hoveredRow;
    private int _activeIndex = -1;
    private string? _lastActiveId;
    private CapsuleFace? _mergedFace;
    private Visual? _faceVisual;
    private MergedRowScroll? _faceScroll;
    private bool _showFace;
    private bool _embedded;
    private AddressBarLayoutFrame? _placedFrame;
    private bool _alignOnLoad = true;
    private bool _revealAfterLayout;
    private ListMotion _motion;
    private double? _anchorOffset;
    private Rect _lastMergedBounds;
    private CompositionPropertySet? _scroller;
    private double _pressY;
    private uint? _listPointer;
    internal bool CanPullList { get; private set; }

    public event Action<string>? TabActivated;
    public event Action<string>? TabClosed;
    public event Action? NewTabRequested;
    public event Action<FrameworkElement, string, Point>? TabRightTappedRequested;
    public event Action? LayoutGeometryChanged;
    public event Action? ScrollPositionChanged;

    public FrameworkElement TabListSwipeAreaElement => TabListSwipeArea;
    public FrameworkElement ScrollClipElement => TabsScrollViewer;
    internal FrameworkElement PinRegion => PinnedSection;

    public SpacePaneContent()
    {
        InitializeComponent();
        NewTabLabel.Text = WedgedStrings.NewTab;
        AutomationProperties.SetName(NewTabActionButton, WedgedStrings.NewTab);
        PinnedTabsRepeater.Layout = _pins;
        TreeTabsRepeater.Layout = _rows;
        TreeTabsRepeater.ElementPrepared += OnRowPrepared;
        TreeTabsRepeater.ElementClearing += OnRowClearing;
        _listEdges = new EdgeDissolveMask(ListEdges, Orientation.Vertical, TabsScrollViewer);
        _pinEdges = new EdgeDissolveMask(PinEdges, Orientation.Vertical, PinsScrollViewer);

        PaneRoot.SizeChanged += (_, e) => PinnedSection.MaxHeight = Math.Max(0, e.NewSize.Height * 0.45);
        PinsScrollViewer.SizeChanged += (_, e) =>
        {
            _pins.SetViewportSize(e.NewSize.Width, e.NewSize.Height);
            RefreshPinEdges();
            LayoutGeometryChanged?.Invoke();
        };
        PinsScrollViewer.ViewChanged += (_, _) => RefreshPinEdges();
        PinnedTabsRepeater.SizeChanged += (_, _) => RefreshPinEdges();
        TabsScrollViewer.SizeChanged += (_, e) =>
        {
            ListExtent.MinHeight = e.NewSize.Height;
            _rows.SetViewportSize(e.NewSize.Width, e.NewSize.Height);
            RefreshListEdges();
            LayoutGeometryChanged?.Invoke();
        };
        ListExtent.SizeChanged += (_, _) => RefreshListEdges();
        TabsScrollViewer.ViewChanged += (_, e) =>
        {
            if (e.IsIntermediate && _anchorOffset.HasValue)
                _anchorOffset = TabsScrollViewer.VerticalOffset;
            RefreshListEdges();
            ScrollPositionChanged?.Invoke();
        };
        TabListSwipeArea.SizeChanged += (_, _) => LayoutGeometryChanged?.Invoke();
        ActualThemeChanged += (_, _) => RebuildItems();
        TabsScrollViewer.Loaded += (_, _) =>
        {
            _scroller = ElementCompositionPreview.GetScrollViewerManipulationPropertySet(TabsScrollViewer);
            RefreshListEdges();
            LayoutGeometryChanged?.Invoke();
        };
        TabsScrollViewer.Unloaded += (_, _) => _scroller = null;
        PaneRoot.AddHandler(PointerPressedEvent, new PointerEventHandler(OnListPressed), true);
        PaneRoot.AddHandler(PointerMovedEvent, new PointerEventHandler(OnListMoved), true);
        LayoutUpdated += (_, _) =>
        {
            if (!IsLoaded || Visibility != Visibility.Visible) return;
            if (_revealAfterLayout && TabsScrollViewer.ViewportHeight > 0)
            {
                _revealAfterLayout = false;
                RevealActiveRow();
            }
            RefreshPinEdges();
            RefreshListEdges();
            if (_style != AddressBarStyle.Integrated) return;
            PlaceMergedRow();
            if (IsHitTestVisible && TryGetActiveRowDockedBounds(this, out var bounds) && bounds != _lastMergedBounds)
            {
                _lastMergedBounds = bounds;
                ScrollPositionChanged?.Invoke();
            }
        };
    }

    private void OnListPressed(object sender, PointerRoutedEventArgs e)
    {
        CanPullList = false;
        var y = e.GetCurrentPoint(TabsScrollViewer).Position.Y;
        _listPointer = y >= 0 && y < TabsScrollViewer.ActualHeight ? e.Pointer.PointerId : null;
        _pressY = e.GetCurrentPoint(null).Position.Y;
    }

    private void OnListMoved(object sender, PointerRoutedEventArgs e)
    {
        if (_listPointer != e.Pointer.PointerId || !e.Pointer.IsInContact) return;
        var delta = e.GetCurrentPoint(null).Position.Y - _pressY;
        var scroll = TabsScrollViewer;
        CanPullList = _position == AddressBarPosition.Bottom
            ? delta > 0 && scroll.VerticalOffset <= 0.5
            : delta < 0 && scroll.VerticalOffset >= scroll.ScrollableHeight - 0.5;
    }

    // Interpolate the content origin, not the instantaneous scroll range.
    // A list that changes from overflowing to bottom-aligned otherwise reverses
    // as the two viewport edges move. Leave native scrolling and inertia intact.
    internal void AnchorList(ListMotion motion)
    {
        if (_motion == motion) return;
        _motion = motion;
        if (motion.Moving)
            _anchorOffset ??= TabsScrollViewer.VerticalOffset;
        else
            _anchorOffset = null;
        RefreshListEdges();
    }

    private double ListOrigin(double height, double offset)
    {
        var content = TabListSwipeArea.ActualHeight;
        return content < height && _position == AddressBarPosition.Bottom
            ? height - content : -Math.Min(offset, Math.Max(0, content - height));
    }

    private double UpdateListOrigin()
    {
        var scroll = TabsScrollViewer;
        var native = ListOrigin(scroll.ActualHeight, scroll.VerticalOffset);
        var origin = native;
        if (_anchorOffset is { } offset)
        {
            var topAligned = _position == AddressBarPosition.Top;
            var count = _space?.PinnedTabs.Count ?? 0;
            var pinHeight = count == 0 ? 0 : _pins.RowTop((count + 3) / 4) - 6 + 8;
            var activeSlot = PinnedActiveSlot.Visibility == Visibility.Visible ? 52 + 8 : 0;
            double At(double top, double bottom)
            {
                var height = Math.Max(0, bottom - top);
                var pins = Math.Min(pinHeight, height * 0.45) + activeSlot;
                return top + (topAligned ? pins : 0) + ListOrigin(Math.Max(0, height - pins), offset);
            }
            var currentTop = _motion.Top + (topAligned ? PaneRoot.ActualHeight - scroll.ActualHeight : 0);
            var docked = double.Lerp(At(_motion.DockedTop, _motion.HorizontalBottom),
                At(_motion.DockedTop, _motion.VerticalBottom), _motion.Rail);
            origin = double.Lerp(At(_motion.LiftedTop, _motion.LiftedBottom), docked, _motion.Dock) - currentTop;
        }
        var translation = origin - native;
        if (ListTranslation.Y != translation) ListTranslation.Y = translation;
        return origin;
    }

    private double Gravity => _position == AddressBarPosition.Bottom
        ? Math.Max(0, TabsScrollViewer.ActualHeight - TabListSwipeArea.ActualHeight) : 0;

    internal MergedRowScroll? GetMergedRowScroll(double paneTopInStage)
    {
        var scroll = TabsScrollViewer;
        var index = _rows.MergedIndex;
        if (_scroller is null || index < 0 || _anchorOffset.HasValue || scroll.ActualHeight <= 0 ||
            PinnedActiveSlot.Visibility == Visibility.Visible) return null;

        var top = scroll.TransformToVisual(this).TransformPoint(default).Y;
        return new(_scroller, _rows.RowTop(index), Gravity, paneTopInStage + top,
            scroll.ActualHeight, _rows.RowHeight(index), scroll.ScrollableHeight);
    }

    internal bool ScrollActiveListBy(double deltaY)
    {
        var scroll = TabsScrollViewer;
        var target = Math.Clamp(scroll.VerticalOffset + deltaY, 0, scroll.ScrollableHeight);
        return target != scroll.VerticalOffset && scroll.ChangeView(null, target, null, disableAnimation: true);
    }

    private void RefreshPinEdges() =>
        _pinEdges.UpdateScroll(PinsScrollViewer.VerticalOffset, PinsScrollViewer.ScrollableHeight);

    private void RevealActiveRow(bool alignOnLoad = false)
    {
        var scroll = TabsScrollViewer;
        if (scroll.ViewportHeight <= 0) return;
        var offset = scroll.VerticalOffset;
        if (alignOnLoad)
            offset = _position == AddressBarPosition.Top ? 0 : scroll.ScrollableHeight;
        if (_activeIndex >= 0)
        {
            var top = _rows.RowTop(_activeIndex);
            var bottom = top + _rows.RowHeight(_activeIndex);
            var minOffset = Math.Clamp(bottom - scroll.ViewportHeight, 0, top);
            offset = Math.Clamp(offset, minOffset, top);
        }
        if (offset == scroll.VerticalOffset) return;
        if (_anchorOffset.HasValue) _anchorOffset = offset;
        scroll.ChangeView(null, offset, null, disableAnimation: true);
    }

    private void RefreshListEdges()
    {
        var scroll = TabsScrollViewer;
        if (_alignOnLoad && scroll.ViewportHeight > 0 && scroll.ExtentHeight > 0 && _space != null)
        {
            _alignOnLoad = false;
            RevealActiveRow(alignOnLoad: true);
        }
        var origin = UpdateListOrigin();
        var merged = _rows.MergedIndex;
        var scroller = _anchorOffset.HasValue ? null : _scroller;
        _listEdges.BindScrollManipulation(scroller, (float)scroll.ScrollableHeight,
            merged < 0 ? null : (float)(Gravity + _rows.RowTop(merged)));
        if (scroller is not null && scroll.ScrollableHeight > 0.5) return;

        var start = Math.Max(0, -origin);
        var end = Math.Max(0, TabListSwipeArea.ActualHeight + origin - scroll.ActualHeight);
        double startCut = 0, endCut = 0;
        if (_rows.MergedIndex >= 0)
        {
            var y = origin + _rows.RowTop(_rows.MergedIndex);
            var height = _rows.RowHeight(_rows.MergedIndex);
            if (y < 0)
            {
                startCut = height;
                start = -y;
            }
            else if (y + height > scroll.ActualHeight)
            {
                endCut = height;
                end = y + height - scroll.ActualHeight;
            }
        }
        _listEdges.UpdateScroll(start, start + end, startCut, endCut);
    }

    public void SetNewTabAutomationId(string automationId) =>
        AutomationProperties.SetAutomationId(NewTabActionButton, automationId);

    public void SetAddressBarPreferences(AddressBarStyle style, AddressBarPosition position)
    {
        if (_position != position)
        {
            _position = position;
            var top = position == AddressBarPosition.Top;
            var star = new GridLength(1, GridUnitType.Star);
            FirstRow.Height = top ? GridLength.Auto : star;
            LastRow.Height = top ? star : GridLength.Auto;
            Grid.SetRow(PinnedSection, top ? 0 : 2);
            Grid.SetRow(ListViewport, top ? 2 : 0);
            PinnedSection.Margin = PinnedActiveSlot.Margin = top
                ? new Thickness(0, 0, 0, 8) : new Thickness(0, 8, 0, 0);
            TabListSwipeArea.VerticalAlignment = top ? VerticalAlignment.Top : VerticalAlignment.Bottom;
            _alignOnLoad = true;
        }
        if (_style != style)
        {
            _style = style;
            RebuildItems();
        }
    }

    public void SetInputMode(ChromeInputMode mode)
    {
        if (_mode == mode) return;
        _mode = mode;
        if (mode == ChromeInputMode.Touch) _hoveredRow = null;
        foreach (var (row, button) in _closeButtons)
            UpdateCloseButton(row, button);
    }

    public void BindSpace(SpaceSnapshot? space, bool isInteractivePane)
    {
        IsHitTestVisible = isInteractivePane;
        if (!isInteractivePane && _anchorOffset.HasValue)
        {
            _anchorOffset = null;
            ListTranslation.Y = 0;
        }
        if (_space?.Id != space?.Id) _alignOnLoad = true;
        if (_space is { } old && space is not null && old.Id == space.Id &&
            old.AccentHex == space.AccentHex && SameRows(old.PinnedTabs, space.PinnedTabs) &&
            SameRows(old.TreeTabs, space.TreeTabs))
        {
            _space = space;
            return;
        }
        _space = space;
        RebuildItems();
    }

    // Losing global focus only changes the timestamp and IsActive. The pane
    // still shows its own selection, including on the return swipe.
    private bool SameRows(IReadOnlyList<TabNodeSnapshot> before, IReadOnlyList<TabNodeSnapshot> after)
    {
        if (before.Count != after.Count) return false;
        for (var i = 0; i < after.Count; i++)
        {
            var tab = after[i];
            if (tab.IsActive && tab.Id != _lastActiveId) return false;
            if (before[i] != tab && before[i] != tab with
                { IsActive = before[i].IsActive, LastActiveUnixMs = before[i].LastActiveUnixMs }) return false;
        }
        return true;
    }

    private void RebuildItems()
    {
        var space = _space;
        var previousActiveId = _lastActiveId;
        var accent = WedgedUiHelpers.ParseHexColor(space?.AccentHex, Color.FromArgb(255, 76, 194, 255));
        var pins = new List<TabDisplayItem>();
        var rows = new List<TabDisplayItem>();
        TabNodeSnapshot? active = null;
        _activeIndex = -1;
        if (space is not null)
        {
            // The bridge marks only the global active tab. Keep each outgoing
            // pane's selection when the core switches before the spring settles.
            var tabs = space.TreeTabs.Concat(space.PinnedTabs);
            active = tabs.FirstOrDefault(t => t.IsActive);
            if (active is null)
                active = tabs.FirstOrDefault(t => t.Id == _lastActiveId) ?? tabs.MaxBy(t => t.LastActiveUnixMs);
            if (active is not null) _lastActiveId = active.Id;
            foreach (var tab in space.PinnedTabs)
            {
                pins.Add(new TabDisplayItem(tab == active ? tab with { IsActive = true } : tab, accent));
            }
            foreach (var tab in space.TreeTabs)
            {
                if (tab == active) _activeIndex = rows.Count;
                rows.Add(new TabDisplayItem(tab == active ? tab with { IsActive = true } : tab,
                    accent, tab == active && _style == AddressBarStyle.Integrated));
            }
        }
        var integrated = _style == AddressBarStyle.Integrated;
        _rows.MergedIndex = integrated ? _activeIndex : -1;
        PinnedSection.Visibility = pins.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        var pinnedActive = integrated && active?.IsPinned == true;
        PinnedActiveSlot.Visibility = pinnedActive ? Visibility.Visible : Visibility.Collapsed;
        if (integrated && active is not null)
        {
            if (_mergedFace is null)
            {
                _mergedFace = new CapsuleFace { IsHitTestVisible = false };
                ElementCompositionPreview.SetIsTranslationEnabled(_mergedFace, true);
                _faceVisual = ElementCompositionPreview.GetElementVisual(_mergedFace);
            }
            _mergedFace.Visibility = Visibility.Visible;
            _mergedFace.Opacity = _showFace ? 1 : 0;
            var slot = pinnedActive ? PinnedActiveSlot : ListActiveSlot;
            if (_mergedFace.Parent != slot)
            {
                (_mergedFace.Parent as Canvas)?.Children.Remove(_mergedFace);
                slot.Children.Add(_mergedFace);
            }
            _mergedFace.Bind(active, accent);
            _placedFrame = null;
        }
        else if (_mergedFace is not null)
        {
            _faceVisual?.StopAnimation("Translation");
            _faceScroll = null;
            _mergedFace.Visibility = Visibility.Collapsed;
            (_mergedFace.Parent as Canvas)?.Children.Remove(_mergedFace);
        }
        PinnedTabsRepeater.ItemsSource = pins;
        TreeTabsRepeater.ItemsSource = rows;
        RefreshRealizedRowSlots();

        if (!IsHitTestVisible || _activeIndex < 0)
        {
            _revealAfterLayout = false;
        }
        else if (active?.Id != previousActiveId)
        {
            // ChangeView can still be limited by the old extent. Coalesce rapid
            // appends into one correction using the latest index after layout.
            _revealAfterLayout = true;
            RevealActiveRow();
        }
    }

    // Visit only realized rows. A reused element may be visible before its next prepare event.
    private void RefreshRealizedRowSlots()
    {
        var count = VisualTreeHelper.GetChildrenCount(TreeTabsRepeater);
        for (var i = 0; i < count; i++)
        {
            if (VisualTreeHelper.GetChild(TreeTabsRepeater, i) is not Grid row) continue;
            var index = TreeTabsRepeater.GetElementIndex(row);
            if (index >= 0) ApplyRowSlotState(row, index == _rows.MergedIndex);
        }
    }

    // Keep the active face measured even when the live editor covers its
    // slot. A swipe transfers ownership before the first track translation.
    internal void SetMergedPresentation(bool show, bool embedded)
    {
        _showFace = show;
        _embedded = embedded;
        if (_mergedFace is null || _mergedFace.Parent is null) return;
        _mergedFace.Opacity = show ? 1 : 0;
        PlaceMergedRow();
    }

    private void PlaceMergedRow()
    {
        if (_mergedFace?.Parent is not Canvas slot || _faceVisual is null ||
            !TryGetActiveRowDockedBounds(slot, out var bounds)) return;
        var scroll = GetMergedRowScroll(0);
        if (_faceScroll != scroll)
        {
            _faceScroll = scroll;
            if (scroll is { } row) row.Follow(_faceVisual, 0);
            else _faceVisual.StopAnimation("Translation");
        }
        if (scroll is null)
            _faceVisual.Properties.InsertVector3("Translation", new System.Numerics.Vector3(0, (float)bounds.Y, 0));
        bounds.Y = 0;
        var frame = new AddressBarLayoutFrame(bounds, 4, 0, 1, 0, _embedded, default, false);
        if (_placedFrame != frame)
        {
            _placedFrame = frame;
            _mergedFace.Place(frame, bounds.X, bounds.Width, false, _mode, overList: true);
        }
    }

    public void CollectPassthroughElements(List<FrameworkElement> unclipped, List<FrameworkElement> clipped)
    {
        if (PinnedSection.Visibility == Visibility.Visible) unclipped.Add(PinnedSection);
        clipped.Add(TabListSwipeArea);
    }

    public bool TryGetActiveRowDockedBounds(UIElement relativeTo, out Rect rect)
    {
        rect = default;
        if (PinnedActiveSlot.Visibility == Visibility.Visible)
        {
            if (PinnedActiveSlot.ActualWidth <= 0) return false;
            var pin = PinnedActiveSlot.TransformToVisual(relativeTo).TransformPoint(default);
            rect = new Rect(pin.X, pin.Y, PinnedActiveSlot.ActualWidth, 52);
            return true;
        }

        var scroll = TabsScrollViewer;
        if (_activeIndex < 0 || _space is null || scroll.ActualWidth <= 0 || scroll.ActualHeight <= 0)
            return false;
        // Layout knows the position even when virtualization recycled the row.
        // Transform only the stationary viewport. Subtract the scroll offset once.
        var point = scroll.TransformToVisual(relativeTo).TransformPoint(default);
        var indent = Math.Clamp(_space.TreeTabs[_activeIndex].Depth, 0, 5) * 16;
        var height = _rows.RowHeight(_activeIndex);
        var y = UpdateListOrigin() + _rows.RowTop(_activeIndex);
        rect = new Rect(point.X + indent, point.Y + Math.Clamp(y, 0, Math.Max(0, scroll.ActualHeight - height)),
            Math.Max(1, scroll.ActualWidth - indent), height);
        return true;
    }

    private void ApplyRowSlotState(Grid row, bool slot)
    {
        row.Opacity = slot ? 0 : 1;
        row.IsHitTestVisible = !slot;
        if (row.Children[0] is Button activate) activate.IsTabStop = !slot;
        if (_closeButtons.TryGetValue(row, out var close)) UpdateCloseButton(row, close);
    }

    private void OnRowPrepared(ItemsRepeater sender, ItemsRepeaterElementPreparedEventArgs args)
    {
        if (args.Element is not Grid row) return;
        if (row.FindName("CloseTabButton") is Button button)
        {
            _closeButtons[row] = button;
            AutomationProperties.SetName(button, WedgedStrings.CloseTab);
            ToolTipService.SetToolTip(button, WedgedStrings.CloseTab);
        }
        ApplyRowSlotState(row, args.Index == _rows.MergedIndex);
    }

    private void OnRowClearing(ItemsRepeater sender, ItemsRepeaterElementClearingEventArgs args)
    {
        if (args.Element is not Grid row) return;
        _closeButtons.Remove(row);
        if (_hoveredRow == row) _hoveredRow = null;
    }

    private void OnRowEntered(object sender, PointerRoutedEventArgs e)
    {
        if (e.Pointer.PointerDeviceType == Microsoft.UI.Input.PointerDeviceType.Touch) return;
        if (sender is Grid row && _closeButtons.TryGetValue(row, out var button))
        {
            _hoveredRow = row;
            UpdateCloseButton(row, button);
        }
    }

    private void OnRowExited(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Grid row && _closeButtons.TryGetValue(row, out var button))
        {
            if (_hoveredRow == row) _hoveredRow = null;
            UpdateCloseButton(row, button);
        }
    }

    private void UpdateCloseButton(Grid row, Button button)
    {
        var visible = row.IsHitTestVisible && (_mode == ChromeInputMode.Touch || _hoveredRow == row);
        button.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
    }

    private void OnTabClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string id }) TabActivated?.Invoke(id);
    }

    private void OnCloseTabClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string id }) TabClosed?.Invoke(id);
    }

    private void OnNewTabClick(object sender, RoutedEventArgs e) => NewTabRequested?.Invoke();

    private void OnTabRightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string id } target)
        {
            TabRightTappedRequested?.Invoke(target, id, e.GetPosition(target));
            e.Handled = true;
        }
    }
}

// Both the repeater and the offscreen docking calculation use the same row metrics.
internal sealed partial class SpacePaneLayout(bool pinned) : VirtualizingLayout
{
    private readonly List<UIElement> _visible = [];
    private readonly int _columns = pinned ? 4 : 1;
    private readonly double _gap = pinned ? 6 : 3;
    private readonly double _height = pinned ? 42 : 38;
    private double _viewportWidth = 256;
    private double _viewportHeight = 720;
    private int _first;
    private double _width;

    public int MergedIndex { get; set; } = -1;

    public double RowTop(int row) => row * (_height + _gap) + (MergedIndex >= 0 && row > MergedIndex ? 14 : 0);
    public double RowHeight(int row) => row == MergedIndex ? 52 : _height;

    public void SetViewportSize(double width, double height)
    {
        if (_viewportWidth == width && _viewportHeight == height) return;
        if (width > 0) _viewportWidth = width;
        if (height > 0) _viewportHeight = height;
        InvalidateMeasure();
    }

    protected override void OnItemsChangedCore(VirtualizingLayoutContext context, object source,
        System.Collections.Specialized.NotifyCollectionChangedEventArgs args)
    {
        foreach (var item in _visible) context.RecycleElement(item);
        _visible.Clear();
        InvalidateMeasure();
    }

    protected override Size MeasureOverride(VirtualizingLayoutContext context, Size availableSize)
    {
        var width = double.IsFinite(availableSize.Width) && availableSize.Width > 0 ? availableSize.Width : _viewportWidth;
        _width = Math.Max(0, (width + _gap) / _columns - _gap);
        var rows = (context.ItemCount + _columns - 1) / _columns;
        var rect = context.RealizationRect;
        var top = rect.Height > 0 && double.IsFinite(rect.Y) ? Math.Max(0, rect.Y) : 0;
        var height = double.IsFinite(rect.Height) ? Math.Max(_viewportHeight, rect.Height) : _viewportHeight;
        var stride = _height + _gap;
        _first = Math.Clamp((int)(top / stride) - 1, 0, Math.Max(0, rows - 1)) * _columns;
        var last = Math.Min(rows, (int)Math.Ceiling((top + height) / stride) + 1);
        var end = Math.Min(context.ItemCount, last * _columns);
        _visible.Clear();
        for (var i = _first; i < end; i++)
        {
            var item = context.GetOrCreateElementAt(i);
            item.Measure(new Size(_width, RowHeight(i / _columns)));
            _visible.Add(item);
        }
        // Include the gap before New Tab, but no extra gap after a grid of pins.
        return new Size(width, Math.Max(0, RowTop(rows) - (pinned ? _gap : 0)));
    }

    protected override Size ArrangeOverride(VirtualizingLayoutContext context, Size finalSize)
    {
        for (var i = 0; i < _visible.Count; i++)
        {
            var index = _first + i;
            var row = index / _columns;
            _visible[i].Arrange(new Rect(index % _columns * (_width + _gap), RowTop(row), _width, RowHeight(row)));
        }
        return finalSize;
    }
}
