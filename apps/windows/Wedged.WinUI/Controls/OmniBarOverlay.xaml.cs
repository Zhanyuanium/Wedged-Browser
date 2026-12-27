using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.System;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Fast floating Ctrl+L Omni-Bar Command &amp; Suggestion Palette.
/// Uses {x:Bind} and zero runtime reflection.
/// </summary>
public sealed partial class OmniBarOverlay : UserControl
{
    private readonly List<OmniBarDisplayItem> _items = new();
    private Func<string, IReadOnlyList<OmniBarSuggestion>>? _queryProvider;
    private HardwareRoundedClipHandle? _clipHandle;

    public event Action<OmniBarSuggestion>? SuggestionCommitted;
    public event Action<string>? RawInputCommitted;
    public event Action? Dismissed;

    public bool IsOpen => Visibility == Visibility.Visible;

    public OmniBarOverlay()
    {
        InitializeComponent();
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    public void SetQueryProvider(Func<string, IReadOnlyList<OmniBarSuggestion>> provider)
    {
        _queryProvider = provider;
    }

    public void Open(string? initialText)
    {
        Visibility = Visibility.Visible;
        OmniBarInput.Text = initialText ?? string.Empty;
        RefreshSuggestions(OmniBarInput.Text);

        DispatcherQueue.TryEnqueue(() =>
        {
            OmniBarInput.Focus(FocusState.Programmatic);
            OmniBarInput.SelectAll();
        });
    }

    public void Close()
    {
        if (Visibility != Visibility.Collapsed)
        {
            Visibility = Visibility.Collapsed;
            Dismissed?.Invoke();
        }
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        _clipHandle?.Dispose();
        _clipHandle = ResponsiveMotionController.ApplyHardwareRoundedClip(PaletteCard, 14f);
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        _clipHandle?.Dispose();
        _clipHandle = null;
    }

    private void OnScrimPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        Close();
        e.Handled = true;
    }

    private void OnInputTextChanged(object sender, TextChangedEventArgs e)
    {
        RefreshSuggestions(OmniBarInput.Text);
    }

    private void RefreshSuggestions(string query)
    {
        _items.Clear();

        if (_queryProvider is not null)
        {
            var results = _queryProvider(query);
            foreach (var suggestion in results)
            {
                _items.Add(new OmniBarDisplayItem(suggestion));
            }
        }

        // Assign a fresh list copy so ListView refreshes deterministically without reflection
        var snapshot = new List<OmniBarDisplayItem>(_items);
        SuggestionsList.ItemsSource = snapshot;

        var hasItems = snapshot.Count > 0;
        SuggestionsDivider.Visibility = hasItems ? Visibility.Visible : Visibility.Collapsed;
        SuggestionsList.Visibility = hasItems ? Visibility.Visible : Visibility.Collapsed;
        SuggestionsList.SelectedIndex = hasItems ? 0 : -1;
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
