using System.Numerics;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.Foundation;
using Windows.System;
using Windows.UI;
using Windows.UI.ViewManagement;

namespace Wedged.WinUI.Controls;

public sealed partial class UnifiedAddressBar : UserControl
{
    private const double Gap = 8;
    private readonly List<OmniBarDisplayItem> _items = [];
    private readonly List<TabNodeSnapshot?> _sequence = [];
    private float _addressTextWidth;
    private float _evenShadowZ = 14f;
    private float _oddShadowZ = 14f;
    private readonly Microsoft.UI.Composition.Visual _resultsVisual;
    private readonly Microsoft.UI.Composition.Visual _gestureVisual;
    private Func<string, IReadOnlyList<OmniBarSuggestion>>? _queryProvider;
    private InputPane? _pane;
    private AddressBarLayoutFrame _frame;
    private (MergedRowScroll Scroll, float X)? _scrollBinding;
    private Color _accent;
    private string _initial = string.Empty;
    private string? _lastQuery;
    private bool _held;

    public Canvas InputRegion => GestureRegion;
    public FrameworkElement Surface => Slot;
    public bool IsOpen { get; private set; }
    public int ActiveIndex { get; private set; }
    public int SwipeCount => _sequence.Count;
    public double KeyboardHeightDip { get; private set; }
    public float DesiredSuggestionsHeight => _items.Count == 0 ? 0f : Math.Min(264f, _items.Count * 48f + 12f);

    public event Action? EditRequested;
    public event Action? ReloadOrStopRequested;
    public event Action? ActiveTabCloseRequested;
    public event Action<FrameworkElement, Point?>? PageMenuRequested;
    public event Action<double>? KeyboardHeightChanged;
    public event Action? SuggestionsChanged;
    public event Action<OmniBarSuggestion>? SuggestionCommitted;
    public event Action<string>? RawInputCommitted;
    public event Action? Dismissed;

    public UnifiedAddressBar()
    {
        InitializeComponent();
        Editor.Opacity = 0;
        ScrollEdges.Attach(SuggestionsList, SuggestionEdges);
        foreach (var face in new[] { EvenFace, OddFace })
        {
            face.ReloadRequested += () => ReloadOrStopRequested?.Invoke();
            face.CloseRequested += () => ActiveTabCloseRequested?.Invoke();
        }
        ElementCompositionPreview.SetIsTranslationEnabled(GestureRegion, true);
        _gestureVisual = ElementCompositionPreview.GetElementVisual(GestureRegion);
        ElementCompositionPreview.SetIsTranslationEnabled(Results, true);
        _resultsVisual = ElementCompositionPreview.GetElementVisual(Results);
        WedgedStrings.Localize(this, () =>
        {
            OmniBarInput.PlaceholderText = WedgedStrings.SearchOrEnterAddress;
            AutomationProperties.SetName(OmniBarInput, WedgedStrings.SearchOrEnterAddress);
            AutomationProperties.SetName(ClearOrCancel, WedgedStrings.ClearOrCancel);
            ToolTipService.SetToolTip(ClearOrCancel, WedgedStrings.ClearOrCancel);
        });
        OmniBarInput.Loaded += (_, _) =>
        {
            // Keep the native IME/text template but reserve the single trailing
            // action for our clear/cancel button in both focus states.
            if (VisualTreeHelper.GetChildrenCount(OmniBarInput) > 0 &&
                VisualTreeHelper.GetChild(OmniBarInput, 0) is FrameworkElement root &&
                root.FindName("DeleteButton") is Button delete)
                delete.MaxWidth = 0;
        };
        Loaded += (_, _) =>
        {
            if (RemeasureActiveAddressWidth())
            {
                SuggestionsChanged?.Invoke();
            }
        };
        Unloaded += (_, _) =>
        {
            DetachPane();
            StopFollowingRow();
        };
    }

    public void Attach(Window? window, Func<string, IReadOnlyList<OmniBarSuggestion>> query)
    {
        _queryProvider = query;
        DetachPane();
        if (window is null) return;
        _pane = InputPaneInterop.GetForWindow(WinRT.Interop.WindowNative.GetWindowHandle(window));
        _pane.Showing += OnKeyboardShowing;
        _pane.Hiding += OnKeyboardHiding;
        SetKeyboardHeight(_pane.OccludedRect.Height);
    }

    private void DetachPane()
    {
        if (_pane is null) return;
        _pane.Showing -= OnKeyboardShowing;
        _pane.Hiding -= OnKeyboardHiding;
        _pane = null;
    }

    private void OnKeyboardShowing(InputPane sender, InputPaneVisibilityEventArgs args)
    {
        if (IsOpen && KeyboardHeightChanged is not null) args.EnsuredFocusedElementInView = true;
        SetKeyboardHeight(args.OccludedRect.Height);
    }

    private void OnKeyboardHiding(InputPane sender, InputPaneVisibilityEventArgs args) => SetKeyboardHeight(0);

    private void SetKeyboardHeight(double height)
    {
        if (KeyboardHeightDip == height) return;
        KeyboardHeightDip = height;
        KeyboardHeightChanged?.Invoke(height);
    }

    /// <summary>Normalize once per snapshot. Only the active pin precedes the ordered tree.</summary>
    public void BindSwipeSequence(SpaceSnapshot? space, string? activeId, Color spaceAccent)
    {
        _accent = spaceAccent;
        _sequence.Clear();
        if (space is not null)
        {
            var pin = space.PinnedTabs.FirstOrDefault(t => t.Id == activeId);
            if (pin is not null) _sequence.Add(pin);
            _sequence.AddRange(space.TreeTabs);
        }
        _sequence.Add(null);
        ActiveIndex = FindSwipeIndex(activeId);
        if (ActiveIndex < 0) ActiveIndex = _sequence.Count - 1;
        RemeasureActiveAddressWidth();
    }

    private bool RemeasureActiveAddressWidth()
    {
        if (_sequence.Count == 0 || (uint)ActiveIndex >= (uint)_sequence.Count) return false;
        var text = CapsuleFace.DisplayAddress(_sequence[ActiveIndex]);
        AddressMeasureText.Text = text;
        AddressMeasureText.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
        var measured = (float)Math.Ceiling(AddressMeasureText.DesiredSize.Width);
        AutomationProperties.SetName(GestureRegion, text);
        if (Math.Abs(measured - _addressTextWidth) < 0.5f) return false;
        _addressTextWidth = measured;
        return true;
    }

    internal TabNodeSnapshot? SwipeTabAt(int index) =>
        (uint)index < _sequence.Count ? _sequence[index] : null;

    internal int FindSwipeIndex(string? id) => _sequence.FindIndex(t => t?.Id == id);

    public float CurrentAddressTextWidth => _addressTextWidth;

    internal void MoveMergedRow(Rect row, MergedRowScroll? scroll)
    {
        _frame = _frame with { SlotBounds = row };
        PositionGestureRegion((float)row.X, (float)row.Y, scroll);
    }

    private void StopFollowingRow()
    {
        if (_scrollBinding is null) return;
        _gestureVisual.StopAnimation("Translation");
        _scrollBinding = null;
    }

    private void PositionGestureRegion(float x, float y, MergedRowScroll? scroll)
    {
        if (scroll is not { } row)
        {
            StopFollowingRow();
            _gestureVisual.Properties.InsertVector3("Translation", new Vector3(x, y, 0));
            return;
        }
        if (_scrollBinding == (row, x)) return;

        row.Follow(_gestureVisual, x);
        _scrollBinding = (row, x);
    }

    /// <summary>tabSwipeProgress is an absolute fractional index, increasing towards New Tab.</summary>
    internal void ApplyLayoutFrame(in AddressBarLayoutFrame frame, float tabSwipeProgress, ChromeInputMode inputMode,
        MergedRowScroll? scroll, float embeddedBlend, bool overList)
    {
        _frame = frame;
        // Keep the capture surface alive throughout an address-bar drag.
        Slot.Opacity = frame.IsVisible ? 1 : 0;
        Slot.IsHitTestVisible = frame.IsVisible;
        var bounds = frame.SlotBounds;
        var width = Math.Max(0, bounds.Width);
        var height = Math.Max(0, bounds.Height);
        var extra = Math.Max(0, 42 - height);
        var upwards = bounds.Y + height / 2 >= ActualHeight / 2 ? extra : 0;
        PositionGestureRegion((float)bounds.X, (float)(bounds.Y - upwards), scroll);
        GestureRegion.Width = Slot.Width = Editor.Width = width;
        GestureRegion.Height = height + extra;
        Canvas.SetTop(Slot, upwards);
        Slot.Height = Editor.Height = height;
        SlotClip.Rect = new Rect(0, 0, width, height);

        // With a positive gap, at most two adjacent indices have non-zero
        // intersection. Parity keeps each face stable across integer crossings.
        var x = float.IsFinite(tabSwipeProgress)
            ? Math.Clamp((double)tabSwipeProgress, 0, Math.Max(0, _sequence.Count - 1))
            : ActiveIndex;
        var nearest = (int)Math.Round(x);
        if (Math.Abs(nearest - x) < 0.001)
        {
            FaceAt(nearest + 1).Visibility = Visibility.Collapsed;
            ShadowAt(nearest + 1).Visibility = Visibility.Collapsed;
            PlaceFace(nearest, nearest, inputMode, embeddedBlend, overList, upwards);
        }
        else
        {
            var first = (int)Math.Floor(x);
            PlaceFace(first, x, inputMode, embeddedBlend, overList, upwards);
            PlaceFace(first + 1, x, inputMode, embeddedBlend, overList, upwards);
        }

        var edit = Math.Clamp(frame.EditBlend, 0, 1);
        Editor.Visibility = IsOpen || edit > 0 ? Visibility.Visible : Visibility.Collapsed;
        Editor.IsHitTestVisible = IsOpen;
        // CapsuleFace has finished fading out at 0.38, in either direction.
        Editor.Opacity = Math.Clamp((edit - 0.45) / 0.55, 0.0, 1.0);
        ScrimBackdrop.Opacity = edit;
        ScrimBackdrop.Visibility = Editor.Visibility;
        ScrimBackdrop.IsHitTestVisible = IsOpen;
        PositionResults();
    }

    private CapsuleFace FaceAt(int index) => (index & 1) == 0 ? EvenFace : OddFace;
    private Border ShadowAt(int index) => (index & 1) == 0 ? EvenShadow : OddShadow;

    private void PlaceFace(int index, double x, ChromeInputMode mode, float embeddedBlend, bool overList, double topOffset)
    {
        var face = FaceAt(index);
        var shadow = ShadowAt(index);
        var w = Math.Max(0, _frame.SlotBounds.Width);
        var h = Math.Max(0, _frame.SlotBounds.Height);
        var d = index - x;
        var a = Math.Clamp(d * (w + Gap), 0, w);
        var b = Math.Clamp(d * (w + Gap) + w, 0, w);
        var vw = Math.Max(0, b - a);
        if (index >= _sequence.Count || vw <= 0 || h <= 0)
        {
            face.Visibility = Visibility.Collapsed;
            shadow.Visibility = Visibility.Collapsed;
            return;
        }
        face.Bind(_sequence[index], _accent);
        face.Place(_frame, a, vw, _frame.IsVisible && !IsOpen && index == ActiveIndex && d == 0,
            mode, overList, embeddedBlend);
        face.Visibility = Visibility.Visible;

        if (!_frame.IsVisible)
        {
            shadow.Visibility = Visibility.Collapsed;
            return;
        }

        Canvas.SetLeft(shadow, a);
        Canvas.SetTop(shadow, topOffset);
        if (shadow.Width != vw) shadow.Width = vw;
        if (shadow.Height != h) shadow.Height = h;
        var cr = new CornerRadius(face.AppliedCornerRadius);
        if (shadow.CornerRadius != cr) shadow.CornerRadius = cr;

        var targetZ = _frame.EditBlend > 0.5f
            ? 20f
            : (embeddedBlend > 0.5f || _frame.MergedRowBlend > 0.5f)
                ? 6f
                : _frame.MinimizedBlend > 0.5f ? 10f : 14f;
        ref var cachedZ = ref ((index & 1) == 0 ? ref _evenShadowZ : ref _oddShadowZ);
        if (Math.Abs(cachedZ - targetZ) > 0.1f)
        {
            cachedZ = targetZ;
            shadow.Translation = new Vector3(0f, 0f, targetZ);
        }

        shadow.Opacity = Math.Clamp(vw / Math.Max(1.0, h) - 0.1, 0.0, 1.0);
        shadow.Visibility = Visibility.Visible;
    }

    private void PositionResults()
    {
        var bounds = _frame.SuggestionsBounds;
        var reveal = Math.Clamp(_frame.EditBlend, 0, 1);
        if (_items.Count == 0 || reveal == 0 || bounds.Width <= 0 || bounds.Height <= 0)
        {
            Results.Visibility = Visibility.Collapsed;
            return;
        }

        // Freeze the virtualized list's measure during the flight. Change its
        // actual constraint on first reveal and when the geometry settles.
        if (Results.Visibility != Visibility.Visible || reveal == 1)
        {
            if (Results.Width != bounds.Width) Results.Width = bounds.Width;
            if (Results.Height != bounds.Height) Results.Height = bounds.Height;
        }
        Results.Visibility = Visibility.Visible;
        Results.IsHitTestVisible = IsOpen && reveal > 0.9f;
        var pivot = _frame.SuggestionsAbove ? (float)Results.Height : 0;
        var top = _frame.SuggestionsAbove ? bounds.Bottom - pivot : bounds.Y;
        _resultsVisual.CenterPoint = new Vector3(0, pivot, 0);
        _resultsVisual.Opacity = reveal;
        _resultsVisual.Scale = new Vector3((float)(bounds.Width / Results.Width),
            (float)(bounds.Height / Results.Height) * (0.88f + 0.12f * reveal), 1);
        _resultsVisual.Properties.InsertVector3("Translation", new Vector3((float)bounds.X, (float)top, 0));
    }

    public void Open(string? url)
    {
        _initial = WedgedUiHelpers.IsBlankOrNewTabUrl(url) ? string.Empty : url!;
        IsOpen = true;
        _lastQuery = null;
        Editor.Visibility = ScrimBackdrop.Visibility = Visibility.Visible;
        Editor.IsHitTestVisible = ScrimBackdrop.IsHitTestVisible = true;
        OmniBarInput.Text = _initial;
        RefreshSuggestions(_initial);
        DispatcherQueue.TryEnqueue(() =>
        {
            if (!IsOpen) return;
            OmniBarInput.Focus(FocusState.Programmatic);
            OmniBarInput.SelectAll();
        });
    }

    public void Close()
    {
        if (!IsOpen) return;
        IsOpen = false;
        Editor.IsHitTestVisible = ScrimBackdrop.IsHitTestVisible = Results.IsHitTestVisible = false;
        Dismissed?.Invoke();
    }

    private void OnClearOrCancel(object sender, RoutedEventArgs e)
    {
        var text = OmniBarInput.Text;
        if (text.Length == 0 || text == _initial || OmniBarInput.SelectionLength == text.Length)
        {
            Close();
            return;
        }
        OmniBarInput.Text = string.Empty;
        OmniBarInput.Focus(FocusState.Programmatic);
    }

    private void OnTappedAddress(object sender, TappedRoutedEventArgs e)
    {
        if (IsOpen) return;
        for (var node = e.OriginalSource as DependencyObject; node != null && node != GestureRegion;
            node = VisualTreeHelper.GetParent(node))
            if (node is Button) return;
        e.Handled = true;
        EditRequested?.Invoke();
    }

    private void OnRightTappedAddress(object sender, RightTappedRoutedEventArgs e)
    {
        if (IsOpen) return;
        e.Handled = true;
        if (!_held || e.PointerDeviceType == PointerDeviceType.Mouse)
            PageMenuRequested?.Invoke(GestureRegion, e.GetPosition(GestureRegion));
        _held = false;
    }

    private void OnHoldingAddress(object sender, HoldingRoutedEventArgs e)
    {
        if (IsOpen || e.HoldingState != HoldingState.Started) return;
        e.Handled = _held = true;
        PageMenuRequested?.Invoke(GestureRegion, e.GetPosition(GestureRegion));
    }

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
        SuggestionsChanged?.Invoke();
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
