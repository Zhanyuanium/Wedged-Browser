using Windows.Foundation;

namespace Wedged.WinUI.Motion;

/// <summary>One presentation sample in the address overlay's root DIP coordinates.</summary>
public readonly record struct AddressBarLayoutFrame(
    Rect SlotBounds,
    float CornerRadius,
    float EditBlend,
    float MergedRowBlend,
    float MinimizedBlend,
    bool IsEmbeddedFlat,
    Rect SuggestionsBounds,
    bool SuggestionsAbove,
    bool IsVisible = true,
    float RestWidth = 0);
