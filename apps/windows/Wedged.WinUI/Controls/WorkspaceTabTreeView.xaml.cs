using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Windows.System;
using Windows.UI;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Shared isomorphic Space -> Pinned Grid -> Hierarchical Vertical Tab Tree view
/// consumed identically by both Wide Mode Sidebar and Narrow Mode Pull-Up Drawer.
/// </summary>
public sealed partial class WorkspaceTabTreeView : UserControl
{
    private string _selectedNewSpaceAccent = "#4CC2FF";
    private Func<string, IReadOnlyList<ContextMenuItem>>? _contextMenuProvider;

    public event Action<string>? TabActivated;
    public event Action<string>? TabClosed;
    public event Action? NewTabRequested;
    public event Action<string>? SpaceSelected;
    public event Action<string, string>? SpaceCreated;
    public event Action<string, string>? TabContextActionInvoked;

    public UIElement SwipeGestureRegion => WorkspaceRootGrid;
    public UIElement SwipeAnimatedContent => SwipeContentPanel;

    public WorkspaceTabTreeView()
    {
        InitializeComponent();
    }

    public void SetContextMenuProvider(Func<string, IReadOnlyList<ContextMenuItem>> provider)
    {
        _contextMenuProvider = provider;
    }

    public void SetNewTabAutomationId(string automationId)
    {
        AutomationProperties.SetAutomationId(NewTabActionButton, automationId);
    }

    public void BindViewModel(BrowserViewModel vm)
    {
        var activeSpace = vm.Spaces.FirstOrDefault(s => s.Id == vm.ActiveSpaceId) ?? vm.Spaces.FirstOrDefault();
        if (activeSpace is null)
        {
            SpaceNameText.Text = "Wedged";
            SpaceTabCountText.Text = "0 tabs";
            PinnedSectionPanel.Visibility = Visibility.Collapsed;
            PinnedTabsRepeater.ItemsSource = Array.Empty<TabDisplayItem>();
            TreeTabsRepeater.ItemsSource = Array.Empty<TabDisplayItem>();
            SpacesRepeater.ItemsSource = Array.Empty<SpaceDisplayItem>();
            return;
        }

        var accent = WedgedUiHelpers.ParseHexColor(activeSpace.AccentHex, Color.FromArgb(255, 76, 194, 255));
        SpaceAccentDot.Background = new SolidColorBrush(accent);
        SpaceNameText.Text = activeSpace.Name;
        var totalTabs = activeSpace.PinnedTabs.Count + activeSpace.TreeTabs.Count;
        SpaceTabCountText.Text = totalTabs == 1 ? "1 tab" : $"{totalTabs} tabs";

        var pinnedItems = new List<TabDisplayItem>(activeSpace.PinnedTabs.Count);
        foreach (var tab in activeSpace.PinnedTabs)
        {
            pinnedItems.Add(new TabDisplayItem(tab, accent));
        }

        PinnedSectionPanel.Visibility = pinnedItems.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        PinnedTabsRepeater.ItemsSource = pinnedItems;

        var treeItems = new List<TabDisplayItem>(activeSpace.TreeTabs.Count);
        foreach (var tab in activeSpace.TreeTabs)
        {
            treeItems.Add(new TabDisplayItem(tab, accent));
        }
        TreeTabsRepeater.ItemsSource = treeItems;

        var spaceItems = new List<SpaceDisplayItem>(vm.Spaces.Count);
        foreach (var space in vm.Spaces)
        {
            spaceItems.Add(new SpaceDisplayItem(space, space.Id == activeSpace.Id));
        }
        SpacesRepeater.ItemsSource = spaceItems;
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

    private void OnSpaceButtonClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string spaceId })
        {
            SpaceSelected?.Invoke(spaceId);
        }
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
        if (_contextMenuProvider is null || sender is not FrameworkElement { Tag: string tabId } target)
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
        flyout.ShowAt(target, e.GetPosition(target));
        e.Handled = true;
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

    private void OnAccentSwatchClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string hex })
        {
            _selectedNewSpaceAccent = hex;
        }
    }

    private void OnNewSpaceInputKeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            CommitNewSpace();
            e.Handled = true;
        }
    }

    private void OnConfirmCreateSpaceClick(object sender, RoutedEventArgs e)
    {
        CommitNewSpace();
    }

    private void CommitNewSpace()
    {
        var name = NewSpaceNameInput.Text.Trim();
        if (string.IsNullOrEmpty(name))
        {
            name = "Space";
        }

        NewSpaceNameInput.Text = string.Empty;
        NewSpaceFlyout.Hide();
        SpaceCreated?.Invoke(name, _selectedNewSpaceAccent);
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
