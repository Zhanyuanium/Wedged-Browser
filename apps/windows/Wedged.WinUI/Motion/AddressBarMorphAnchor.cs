using Microsoft.UI.Xaml;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

/// <summary>
/// The three unified visual manifestations of Wedged's Address / Command Bar.
/// </summary>
public enum AddressBarVisualState
{
    WideSidebar = 0,
    FloatingOmniBar = 1,
    NarrowCapsule = 2,
}

/// <summary>
/// Immutable layout &amp; geometry snapshot of an address bar surface relative to the shell root.
/// </summary>
public readonly record struct AddressBarAnchorSnapshot(
    AddressBarVisualState State,
    Rect BoundsInRoot,
    float CornerRadiusDip,
    bool IsValid);

/// <summary>
/// Shared tri-state address bar morph anchor registry.
/// Stores live root-relative Rect bounds and corner radii for:
///   1. Wide Sidebar Address Bar (WideOmniBarBorder),
///   2. Floating Omni-Bar Input Container (OmniBarOverlay),
///   3. Narrow Floating Bottom Capsule (FloatingCapsule),
/// enabling zero-restructuring shared-element transitions across states and wide/narrow breakpoints.
/// </summary>
public sealed class AddressBarMorphAnchor
{
    private readonly AddressBarAnchorSnapshot[] _anchors = new AddressBarAnchorSnapshot[3];

    public AddressBarVisualState LastActiveSourceState { get; private set; } = AddressBarVisualState.WideSidebar;

    public bool CaptureAnchor(
        AddressBarVisualState state,
        FrameworkElement? element,
        UIElement? root,
        float cornerRadiusDip,
        bool markAsActiveSource = false)
    {
        if (element is null || root is null ||
            element.Visibility != Visibility.Visible ||
            element.ActualWidth <= 1.0 ||
            element.ActualHeight <= 1.0)
        {
            return false;
        }

        try
        {
            var transform = element.TransformToVisual(root);
            var topLeft = transform.TransformPoint(new Point(0, 0));
            var rect = new Rect(topLeft.X, topLeft.Y, element.ActualWidth, element.ActualHeight);
            _anchors[(int)state] = new AddressBarAnchorSnapshot(state, rect, cornerRadiusDip, IsValid: true);
            if (markAsActiveSource)
            {
                LastActiveSourceState = state;
            }
            return true;
        }
        catch
        {
            return false;
        }
    }

    public bool TryGetAnchor(AddressBarVisualState state, out AddressBarAnchorSnapshot snapshot)
    {
        snapshot = _anchors[(int)state];
        return snapshot.IsValid;
    }

    public bool TryGetLastActiveSource(out AddressBarAnchorSnapshot snapshot) =>
        TryGetAnchor(LastActiveSourceState, out snapshot);
}
