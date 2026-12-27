using System.Numerics;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Wedged.WinUI.Contracts;
using Windows.Foundation;
using Windows.System;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Shared isomorphic Space -> Pinned Grid -> Hierarchical Vertical Tab Tree view
/// consumed identically by both Wide Mode Sidebar and Narrow Mode Pull-Up Drawer.
/// Renders a true 3-pane (Prev / Current / Next) horizontal paging stage for 1:1 continuous Space switching,
/// while strictly confining swipe gesture zones to real tab content + Spaces strip so blank sidebar space
/// acts as a native Windows 11 window drag region.
/// </summary>
public sealed partial class WorkspaceTabTreeView : UserControl
{
    private const float InterPaneGapDip = 12f;

    private string _selectedNewSpaceAccent = "#4CC2FF";
    private Func<string, IReadOnlyList<ContextMenuItem>>? _contextMenuProvider;

    private Visual? _clipHostVisual;
    private Visual? _trackVisual;
    private Visual? _prevPaneVisual;
    private Visual? _currentPaneVisual;
    private Visual? _nextPaneVisual;

    private float _paneWidth = 244f;
    private int _spaceCount;
    private string? _activeSpaceId;
    private BrowserViewModel? _deferredUpdate;
    internal bool IsPaging { get; private set; }
    internal bool ContinuingSwipe { get; set; }
    internal UIElement CatchRegion => PagingCatchRegion;

    internal void BeginPaging()
    {
        if (IsPaging) return;
        IsPaging = true;
        var list = CurrentSpacePane.TabListSwipeAreaElement;
        var clip = CurrentSpacePane.ScrollClipElement;
        var top = Math.Max(GetStationaryOrigin(list, SpacePagingClipHost).Y,
            GetStationaryOrigin(clip, SpacePagingClipHost).Y);
        PagingCatchRegion.Margin = new Thickness(0, top, 0, 0);
        PagingCatchRegion.Height = Math.Min(list.ActualHeight, clip.ActualHeight);
        PagingCatchRegion.Visibility = Visibility.Visible;
    }

    public event Action<string>? TabActivated;
    public event Action<string>? TabClosed;
    public event Action? NewTabRequested;
    public event Action<string>? SpaceSelected;
    public event Action<string, string>? SpaceCreated;
    public event Action<string, string>? TabContextActionInvoked;
    public event Action? LayoutGeometryChanged;

    /// <summary>
    /// Strict horizontal Space swipe surfaces: ONLY the actual tab list items area + Spaces indicator strip.
    /// NEVER covers blank sidebar empty space below the tab list!
    /// </summary>
    public UIElement TabListSwipeRegion => CurrentSpacePane.TabListSwipeAreaElement;
    public UIElement SpacesStripSwipeRegion => SpacesSwitcherBorder;

    // The compositor may still present the last translated frame during the
    // synchronous SwitchSpace notification. Caption holes must never follow it.
    internal Point GetStationaryOrigin(FrameworkElement element, UIElement relativeTo)
    {
        if (element == TabListSwipeRegion || element == CurrentSpacePane.ScrollClipElement)
        {
            var local = element.TransformToVisual(CurrentSpacePane).TransformPoint(default);
            return SpacePagingClipHost.TransformToVisual(relativeTo).TransformPoint(local);
        }
        return element.TransformToVisual(relativeTo).TransformPoint(default);
    }

    private float _offsetX;
    internal float PagingOffset => _offsetX;
    internal event Action? PagingReset;

    public float PagingStrideDip => _paneWidth + InterPaneGapDip;
    public bool CanPageSpaces => _spaceCount >= 2;

    public WorkspaceTabTreeView()
    {
        InitializeComponent();

        CurrentSpacePane.TabActivated += id => TabActivated?.Invoke(id);
        CurrentSpacePane.TabClosed += id => TabClosed?.Invoke(id);
        CurrentSpacePane.NewTabRequested += () => NewTabRequested?.Invoke();
        CurrentSpacePane.TabRightTappedRequested += OnPaneTabRightTapped;
        CurrentSpacePane.TabListSwipeAreaElement.SizeChanged += (_, _) => LayoutGeometryChanged?.Invoke();

        Loaded += OnLoaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        EnsurePagingVisuals();
        PositionAdjacentPanes();
    }

    private void EnsurePagingVisuals()
    {
        if (_trackVisual is not null)
        {
            return;
        }

        ElementCompositionPreview.SetIsTranslationEnabled(SpacePagingTrack, true);
        ElementCompositionPreview.SetIsTranslationEnabled(PrevSpacePane, true);
        ElementCompositionPreview.SetIsTranslationEnabled(CurrentSpacePane, true);
        ElementCompositionPreview.SetIsTranslationEnabled(NextSpacePane, true);

        _clipHostVisual = ElementCompositionPreview.GetElementVisual(SpacePagingClipHost);
        _trackVisual = ElementCompositionPreview.GetElementVisual(SpacePagingTrack);
        _prevPaneVisual = ElementCompositionPreview.GetElementVisual(PrevSpacePane);
        _currentPaneVisual = ElementCompositionPreview.GetElementVisual(CurrentSpacePane);
        _nextPaneVisual = ElementCompositionPreview.GetElementVisual(NextSpacePane);

        _clipHostVisual.Clip = _clipHostVisual.Compositor.CreateInsetClip(0f, 0f, 0f, 0f);
    }

    private void OnSpacePagingHostSizeChanged(object sender, SizeChangedEventArgs e)
    {
        if (e.NewSize.Width > 1)
        {
            _paneWidth = (float)e.NewSize.Width;
            PositionAdjacentPanes();
            ResetPagingTrackOffset();
            LayoutGeometryChanged?.Invoke();
        }
    }

    private void PositionAdjacentPanes()
    {
        EnsurePagingVisuals();
        var stride = PagingStrideDip;

        if (_prevPaneVisual is not null)
        {
            _prevPaneVisual.Properties.InsertVector3("Translation", new Vector3(-stride, 0f, 0f));
        }
        if (_currentPaneVisual is not null)
        {
            _currentPaneVisual.Properties.InsertVector3("Translation", Vector3.Zero);
        }
        if (_nextPaneVisual is not null)
        {
            _nextPaneVisual.Properties.InsertVector3("Translation", new Vector3(stride, 0f, 0f));
        }
    }

    /// <summary>
    /// Instantly re-centers the 3-pane paging track to X=0 right after BindViewModel swaps the Spaces,
    /// eliminating any visual jump or flicker.
    /// </summary>
    public void ResetPagingTrackOffset()
    {
        if (_deferredUpdate is { } latest)
        {
            BindViewModel(latest);
            return;
        }
        ClearPagingOffset();
    }

    private void ClearPagingOffset()
    {
        EnsurePagingVisuals();
        PagingReset?.Invoke();
        IsPaging = false;
        PagingCatchRegion.Visibility = Visibility.Collapsed;
        _trackVisual!.Properties.StopAnimation("Translation");
        if (SpacePagingTrack.RenderTransform is Microsoft.UI.Xaml.Media.TranslateTransform transform)
        {
            transform.X = transform.Y = 0;
        }
        SetPagingTrackOffset(0);
    }

    internal void SetPagingTrackOffset(float offset)
    {
        _offsetX = offset;
        _trackVisual?.Properties.InsertVector3("Translation", new Vector3(offset, 0, 0));
    }

    public void SetContextMenuProvider(Func<string, IReadOnlyList<ContextMenuItem>> provider)
    {
        _contextMenuProvider = provider;
    }

    public void SetNewTabAutomationId(string automationId)
    {
        CurrentSpacePane.SetNewTabAutomationId(automationId);
    }

    // Loading, history and favicon changes can arrive during a drag. Defer
    // those refreshes, but always bind a newly selected Space synchronously.
    public void UpdateViewModel(BrowserViewModel vm)
    {
        if (IsPaging && _activeSpaceId == vm.ActiveSpaceId)
        {
            _deferredUpdate = vm;
            return;
        }
        BindViewModel(vm);
    }

    public void BindViewModel(BrowserViewModel vm)
    {
        _deferredUpdate = null;
        _activeSpaceId = vm.ActiveSpaceId;
        var spaces = vm.Spaces;
        _spaceCount = spaces.Count;

        if (spaces.Count == 0)
        {
            CurrentSpacePane.BindSpace(null, isInteractivePane: true);
            PrevSpacePane.BindSpace(null, isInteractivePane: false);
            NextSpacePane.BindSpace(null, isInteractivePane: false);
            PrevSpacePane.Visibility = Visibility.Collapsed;
            NextSpacePane.Visibility = Visibility.Collapsed;
            SpacesRepeater.ItemsSource = Array.Empty<SpaceDisplayItem>();
            ClearPagingOffset();
            return;
        }

        var activeIdx = -1;
        for (var i = 0; i < spaces.Count; i++)
        {
            if (spaces[i].Id == vm.ActiveSpaceId)
            {
                activeIdx = i;
                break;
            }
        }
        if (activeIdx < 0)
        {
            activeIdx = 0;
        }

        var activeSpace = spaces[activeIdx];
        CurrentSpacePane.BindSpace(activeSpace, isInteractivePane: true);

        if (spaces.Count >= 2)
        {
            var prevSpace = spaces[(activeIdx - 1 + spaces.Count) % spaces.Count];
            var nextSpace = spaces[(activeIdx + 1) % spaces.Count];
            PrevSpacePane.BindSpace(prevSpace, isInteractivePane: false);
            NextSpacePane.BindSpace(nextSpace, isInteractivePane: false);
            PrevSpacePane.Visibility = Visibility.Visible;
            NextSpacePane.Visibility = Visibility.Visible;
        }
        else
        {
            PrevSpacePane.BindSpace(null, isInteractivePane: false);
            NextSpacePane.BindSpace(null, isInteractivePane: false);
            PrevSpacePane.Visibility = Visibility.Collapsed;
            NextSpacePane.Visibility = Visibility.Collapsed;
        }

        var spaceItems = new List<SpaceDisplayItem>(spaces.Count);
        foreach (var space in spaces)
        {
            spaceItems.Add(new SpaceDisplayItem(space, space.Id == activeSpace.Id));
        }
        SpacesRepeater.ItemsSource = spaceItems;
        // The strip has 42 DIP buttons and a 4 DIP gap. Keep the selected
        // space visible even when the horizontal gesture pages the workspace.
        var left = activeIdx * 46.0;
        var right = left + 42;
        if (left < StripViewport.HorizontalOffset || right > StripViewport.HorizontalOffset + StripViewport.ActualWidth)
            StripViewport.ScrollTo(Math.Max(0, left - (StripViewport.ActualWidth - 42) / 2), 0);

        PositionAdjacentPanes();
        if (!ContinuingSwipe) ClearPagingOffset();
        LayoutGeometryChanged?.Invoke();
    }

    /// <summary>
    /// Collects interactive Passthrough elements inside the workspace view (excluding empty space below the tab list).
    /// </summary>
    public void CollectPassthroughElements(
        List<FrameworkElement> unclippedElements,
        List<FrameworkElement> scrollClippedElements,
        out FrameworkElement scrollClipContainer)
    {
        scrollClipContainer = CurrentSpacePane.ScrollClipElement;
        CurrentSpacePane.CollectPassthroughElements(scrollClippedElements);

        if (SpacesSwitcherBorder.Visibility == Visibility.Visible &&
            SpacesSwitcherBorder.ActualWidth > 1 &&
            SpacesSwitcherBorder.ActualHeight > 1)
        {
            unclippedElements.Add(SpacesSwitcherBorder);
        }
    }

    public bool TryGetActiveTabSlotRect(UIElement relativeTo, out Rect targetRect) =>
        CurrentSpacePane.TryGetActiveTabSlotRect(relativeTo, out targetRect);

    public void SetActiveRowMorphOpacity(double opacity) =>
        CurrentSpacePane.SetActiveRowMorphOpacity(opacity);

    private void OnSpaceButtonClick(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string spaceId })
        {
            SpaceSelected?.Invoke(spaceId);
        }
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
}
