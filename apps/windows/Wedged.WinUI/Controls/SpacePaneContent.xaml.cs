using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Windows.Foundation;
using Windows.UI;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Renders a single Space's complete header, pinned grid, hierarchical vertical tab tree, and + New Tab button.
/// Instantiated 3x inside <see cref="WorkspaceTabTreeView"/> (Prev / Current / Next) for true continuous Space paging.
/// </summary>
public sealed partial class SpacePaneContent : UserControl
{
    private int _activePinnedIndex = -1;
    private int _activeTreeIndex = -1;
    private UIElement? _lastMorphHiddenRow;

    public event Action<string>? TabActivated;
    public event Action<string>? TabClosed;
    public event Action? NewTabRequested;
    public event Action<FrameworkElement, string, Point>? TabRightTappedRequested;

    /// <summary>
    /// Tight content panel wrapping ONLY actual tab items &amp; New Tab button (never empty space below).
    /// </summary>
    public FrameworkElement TabListSwipeAreaElement => TabListSwipeArea;

    public FrameworkElement ScrollClipElement => TabsScrollViewer;

    public SpacePaneContent()
    {
        InitializeComponent();
        var pins = new SpacePaneLayout(pinned: true);
        var rows = new SpacePaneLayout(pinned: false);
        PinnedTabsRepeater.Layout = pins;
        TreeTabsRepeater.Layout = rows;
        TabsScrollViewer.SizeChanged += (_, e) =>
        {
            pins.SetViewportHeight(e.NewSize.Height);
            rows.SetViewportHeight(e.NewSize.Height);
        };
    }

    public void SetNewTabAutomationId(string automationId)
    {
        AutomationProperties.SetAutomationId(NewTabActionButton, automationId);
    }

    public void BindSpace(SpaceSnapshot? space, bool isInteractivePane)
    {
        RestoreMorphRowOpacity();
        _activePinnedIndex = -1;
        _activeTreeIndex = -1;

        IsHitTestVisible = isInteractivePane;

        if (space is null)
        {
            SpaceNameText.Text = "Wedged";
            SpaceTabCountText.Text = "0 tabs";
            PinnedSectionPanel.Visibility = Visibility.Collapsed;
            PinnedTabsRepeater.ItemsSource = Array.Empty<TabDisplayItem>();
            TreeTabsRepeater.ItemsSource = Array.Empty<TabDisplayItem>();
            return;
        }

        var accent = WedgedUiHelpers.ParseHexColor(space.AccentHex, Color.FromArgb(255, 76, 194, 255));
        SpaceAccentDot.Background = new SolidColorBrush(accent);
        SpaceNameText.Text = space.Name;
        var totalTabs = space.PinnedTabs.Count + space.TreeTabs.Count;
        SpaceTabCountText.Text = totalTabs == 1 ? "1 tab" : $"{totalTabs} tabs";

        var pinnedItems = new List<TabDisplayItem>(space.PinnedTabs.Count);
        for (var i = 0; i < space.PinnedTabs.Count; i++)
        {
            var tab = space.PinnedTabs[i];
            if (tab.IsActive)
            {
                _activePinnedIndex = i;
            }
            pinnedItems.Add(new TabDisplayItem(tab, accent));
        }

        PinnedSectionPanel.Visibility = pinnedItems.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        PinnedTabsRepeater.ItemsSource = pinnedItems;

        var treeItems = new List<TabDisplayItem>(space.TreeTabs.Count);
        for (var i = 0; i < space.TreeTabs.Count; i++)
        {
            var tab = space.TreeTabs[i];
            if (tab.IsActive)
            {
                _activeTreeIndex = i;
            }
            treeItems.Add(new TabDisplayItem(tab, accent));
        }
        TreeTabsRepeater.ItemsSource = treeItems;
    }

    /// <summary>
    /// Collects the tight interactive elements inside this Space pane for NonClientRegionKind.Passthrough.
    /// Excludes all blank empty space below the tab list and the non-interactive Space header.
    /// </summary>
    public void CollectPassthroughElements(List<FrameworkElement> target)
    {
        if (TabListSwipeArea.Visibility == Visibility.Visible &&
            TabListSwipeArea.ActualWidth > 1 &&
            TabListSwipeArea.ActualHeight > 1)
        {
            target.Add(TabListSwipeArea);
        }
    }

    /// <summary>
    /// Computes the exact geometry of the currently active tab row relative to <paramref name="relativeTo"/>
    /// so the Narrow Mode floating capsule can continuously hero-morph straight into it.
    /// </summary>
    public bool TryGetActiveTabSlotRect(UIElement relativeTo, out Rect targetRect)
    {
        targetRect = default;

        FrameworkElement? activeElement = null;
        if (_activeTreeIndex >= 0)
        {
            activeElement = TreeTabsRepeater.TryGetElement(_activeTreeIndex) as FrameworkElement;
        }
        else if (_activePinnedIndex >= 0)
        {
            activeElement = PinnedTabsRepeater.TryGetElement(_activePinnedIndex) as FrameworkElement;
        }

        // Fallback to first tree item or NewTabActionButton position if repeater hasn't realized active element yet
        activeElement ??= TreeTabsRepeater.TryGetElement(0) as FrameworkElement;
        if (activeElement is not null && activeElement.ActualWidth > 1 && activeElement.ActualHeight > 1)
        {
            try
            {
                var transform = activeElement.TransformToVisual(relativeTo);
                var topLeft = transform.TransformPoint(new Point(0, 0));
                targetRect = new Rect(topLeft.X, topLeft.Y, activeElement.ActualWidth, activeElement.ActualHeight);
                return true;
            }
            catch
            {
                // Fall through to scroll viewer top estimate
            }
        }

        if (TabsScrollViewer.ActualWidth > 1)
        {
            try
            {
                var transform = TabsScrollViewer.TransformToVisual(relativeTo);
                var topLeft = transform.TransformPoint(new Point(0, 0));
                targetRect = new Rect(topLeft.X, topLeft.Y, Math.Max(TabsScrollViewer.ActualWidth - 2, 160), 38);
                return true;
            }
            catch
            {
                return false;
            }
        }

        return false;
    }

    /// <summary>
    /// Coordinates crossfade handoff opacity of the real active tab row during capsule hero morph.
    /// </summary>
    public void SetActiveRowMorphOpacity(double opacity)
    {
        UIElement? activeElement = null;
        if (_activeTreeIndex >= 0)
        {
            activeElement = TreeTabsRepeater.TryGetElement(_activeTreeIndex);
        }
        else if (_activePinnedIndex >= 0)
        {
            activeElement = PinnedTabsRepeater.TryGetElement(_activePinnedIndex);
        }

        if (_lastMorphHiddenRow is not null && _lastMorphHiddenRow != activeElement)
        {
            _lastMorphHiddenRow.Opacity = 1.0;
        }

        _lastMorphHiddenRow = activeElement;
        if (activeElement is not null)
        {
            activeElement.Opacity = Math.Clamp(opacity, 0.0, 1.0);
        }
    }

    private void RestoreMorphRowOpacity()
    {
        if (_lastMorphHiddenRow is not null)
        {
            _lastMorphHiddenRow.Opacity = 1.0;
            _lastMorphHiddenRow = null;
        }
    }

    private void OnTabTileClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string tabId })
        {
            TabActivated?.Invoke(tabId);
        }
    }

    private void OnCloseTabClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string tabId })
        {
            TabClosed?.Invoke(tabId);
        }
    }

    private void OnNewTabClick(object sender, RoutedEventArgs e)
    {
        NewTabRequested?.Invoke();
    }

    private void OnTabRowPointerEntered(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Grid row && FindCloseButton(row) is Button closeBtn)
        {
            closeBtn.Opacity = 0.85;
        }
    }

    private void OnTabRowPointerExited(object sender, PointerRoutedEventArgs e)
    {
        if (sender is Grid row && FindCloseButton(row) is Button closeBtn)
        {
            closeBtn.Opacity = 0.0;
        }
    }

    private void OnTabRightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string tabId } target)
        {
            TabRightTappedRequested?.Invoke(target, tabId, e.GetPosition(target));
            e.Handled = true;
        }
    }

    private static Button? FindCloseButton(DependencyObject root)
    {
        var count = VisualTreeHelper.GetChildrenCount(root);
        for (var i = 0; i < count; i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is Button btn && btn.Name == "CloseTabButton")
            {
                return btn;
            }
            var nested = FindCloseButton(child);
            if (nested is not null)
            {
                return nested;
            }
        }
        return null;
    }
}

// During paging even the current pane can have an empty XAML realization
// rect. Keep at least one viewport ready for the compositor, and follow the
// ScrollViewer's realization window when scrolling a long list.
internal sealed partial class SpacePaneLayout(bool pinned) : VirtualizingLayout
{
    private double _viewportHeight = 720;
    private readonly List<UIElement> _visible = new();
    private int _firstRow;
    private int _columns;
    private double _width;
    private readonly double _height = pinned ? 44 : 38;
    private readonly double _gap = pinned ? 6 : 2;

    public void SetViewportHeight(double height)
    {
        _viewportHeight = height;
        InvalidateMeasure();
    }

    protected override void OnItemsChangedCore(VirtualizingLayoutContext context, object source,
        System.Collections.Specialized.NotifyCollectionChangedEventArgs args)
    {
        // A new Space can have the same number of tabs. An index from the old
        // source must never be reused with its previous one-time bindings.
        foreach (var item in _visible) context.RecycleElement(item);
        _visible.Clear();
        InvalidateMeasure();
    }

    protected override Size MeasureOverride(VirtualizingLayoutContext context, Size availableSize)
    {
        var width = double.IsFinite(availableSize.Width) ? availableSize.Width : 0;
        _columns = pinned ? Math.Max(1, (int)((width + _gap) / (46 + _gap))) : 1;
        _width = Math.Max(0, (width + _gap) / _columns - _gap);
        var rows = (context.ItemCount + _columns - 1) / _columns;
        var rect = context.RealizationRect;
        var top = rect.Height > 0 && double.IsFinite(rect.Y) ? Math.Max(0, rect.Y) : 0;
        var height = double.IsFinite(rect.Height) ? Math.Max(_viewportHeight, rect.Height) : _viewportHeight;
        var stride = _height + _gap;
        _firstRow = Math.Clamp((int)(top / stride) - 1, 0, Math.Max(0, rows - 1));
        var lastRow = Math.Min(rows, (int)Math.Ceiling((top + height) / stride) + 1);
        var end = Math.Min(context.ItemCount, lastRow * _columns);
        _visible.Clear();
        for (var i = _firstRow * _columns; i < end; i++)
        {
            var item = context.GetOrCreateElementAt(i);
            item.Measure(new Size(_width, _height));
            _visible.Add(item);
        }
        return new Size(width, Math.Max(0, rows * (_height + _gap) - _gap));
    }

    protected override Size ArrangeOverride(VirtualizingLayoutContext context, Size finalSize)
    {
        for (var i = 0; i < _visible.Count; i++)
        {
            _visible[i].Arrange(new Rect(i % _columns * (_width + _gap),
                (_firstRow + i / _columns) * (_height + _gap), _width, _height));
        }
        return finalSize;
    }
}
