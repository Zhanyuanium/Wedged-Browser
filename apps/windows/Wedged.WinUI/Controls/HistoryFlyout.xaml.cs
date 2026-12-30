using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.System;

namespace Wedged.WinUI.Controls;

public sealed partial class HistoryFlyout : UserControl
{
    private readonly List<OmniBarDisplayItem> _all = [];
    public event Action<string>? HistoryItemSelected;

    public HistoryFlyout()
    {
        InitializeComponent();
        Heading.Text = WedgedStrings.History;
        Filter.PlaceholderText = WedgedStrings.Pick("搜索历史记录和已打开的标签页", "Search history and open tabs");
        AutomationProperties.SetName(Filter, Filter.PlaceholderText);
        var clear = WedgedStrings.Pick("清除搜索", "Clear search");
        AutomationProperties.SetName(ClearFilter, clear);
        ToolTipService.SetToolTip(ClearFilter, clear);
        AutomationProperties.SetName(Entries, Heading.Text);
        ScrollEdges.Attach(Entries, Edges);
        Refresh();
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        for (var parent = VisualTreeHelper.GetParent(this); parent != null; parent = VisualTreeHelper.GetParent(parent))
        {
            if (parent is not FlyoutPresenter presenter) continue;
            presenter.Style = (Style)Application.Current.Resources["WedgedCleanFlyoutPresenterStyle"];
            break;
        }
        Filter.Focus(FocusState.Programmatic);
    }

    /// <summary>Pass history in display order, newest first. Open tabs take priority for duplicate URLs.</summary>
    public void Bind(IEnumerable<NavigationHistoryEntry> history, IEnumerable<TabNodeSnapshot>? openTabs = null)
    {
        _all.Clear();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        void Add(string url, string title, OmniBarSuggestionKind kind)
        {
            if (WedgedUiHelpers.IsBlankOrNewTabUrl(url) || !seen.Add(url)) return;
            var label = WedgedUiHelpers.DisplayPageTitle(title, url);
            var address = WedgedUiHelpers.ExtractDisplayAddress(url);
            _all.Add(new OmniBarDisplayItem(new OmniBarSuggestion(url, kind, label, address, url, 0)));
        }
        if (openTabs != null)
            foreach (var tab in openTabs) Add(tab.Url, tab.Title, OmniBarSuggestionKind.OpenTab);
        foreach (var entry in history) Add(entry.Url, entry.Title, OmniBarSuggestionKind.History);
        Refresh();
    }

    private void OnFilterChanged(object sender, TextChangedEventArgs e) => Refresh();

    private void OnClearFilter(object sender, RoutedEventArgs e)
    {
        Filter.Text = string.Empty;
        Filter.Focus(FocusState.Programmatic);
    }

    private void OnFilterKeyDown(object sender, KeyRoutedEventArgs e)
    {
        var count = Entries.Items.Count;
        if (count == 0) return;
        var index = Entries.SelectedIndex;
        switch (e.Key)
        {
            case VirtualKey.Down:
                index = (index + 1) % count;
                break;
            case VirtualKey.Up:
                index = index <= 0 ? count - 1 : index - 1;
                break;
            case VirtualKey.Enter:
                e.Handled = true;
                OpenItem(Entries.SelectedItem ?? Entries.Items[0]);
                return;
            default:
                return;
        }
        e.Handled = true;
        Entries.SelectedIndex = index;
        Entries.ScrollIntoView(Entries.Items[index]);
    }

    private void Refresh()
    {
        var query = Filter.Text.Trim();
        var visible = _all.Where(item => item.Title.Contains(query, StringComparison.CurrentCultureIgnoreCase)
            || item.Subtitle.Contains(query, StringComparison.OrdinalIgnoreCase)
            || item.Suggestion.UrlOrAction.Contains(query, StringComparison.OrdinalIgnoreCase)).ToList();
        ClearFilter.Visibility = Filter.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        ResultCount.Text = WedgedStrings.Pick($"{visible.Count:N0} 项",
            visible.Count == 1 ? "1 item" : $"{visible.Count:N0} items");
        Entries.ItemsSource = visible;
        Entries.SelectedIndex = -1;
        EmptyState.Visibility = visible.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        if (visible.Count > 0)
        {
            Entries.ScrollIntoView(visible[0], ScrollIntoViewAlignment.Leading);
            return;
        }
        var searching = query.Length > 0;
        EmptyIcon.Glyph = searching ? "\uE721" : "\uE81C";
        EmptyTitle.Text = searching ? WedgedStrings.Pick("未找到匹配的页面", "No matching pages")
            : WedgedStrings.Pick("暂无历史记录", "No history yet");
        EmptyHint.Text = searching ? WedgedStrings.Pick("试试其他标题或网址。", "Try another title or address.")
            : WedgedStrings.Pick("访问过的页面会显示在这里。", "Pages you visit will appear here.");
    }

    private void OnItemClick(object sender, ItemClickEventArgs e) => OpenItem(e.ClickedItem);

    private void OpenItem(object value)
    {
        if (value is OmniBarDisplayItem item) HistoryItemSelected?.Invoke(item.Suggestion.UrlOrAction);
    }
}

// Place immediately after a ScrollViewer, as required by EdgeDissolveMask.
public sealed partial class ScrollEdgeOverlay : Grid
{
    public ScrollEdgeOverlay() => Loaded += OnLoaded;

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (Parent is not Panel parent) return;
        var index = parent.Children.IndexOf(this);
        if (index <= 0 || parent.Children[index - 1] is not ScrollViewer viewer) return;
        Loaded -= OnLoaded;
        ScrollEdges.Attach(viewer, this);
    }
}

// Observe the template's own viewer so ListView keeps virtualization and keyboard navigation.
internal static class ScrollEdges
{
    internal static void Attach(ListView list, Grid overlay) => Observe(list, overlay);
    internal static void Attach(ScrollViewer viewer, Grid overlay) => Observe(viewer, overlay);

    private static void Observe(Control control, Grid overlay)
    {
        EdgeDissolveMask? mask = null;
        ScrollViewer? viewer = null;
        double lastOffset = -1, lastExtent = -1;
        void Update()
        {
            if (viewer == null || mask == null) return;
            var offset = viewer.VerticalOffset;
            var extent = viewer.ScrollableHeight;
            if (offset == lastOffset && extent == lastExtent) return;
            lastOffset = offset;
            lastExtent = extent;
            mask.UpdateScroll(offset, extent);
        }
        void Changed(object? sender, ScrollViewerViewChangedEventArgs args) => Update();
        void Layout(object? sender, object args) => Update();
        void Bind(ScrollViewer found)
        {
            control.LayoutUpdated -= Retry;
            viewer = found;
            mask ??= new EdgeDissolveMask(overlay, Orientation.Vertical);
            viewer.ViewChanged += Changed;
            viewer.LayoutUpdated += Layout;
            Update();
        }
        void Retry(object? sender, object args)
        {
            if (FindViewer(control) is { } found) Bind(found);
        }
        void Start()
        {
            var found = FindViewer(control);
            if (found == null)
            {
                control.ApplyTemplate();
                found = FindViewer(control);
            }
            if (found != null) Bind(found);
            else control.LayoutUpdated += Retry;
        }
        control.Loaded += (_, _) => Start();
        control.Unloaded += (_, _) =>
        {
            control.LayoutUpdated -= Retry;
            if (viewer == null) return;
            viewer.ViewChanged -= Changed;
            viewer.LayoutUpdated -= Layout;
            viewer = null;
            lastOffset = lastExtent = -1;
        };
        if (control.IsLoaded) Start();
    }

    private static ScrollViewer? FindViewer(DependencyObject parent)
    {
        if (parent is ScrollViewer viewer) return viewer;
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(parent); i++)
            if (FindViewer(VisualTreeHelper.GetChild(parent, i)) is { } child) return child;
        return null;
    }
}
