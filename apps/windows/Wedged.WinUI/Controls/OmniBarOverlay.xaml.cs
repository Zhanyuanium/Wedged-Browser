using System.Numerics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Hosting;
using Microsoft.UI.Xaml.Input;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Motion;
using Windows.System;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Fast floating Ctrl+L Omni-Bar Command &amp; Suggestion Palette.
/// Shares unified tri-state pill tokens and morph anchor bounds with Wide Sidebar &amp; Narrow Capsule.
/// Uses {x:Bind} and zero runtime reflection.
/// </summary>
public sealed partial class OmniBarOverlay : UserControl
{
    private readonly List<OmniBarDisplayItem> _items = new();
    private Func<string, IReadOnlyList<OmniBarSuggestion>>? _queryProvider;
    private HardwareRoundedClipHandle? _clipHandle;
    private AddressBarMorphAnchor? _morphAnchor;
    private UIElement? _anchorRoot;

    public event Action<OmniBarSuggestion>? SuggestionCommitted;
    public event Action<string>? RawInputCommitted;
    public event Action? Dismissed;

    public bool IsOpen => Visibility == Visibility.Visible;
    public FrameworkElement AddressPillAnchorElement => OmniBarInputPill;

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

    public void BindMorphAnchor(AddressBarMorphAnchor morphAnchor, UIElement anchorRoot)
    {
        _morphAnchor = morphAnchor;
        _anchorRoot = anchorRoot;
    }

    public void Open(string? initialText, string? securityGlyph = null)
    {
        Visibility = Visibility.Visible;
        OmniBarInput.Text = initialText ?? string.Empty;
        OmniBarSecurityIcon.Glyph = string.IsNullOrEmpty(securityGlyph) ? "\uE721" : securityGlyph;
        RefreshSuggestions(OmniBarInput.Text);

        PlaySpringEntranceFromAnchor();

        DispatcherQueue.TryEnqueue(() =>
        {
            _morphAnchor?.CaptureAnchor(AddressBarVisualState.FloatingOmniBar, OmniBarInputPill, _anchorRoot, 14f);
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

    private void PlaySpringEntranceFromAnchor()
    {
        ElementCompositionPreview.SetIsTranslationEnabled(PaletteCard, true);
        var visual = ElementCompositionPreview.GetElementVisual(PaletteCard);
        var compositor = visual.Compositor;

        // Subtle directional spring bias toward the last active address bar state (Wide left vs Narrow bottom)
        var startOffset = new Vector3(0f, -14f, 0f);
        if (_morphAnchor is not null && _morphAnchor.TryGetLastActiveSource(out var source))
        {
            startOffset = source.State switch
            {
                AddressBarVisualState.NarrowCapsule => new Vector3(0f, 26f, 0f),
                AddressBarVisualState.WideSidebar => new Vector3(-18f, -8f, 0f),
                _ => new Vector3(0f, -14f, 0f),
            };
        }

        visual.Properties.InsertVector3("Translation", startOffset);
        visual.Opacity = 0f;

        var spring = compositor.CreateSpringVector3Animation();
        spring.DampingRatio = 0.80f;
        spring.Period = TimeSpan.FromMilliseconds(46);
        spring.FinalValue = Vector3.Zero;
        visual.StartAnimation("Translation", spring);

        var fade = compositor.CreateScalarKeyFrameAnimation();
        fade.InsertKeyFrame(1f, 1f);
        fade.Duration = TimeSpan.FromMilliseconds(130);
        visual.StartAnimation("Opacity", fade);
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
        var text = OmniBarInput.Text;
        OmniBarSecurityIcon.Glyph = WedgedUiHelpers.IsSecureUrl(text) ? "\uE72E" : "\uE721";
        RefreshSuggestions(text);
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
