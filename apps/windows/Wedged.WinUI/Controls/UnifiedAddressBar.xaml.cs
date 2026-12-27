using System.Numerics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.System;
using Windows.UI;
using Windows.UI.ViewManagement;

namespace Wedged.WinUI.Controls;

public sealed partial class UnifiedAddressBar : UserControl
{
    private readonly List<OmniBarDisplayItem> _items = new();
    private Func<string, IReadOnlyList<OmniBarSuggestion>>? _queryProvider;
    private FrameworkElement? _slot;
    private bool _narrow;
    private bool _compact;
    private bool _placed;
    private float _keyboardHeight;
    private InputPane? _pane;
    private AddressBarMorphAnchor _from, _current, _target;
    private Spring _flight;
    private AddressBarVisualState _state;
    private readonly SolidColorBrush _hitBrush = new(Microsoft.UI.Colors.Transparent);
    private readonly Microsoft.UI.Composition.Visual _trackVisual;
    private readonly Microsoft.UI.Composition.Visual _resultsVisual;
    private string? _lastQuery;
    private float _pagingProgress;
    private bool _paging;

    internal float PagingStride { get; private set; }
    internal Canvas InputRegion => GestureRegion;
    internal void HoldGestureRegion(bool hold) => GestureRegion.Background = hold ? _hitBrush : null;

    public event Action<OmniBarSuggestion>? SuggestionCommitted;
    public event Action<string>? RawInputCommitted;
    public event Action? Dismissed;

    internal CapsuleFace Chrome => Face;
    internal Border Surface => CurrentCapsule;
    internal Border Hero => CapsuleMorphTabContent;
    internal HardwareRoundedClipHandle? ClipHandle { get; private set; }
    internal bool CanManipulateCapsule => _narrow && !IsOpen;
    public bool IsOpen { get; private set; }

    public UnifiedAddressBar()
    {
        InitializeComponent();
        ElementCompositionPreview.SetIsTranslationEnabled(CapsulePagingTrack, true);
        _trackVisual = ElementCompositionPreview.GetElementVisual(CapsulePagingTrack);
        ElementCompositionPreview.SetIsTranslationEnabled(Results, true);
        _resultsVisual = ElementCompositionPreview.GetElementVisual(Results);
        Results.SizeChanged += (_, _) => PositionResults();
        SizeChanged += (_, _) => Retarget();
        Unloaded += (_, _) =>
        {
            CompositionTarget.Rendering -= Render;
            ClipHandle?.Dispose();
            ClipHandle = null;
            if (_pane != null)
            {
                _pane.Showing -= OnKeyboardShowing;
                _pane.Hiding -= OnKeyboardHiding;
            }
        };
    }

    internal void Attach(Window? window, Func<string, IReadOnlyList<OmniBarSuggestion>> query)
    {
        _queryProvider = query;
        ClipHandle = ResponsiveMotionController.ApplyHardwareRoundedClip(CurrentCapsule, _current.Radius);
        if (window == null) return;
        _pane = InputPaneInterop.GetForWindow(WinRT.Interop.WindowNative.GetWindowHandle(window));
        _pane.Showing += OnKeyboardShowing;
        _pane.Hiding += OnKeyboardHiding;
    }

    private void OnKeyboardShowing(InputPane sender, InputPaneVisibilityEventArgs args)
    {
        _keyboardHeight = (float)args.OccludedRect.Height;
        if (IsOpen && _narrow)
        {
            args.EnsuredFocusedElementInView = true;
            Retarget();
        }
    }

    private void OnKeyboardHiding(InputPane sender, InputPaneVisibilityEventArgs args)
    {
        _keyboardHeight = 0;
        Retarget();
    }

    internal void UpdateLayoutMode(bool narrow, bool compact, FrameworkElement slot)
    {
        if (_slot == slot && _narrow == narrow && _compact == (compact && !narrow)) return;
        _slot = slot;
        _narrow = narrow;
        _compact = compact && !narrow;
        Face.SetAutomation(narrow, _compact);
        AutomationProperties.SetAutomationId(Face, narrow ? "FloatingCapsule" : "WideAddressBar");
        AutomationProperties.SetName(Face, narrow ? "Floating Navigation Capsule" : "Address Bar");
        Retarget();
    }

    internal void Retarget()
    {
        if (_slot == null || ActualWidth <= 1 || ActualHeight <= 1) return;
        var state = _narrow
            ? IsOpen ? AddressBarVisualState.NarrowFocused : AddressBarVisualState.NarrowCapsule
            : IsOpen ? AddressBarVisualState.WideFocused : AddressBarVisualState.WideDocked;
        if (state == AddressBarVisualState.WideDocked && (_slot.ActualWidth <= 1 || _slot.ActualHeight <= 1)) return;

        var target = state == AddressBarVisualState.WideDocked
            ? AddressBarMorphAnchor.Dock(_slot, this, _compact)
            : AddressBarMorphAnchor.Floating(state, (float)ActualWidth, (float)ActualHeight, _keyboardHeight);
        if (_placed && state == _state && target == _target) return;
        if (_flight.Active && state == _state)
        {
            // Follow the window edge without restarting the breakpoint transition.
            _target = target;
            return;
        }

        var animate = _placed && (state != _state || target.Visible != _target.Visible ||
            (state == AddressBarVisualState.NarrowFocused && target.Bounds.Y != _target.Bounds.Y));
        _state = state;
        _placed = true;
        _target = target;
        if (!animate)
        {
            Place(target);
            return;
        }

        _from = _current;
        if (!_flight.Active) CompositionTarget.Rendering += Render;
        // A focused crossing travels nearly the entire window height. Give
        // that long stroke more time than the short dock and edit morphs.
        var crossing = IsOpen && _from.Edit == 1 && _from.Narrow != target.Narrow;
        _flight = new Spring(0, 1, 0, crossing ? 15f : Spring.Omega);
    }

    private void Render(object? sender, object e)
    {
        var t = _flight.Step(0.0005f);
        Place(_flight.Active ? AddressBarMorphAnchor.Lerp(_from, _target, t) : _target);
        if (!_flight.Active) CompositionTarget.Rendering -= Render;
    }

    private void Place(AddressBarMorphAnchor frame)
    {
        _current = frame;
        var b = frame.Bounds;
        var (x, y, w, h) = (b.X, b.Y, b.Z, b.W);
        Canvas.SetLeft(GestureRegion, x);
        Canvas.SetTop(GestureRegion, y);
        GestureRegion.Width = CapsulePagingTrack.Width = CurrentCapsule.Width = w;
        GestureRegion.Height = CapsulePagingTrack.Height = CurrentCapsule.Height = h;
        CurrentCapsule.CornerRadius = new CornerRadius(frame.Radius);
        ClipHandle?.UpdateCornerRadius(frame.Radius);
        CapsulePagingTrack.Opacity = frame.Visible;
        CapsulePagingTrack.Visibility = frame.Visible > 0 || IsOpen ? Visibility.Visible : Visibility.Collapsed;

        if (frame.Edit < 1) Face.SetNarrowAmount(frame.Narrow);
        Face.Opacity = Math.Clamp(1 - frame.Edit * 2.4f, 0, 1);
        Face.Visibility = frame.Edit < 1 ? Visibility.Visible : Visibility.Collapsed;
        Face.IsHitTestVisible = !IsOpen && !_compact;
        Editor.Visibility = IsOpen || frame.Edit > 0 ? Visibility.Visible : Visibility.Collapsed;
        Editor.Opacity = Math.Clamp((frame.Edit - 0.4f) / 0.6f, 0, 1);
        Editor.IsHitTestVisible = IsOpen;
        ScrimBackdrop.Opacity = frame.Edit;
        ScrimBackdrop.Visibility = Editor.Visibility;
        ScrimBackdrop.IsHitTestVisible = IsOpen;
        PositionResults();

        PagingStride = ParallaxViewportStage.Stride((float)ActualWidth);
        PrevCapsule.Width = NextCapsule.Width = w;
        Canvas.SetLeft(PrevCapsule, -PagingStride);
        Canvas.SetLeft(NextCapsule, PagingStride);
        if (_paging) PageTo(_pagingProgress);
    }

    private void PositionResults()
    {
        if (_items.Count == 0 || (!IsOpen && _current.Edit == 0))
        {
            Results.Visibility = Visibility.Collapsed;
            return;
        }

        // Keep the list measured, even through the invisible side change.
        // Only the final available space constrains the virtualizing panel.
        var above = _current.Narrow > 0.5f;
        var b = _current.Bounds;
        var layout = IsOpen ? _target : _from;
        var target = layout.Bounds;
        var space = layout.Narrow > 0.5f ? target.Y : ActualHeight - target.Y - target.W;
        var maxHeight = Math.Clamp(space - 18, 0, 342);
        if (Results.MaxHeight != maxHeight) Results.MaxHeight = maxHeight;
        if (Results.Width != target.Z) Results.Width = target.Z;
        Results.Visibility = Visibility.Visible;

        var reveal = Math.Clamp((_current.Edit - 0.45f) / 0.55f, 0, 1);
        reveal *= Math.Clamp(Math.Abs(_current.Narrow - 0.5f) * 3 - 0.5f, 0, 1);
        Results.IsHitTestVisible = IsOpen && reveal > 0.9f;
        var edge = above ? (float)Results.ActualHeight : 0;
        var anchor = above ? b.Y - 6 : b.Y + b.W + 6;
        var top = (above ? target.Y - 6 : target.Y + target.W + 6) - edge;
        if (Canvas.GetLeft(Results) != target.X) Canvas.SetLeft(Results, target.X);
        if (Canvas.GetTop(Results) != top) Canvas.SetTop(Results, top);
        _resultsVisual.CenterPoint = new Vector3(0, edge, 0);
        _resultsVisual.Opacity = reveal;
        _resultsVisual.Scale = new Vector3(b.Z / target.Z, 0.65f + 0.35f * reveal, 1);
        _resultsVisual.Properties.InsertVector3("Translation", new Vector3(
            b.X - target.X, anchor - top - edge, 0));
    }

    internal void Bind(TabNodeSnapshot? tab, SpaceSnapshot? space, AdblockSummary adblock)
    {
        Face.Bind(tab, space == null ? 0 : space.PinnedTabs.Count + space.TreeTabs.Count, adblock);
        CapsuleMorphTitleText.Text = string.IsNullOrWhiteSpace(tab?.Title) ? WedgedUiHelpers.ExtractDisplayHost(tab?.Url) : tab.Title;
        CapsuleMorphMonogramText.Text = WedgedUiHelpers.ExtractMonogram(tab?.Title, tab?.Url);
        var accent = WedgedUiHelpers.ParseHexColor(space?.AccentHex, Color.FromArgb(255, 76, 194, 255));
        Hero.Background = new SolidColorBrush(WedgedUiHelpers.WithAlpha(accent, 42));
        Hero.BorderBrush = new SolidColorBrush(WedgedUiHelpers.WithAlpha(accent, 210));
    }

    internal void PreparePaging(TabNodeSnapshot? prev, TabNodeSnapshot? next, int count, AdblockSummary adblock)
    {
        _paging = true;
        PrevFace.Bind(prev, count, adblock);
        NextFace.Bind(next, count, adblock);
        PrevCapsule.Visibility = prev == null ? Visibility.Collapsed : Visibility.Visible;
        NextCapsule.Visibility = next == null ? Visibility.Collapsed : Visibility.Visible;
    }

    internal void PageTo(float progress)
    {
        _pagingProgress = progress;
        // Also center the track if a grab interrupts the dock-to-capsule morph.
        var bounds = _current.Bounds;
        var correction = _paging ? ((float)ActualWidth - bounds.Z) / 2 - bounds.X : 0;
        _trackVisual.Properties.InsertVector3("Translation", new Vector3(progress * PagingStride + correction, 0, 0));
    }

    internal void EndPaging()
    {
        _paging = false;
        PageTo(0);
        PrevCapsule.Visibility = NextCapsule.Visibility = Visibility.Collapsed;
    }

    internal void Open(string? url)
    {
        IsOpen = true;
        _lastQuery = null;
        Retarget();
        Place(_current);
        OmniBarInput.Text = url ?? "";
        RefreshSuggestions(OmniBarInput.Text);
        DispatcherQueue.TryEnqueue(() =>
        {
            if (!IsOpen) return;
            OmniBarInput.Focus(FocusState.Programmatic);
            OmniBarInput.SelectAll();
        });
    }

    internal void Close()
    {
        if (!IsOpen) return;
        IsOpen = false;
        Retarget();
        Dismissed?.Invoke();
    }

    private void OnDismissClick(object sender, RoutedEventArgs e) => Close();

    private void OnScrimPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        Close();
        e.Handled = true;
    }

    private void OnInputTextChanged(object sender, TextChangedEventArgs e)
    {
        if (IsOpen) RefreshSuggestions(OmniBarInput.Text);
    }

    private void RefreshSuggestions(string query)
    {
        if (_lastQuery == query) return;
        _lastQuery = query;
        _items.Clear();

        if (_queryProvider is not null)
        {
            var results = _queryProvider(query);
            foreach (var suggestion in results)
            {
                _items.Add(new OmniBarDisplayItem(suggestion));
            }
        }

        var snapshot = new List<OmniBarDisplayItem>(_items);
        SuggestionsList.ItemsSource = snapshot;

        SuggestionsList.SelectedIndex = snapshot.Count > 0 ? 0 : -1;
        PositionResults();
    }

    private void OnInputPreviewKeyDown(object sender, KeyRoutedEventArgs e)
    {
        switch (e.Key)
        {
            case VirtualKey.Escape:
                Close();
                e.Handled = true;
                break;

            case VirtualKey.Down:
                if (_items.Count > 0)
                {
                    var next = (SuggestionsList.SelectedIndex + 1) % _items.Count;
                    SuggestionsList.SelectedIndex = next;
                    SuggestionsList.ScrollIntoView(SuggestionsList.SelectedItem);
                }
                e.Handled = true;
                break;

            case VirtualKey.Up:
                if (_items.Count > 0)
                {
                    var prev = SuggestionsList.SelectedIndex <= 0 ? _items.Count - 1 : SuggestionsList.SelectedIndex - 1;
                    SuggestionsList.SelectedIndex = prev;
                    SuggestionsList.ScrollIntoView(SuggestionsList.SelectedItem);
                }
                e.Handled = true;
                break;

            case VirtualKey.Enter:
                CommitSelection();
                e.Handled = true;
                break;
        }
    }

    private void OnSuggestionItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is OmniBarDisplayItem item)
        {
            Close();
            SuggestionCommitted?.Invoke(item.Suggestion);
        }
    }

    private void CommitSelection()
    {
        if (SuggestionsList.SelectedItem is OmniBarDisplayItem selected)
        {
            Close();
            SuggestionCommitted?.Invoke(selected.Suggestion);
            return;
        }

        var raw = OmniBarInput.Text.Trim();
        Close();
        if (!string.IsNullOrEmpty(raw))
        {
            RawInputCommitted?.Invoke(raw);
        }
    }
}
