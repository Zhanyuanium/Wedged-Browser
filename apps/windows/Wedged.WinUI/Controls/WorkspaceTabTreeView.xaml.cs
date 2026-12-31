using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Foundation;

namespace Wedged.WinUI.Controls;

/// <summary>One workspace, shared by the wide sidebar and the narrow sheet.</summary>
public sealed partial class WorkspaceTabTreeView : UserControl
{
    private readonly EdgeDissolveMask _edges;
    private readonly Visual _workspace;
    private readonly Visual _track;
    private readonly InsetClip _railClip;
    private readonly List<(SpacePaneContent Pane, Visual Visual)> _panes = [];
    private readonly Dictionary<string, (SpacePaneContent Pane, Visual Visual)> _byId = [];
    private Func<string, IReadOnlyList<ContextMenuItem>>? _contextMenuProvider;
    private AddressBarStyle _style;
    private AddressBarPosition _position;
    private ChromeInputMode _mode;
    private string _newTabAutomationId = "NewTabButton";
    private bool _showingMergedRows;
    private bool _embedded;
    private int _centerIndex;
    private float _progress;
    private int _activeIndex;

    private SpacePaneContent? ActivePane => _panes.Count > 0 ? _panes[_activeIndex].Pane : null;

    public event Action<string>? TabActivated;
    public event Action<string>? TabClosed;
    public event Action? NewTabRequested;
    public event Action<string, string>? TabContextActionInvoked;
    internal event Action<MenuFlyout>? ContextMenuCreated;
    public event Action? LayoutGeometryChanged;
    public event Action? ScrollPositionChanged;

    // Attach DragInput and TouchpadInput once, to this common ancestor of the
    // lists, pinned grids and blank areas. Mouse caption holes remain tight.
    public UIElement TabListSwipeRegion => SpacePagingClipHost;
    public float PagingStrideDip => (float)SpacePagingClipHost.ActualWidth + 12f;
    public int ActiveSpaceIndex => _activeIndex;
    public int SpaceCount => _panes.Count;
    internal bool CanPullList => ActivePane?.CanPullList == true;
    internal void PlaceList(in OnePanelGeometryFrame frame)
    {
        var motion = frame.ListMotion;
        var margin = frame.PanelPadding;
        // Keep both repeaters at a fixed measure while the rail turns. Crop
        // the far edge, translating the bottom-aligned list with its toolbar.
        if (motion.Dock == 1 && frame.VerticalColumnOpacity > 0 && motion.Rail < 1)
        {
            var dx = OnePanelGeometry.Column * frame.VerticalColumnOpacity;
            var bottom = frame.PanelBounds.Height - motion.VerticalBottom;
            var inset = (float)(margin.Bottom - bottom);
            var dy = _position == AddressBarPosition.Bottom ? -inset : 0;
            _workspace.Properties.InsertVector3("Translation", new Vector3(dx, dy, 0));
            _railClip.RightInset = dx;
            _railClip.TopInset = -dy;
            _railClip.BottomInset = inset + dy;
            margin = new Thickness(10, margin.Top, margin.Right, bottom);
            motion = motion with { Top = motion.Top + dy };
        }
        else if (_railClip.RightInset > 0)
        {
            _workspace.Properties.InsertVector3("Translation", Vector3.Zero);
            _railClip.RightInset = _railClip.TopInset = _railClip.BottomInset = 0;
        }
        if (Margin != margin) Margin = margin;
        ActivePane?.AnchorList(motion);
    }

    internal bool ScrollActiveListBy(double deltaY) => ActivePane?.ScrollActiveListBy(deltaY) == true;

    internal MergedRowScroll? GetMergedRowScroll(double workspaceTopInStage) =>
        ActivePane?.GetMergedRowScroll(workspaceTopInStage +
            SpacePagingClipHost.TransformToVisual(this).TransformPoint(default).Y);

    public WorkspaceTabTreeView()
    {
        InitializeComponent();
        ElementCompositionPreview.SetIsTranslationEnabled(this, true);
        _workspace = ElementCompositionPreview.GetElementVisual(this);
        _railClip = _workspace.Compositor.CreateInsetClip();
        _workspace.Clip = _railClip;
        ElementCompositionPreview.SetIsTranslationEnabled(SpacePagingTrack, true);
        _track = ElementCompositionPreview.GetElementVisual(SpacePagingTrack);
        _edges = new EdgeDissolveMask(PagingEdges, Orientation.Horizontal, PagingViewport);
        var clipHost = ElementCompositionPreview.GetElementVisual(SpacePagingClipHost);
        clipHost.Clip = clipHost.Compositor.CreateInsetClip();
        SpacePagingClipHost.SizeChanged += (_, _) =>
        {
            PlacePanes();
            LayoutGeometryChanged?.Invoke();
        };
    }

    public void SetContextMenuProvider(Func<string, IReadOnlyList<ContextMenuItem>> provider) =>
        _contextMenuProvider = provider;

    public void SetNewTabAutomationId(string automationId)
    {
        _newTabAutomationId = automationId;
        ActivePane?.SetNewTabAutomationId(automationId);
    }

    public void SetAddressBarPreferences(AddressBarStyle style, AddressBarPosition position)
    {
        if (style == _style && position == _position) return;
        _style = style;
        _position = position;
        foreach (var (pane, _) in _panes) pane.SetAddressBarPreferences(style, position);
        LayoutGeometryChanged?.Invoke();
    }

    public void SetInputMode(ChromeInputMode mode)
    {
        if (_mode == mode) return;
        _mode = mode;
        foreach (var (pane, _) in _panes) pane.SetInputMode(mode);
    }

    private (SpacePaneContent Pane, Visual Visual) CreatePane()
    {
        var pane = new SpacePaneContent();
        pane.SetAddressBarPreferences(_style, _position);
        pane.SetInputMode(_mode);
        pane.TabActivated += id => TabActivated?.Invoke(id);
        pane.TabClosed += id => TabClosed?.Invoke(id);
        pane.NewTabRequested += () => NewTabRequested?.Invoke();
        pane.TabRightTappedRequested += OnPaneTabRightTapped;
        pane.LayoutGeometryChanged += () =>
        {
            if (pane == ActivePane) LayoutGeometryChanged?.Invoke();
        };
        pane.ScrollPositionChanged += () =>
        {
            if (pane == ActivePane) ScrollPositionChanged?.Invoke();
        };
        SpacePagingTrack.Children.Add(pane);
        ElementCompositionPreview.SetIsTranslationEnabled(pane, true);
        return (pane, ElementCompositionPreview.GetElementVisual(pane));
    }

    public void UpdateViewModel(BrowserViewModel vm) => BindViewModel(vm);

    public void BindViewModel(BrowserViewModel vm)
    {
        // Reuse by ID so a core refresh or reorder cannot reset scroll positions.
        var spaces = vm.Spaces;
        var old = new Dictionary<string, (SpacePaneContent Pane, Visual Visual)>(_byId);
        _panes.Clear();
        _byId.Clear();
        _activeIndex = 0;
        for (var i = 0; i < spaces.Count; i++)
        {
            var space = spaces[i];
            if (space.Id == vm.ActiveSpaceId) _activeIndex = i;
            if (!old.Remove(space.Id, out var entry)) entry = CreatePane();
            _byId.Add(space.Id, entry);
            _panes.Add(entry);
        }
        foreach (var (pane, _) in old.Values) SpacePagingTrack.Children.Remove(pane);

        for (var i = 0; i < spaces.Count; i++)
        {
            var pane = _panes[i].Pane;
            var active = i == _activeIndex;
            pane.BindSpace(spaces[i], active);
            pane.SetNewTabAutomationId(active ? _newTabAutomationId : string.Empty);
        }
        PlacePanes();
        LayoutGeometryChanged?.Invoke();
    }

    public void SetContinuousSpaceProgress(float z)
    {
        _progress = z;
        if (_centerIndex != (int)MathF.Round(z)) PlacePanes();
        else TranslateTrack(PagingStrideDip);
    }

    public void ShowMergedRows(bool show, bool embedded)
    {
        if (show == _showingMergedRows && embedded == _embedded) return;
        _showingMergedRows = show;
        _embedded = embedded;
        foreach (var (pane, _) in _panes) pane.SetMergedPresentation(show || pane != ActivePane, embedded);
    }

    private void TranslateTrack(float stride)
    {
        _track.Properties.InsertVector3("Translation", new Vector3(-_progress * stride, 0, 0));
        _edges.UpdatePaging(_progress, stride);
    }

    private void PlacePanes()
    {
        var stride = PagingStrideDip;
        _centerIndex = (int)MathF.Round(_progress);
        for (var i = 0; i < _panes.Count; i++)
        {
            var (pane, visual) = _panes[i];
            var visible = i == _activeIndex || Math.Abs(i - _centerIndex) <= 1;
            var visibility = visible ? Visibility.Visible : Visibility.Collapsed;
            if (pane.Visibility != visibility) pane.Visibility = visibility;
            if (!visible) continue;
            visual.Properties.InsertVector3("Translation", new Vector3(i * stride, 0, 0));
            pane.SetMergedPresentation(_showingMergedRows || i != _activeIndex, _embedded);
        }
        TranslateTrack(stride);
    }

    public void CollectPassthroughElements(
        List<FrameworkElement> unclippedElements,
        List<FrameworkElement> scrollClippedElements,
        out FrameworkElement scrollClipContainer)
    {
        var active = ActivePane;
        scrollClipContainer = active?.ScrollClipElement ?? SpacePagingClipHost;
        active?.CollectPassthroughElements(unclippedElements, scrollClippedElements);
    }

    public Point GetStationaryOrigin(FrameworkElement element, UIElement relativeTo)
    {
        // Skip the compositor translation of the pane when computing caption
        // holes. A core notification may arrive before the last frame presents.
        if (ActivePane is { } pane && (element == pane.TabListSwipeAreaElement ||
            element == pane.ScrollClipElement || element == pane.PinRegion))
        {
            var local = element.TransformToVisual(pane).TransformPoint(default);
            return SpacePagingClipHost.TransformToVisual(relativeTo).TransformPoint(local);
        }
        return element.TransformToVisual(relativeTo).TransformPoint(default);
    }

    public bool TryGetActiveRowDockedBounds(UIElement relativeTo, out Rect rect)
    {
        rect = default;
        if (ActivePane is not { } pane || !pane.TryGetActiveRowDockedBounds(pane, out var local))
            return false;
        rect = SpacePagingClipHost.TransformToVisual(relativeTo).TransformBounds(local);
        return true;
    }

    private void OnPaneTabRightTapped(FrameworkElement target, string tabId, Point position)
    {
        if (_contextMenuProvider is null)
        {
            return;
        }

        var descriptors = _contextMenuProvider(tabId);
        if (descriptors.Count == 0)
        {
            return;
        }

        var flyout = new MenuFlyout();
        PopulateMenuItems(flyout.Items, descriptors, tabId);
        ContextMenuCreated?.Invoke(flyout);
        flyout.ShowAt(target, position);
    }

    private void PopulateMenuItems(
        IList<MenuFlyoutItemBase> targetCollection,
        IReadOnlyList<ContextMenuItem> items,
        string tabId)
    {
        foreach (var item in items)
        {
            if (item.IsSeparator)
            {
                targetCollection.Add(new MenuFlyoutSeparator());
                continue;
            }

            if (item.Children.Count > 0)
            {
                var sub = new MenuFlyoutSubItem
                {
                    Text = item.Label,
                    IsEnabled = item.IsEnabled,
                };
                if (!string.IsNullOrEmpty(item.IconGlyph))
                {
                    sub.Icon = new FontIcon { Glyph = item.IconGlyph };
                }
                PopulateMenuItems(sub.Items, item.Children, tabId);
                targetCollection.Add(sub);
                continue;
            }

            if (item.IsChecked)
            {
                var toggle = new ToggleMenuFlyoutItem
                {
                    Text = item.Label,
                    IsEnabled = item.IsEnabled,
                    IsChecked = true,
                };
                if (!string.IsNullOrEmpty(item.IconGlyph))
                {
                    toggle.Icon = new FontIcon { Glyph = item.IconGlyph };
                }
                var actionId = item.ActionId;
                toggle.Click += (_, _) => TabContextActionInvoked?.Invoke(tabId, actionId);
                targetCollection.Add(toggle);
            }
            else
            {
                var menuItem = new MenuFlyoutItem
                {
                    Text = item.Label,
                    IsEnabled = item.IsEnabled,
                };
                if (!string.IsNullOrEmpty(item.IconGlyph))
                {
                    menuItem.Icon = new FontIcon { Glyph = item.IconGlyph };
                }
                if (!string.IsNullOrEmpty(item.Accelerator))
                {
                    menuItem.KeyboardAcceleratorTextOverride = item.Accelerator;
                }
                var actionId = item.ActionId;
                menuItem.Click += (_, _) => TabContextActionInvoked?.Invoke(tabId, actionId);
                targetCollection.Add(menuItem);
            }
        }
    }
}
