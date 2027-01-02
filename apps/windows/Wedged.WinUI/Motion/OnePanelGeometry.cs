using Microsoft.UI.Xaml;
using Wedged.WinUI.Contracts;
using Windows.Foundation;

namespace Wedged.WinUI.Motion;

public readonly record struct OnePanelGeometryInput(
    float StageWidth,
    float StageHeight,
    bool IsWide,
    AddressBarStyle Style = AddressBarStyle.Independent,
    AddressBarPosition Position = AddressBarPosition.Bottom,
    float PanelOpen = 1f,
    float SidebarWidth = 276f,
    float VerticalToolbar = 0f,
    float CanGoForward = 0f,
    float Editing = 0f,
    float ScrollMinimized = 0f,
    float KeyboardHeight = 0f,
    float SuggestionsHeight = 0f,
    float MinimizedTextWidth = 0f,
    Rect? ActiveMergedRowInStage = null,
    float? PanelPose = null,
    float IslandReveal = 0f,
    float LiftedExpansion = 0f)
{
    public OnePanelGeometryInput() : this(0f, 0f, false) { }
}

/// <summary>Workspace edges in stage DIPs at the ends of a turn or landing.</summary>
public readonly record struct ListMotion(float Dock, float Rail, double Top,
    double LiftedTop, double LiftedBottom, double DockedTop, double HorizontalBottom, double VerticalBottom)
{
    public bool Moving => Dock is > 0 and < 1 || (Dock == 1 && Rail is > 0 and < 1);
}

/// <summary>
/// Stage DIPs. Floating control coordinates already include their motion.
/// </summary>
public readonly record struct OnePanelGeometryFrame(
    Rect WebViewportBounds,
    Rect PanelBounds,
    Thickness PanelPadding,
    float PanelTranslateX,
    float PanelTranslateY,
    float PageDimOpacity,
    float VerticalColumnOpacity,
    Rect BackBounds,
    Rect MoreBounds,
    Rect ForwardBounds,
    float ForwardOpacity,
    float ForwardScale,
    float ToolbarOpacity,
    float ToolbarScale,
    bool IsEmbeddedFlat,
    Rect HorizontalStripBounds,
    float HorizontalStripOpacity,
    Rect VerticalStripBounds,
    float VerticalStripOpacity,
    Rect OpenBounds,
    Rect AddressBounds,
    float AddressCornerRadius,
    float MergedRowBlend,
    float MinimizedBlend,
    Rect SuggestionsBounds,
    bool SuggestionsAbove,
    float SuggestionsOpacity,
    Rect EdgeGripBounds,
    double SettledTopLayoutClearanceDip,
    double SettledTopFixedClearanceDip,
    double SettledBottomLayoutClearanceDip,
    double SettledBottomFixedClearanceDip,
    float PanelPose,
    float VerticalLensMid,
    float StripFold,
    float RestWidth,
    ListMotion ListMotion,
    bool InlineCaption,
    double CaptionWidth,
    float CaptionVisibility);

public static class OnePanelGeometry
{
    public const float WideBreakpoint = 760f;
    public const float UnitDip = 8;
    public const float ControlRadius = 8;
    public const float InlineWidth = 112;
    public const float IslandWidth = 174;
    public const float Button = 42;
    private const float Pitch = Button + 8f;
    public const float Column = 80f;
    public const float RailItemWidth = Column - 2 * UnitDip;
    public const float MiniScale = 0.78f;
    private const float Q = UnitDip;
    private const float RailInset = (Column - RailItemWidth) / 2f;

    private const float EdgePadding = 2 * UnitDip;
    private const float WideGroupLimit = 420f;

    public static (float Low, float High) LiftedStops(float height, AddressBarPosition position)
    {
        // The toolbar stays at the bottom even when the sheet comes from above.
        var toolbar = position == AddressBarPosition.Bottom ? Pitch : 0;
        var high = Math.Max(1, height - EdgePadding - (Pitch - toolbar));
        // Reserve the larger of a separate address and a merged active pin.
        // Include New Tab for bottom gravity and the fade above overflowing rows.
        const float rows = 3 * (38 + 8) + 38 + (float)EdgeDissolveMask.Depth;
        const float pin = 42 + 8, address = 52 + 8, handle = 28;
        var minimum = EdgePadding + toolbar + handle + address + pin + rows;
        return (Math.Min(high, Math.Max(height * 0.4f, minimum)), high);
    }

    public static bool ResolveVerticalToolbarTarget(float sidebarWidth, bool currentTargetVertical) =>
        sidebarWidth >= 350f || (currentTargetVertical && sidebarWidth >= 325f);

    private static float Unit(float value) => Math.Clamp(value, 0f, 1f);

    private static float Center(float width, float extent, float left, float right) =>
        Math.Clamp((width - extent) / 2f, left, Math.Max(left, width - right - extent));

    private static Rect Mix(Rect from, Rect to, float t) => new(
        double.Lerp(from.X, to.X, t), double.Lerp(from.Y, to.Y, t),
        Math.Max(1, double.Lerp(from.Width, to.Width, t)),
        Math.Max(1, double.Lerp(from.Height, to.Height, t)));

    public static OnePanelGeometryFrame Solve(in OnePanelGeometryInput input)
    {
        var w = Math.Max(1f, input.StageWidth);
        var h = Math.Max(1f, input.StageHeight);
        var top = input.Position == AddressBarPosition.Top;
        var integrated = input.Style == AddressBarStyle.Integrated;
        var oc = Unit(input.PanelOpen);
        var e = Unit(input.Editing);
        var m = Unit(input.ScrollMinimized);
        var fw = Unit(input.CanGoForward);
        var d = Unit(input.PanelPose ?? (input.IsWide ? 0f : 1f));
        var dock = 1f - d;
        var u = oc * dock;
        var pw = Math.Clamp(input.SidebarWidth, 200f, 460f);
        var viewportX = pw * u;

        // The same centered group survives a resize, a pull, and the caption island.
        const float pad = EdgePadding;
        var limit = input.IsWide ? WideGroupLimit : w;
        var gw = Math.Max(1, Math.Min(limit, w - 2 * pad));
        var gx = (w - gw) * 0.5f;
        var ty = h - pad - Button;
        var flank = top ? 0 : Pitch;
        var inline = top && !input.IsWide;
        var captionVisibility = inline ? (1 - e) * (1 - m * (1 - oc)) : Unit(input.IslandReveal);
        var rightIsland = pad + (top ? (Q + (inline ? InlineWidth : IslandWidth)) * captionVisibility : 0);
        var captionWidth = inline ? InlineWidth : IslandWidth;
        var topRestRight = inline
            ? pad + Q + InlineWidth
            : pad + (top ? (Q + IslandWidth) * Unit(input.IslandReveal) : 0);
        var topRestAvail = Math.Max(1, w - pad - topRestRight);
        var topW = Math.Min(limit, topRestAvail);
        var topX = Center(w, topW, pad, topRestRight);
        var rest = top ? new Rect(topX, pad, topW, Button)
            : new Rect(gx + flank, ty, Math.Max(1, gw - 2 * flank), Button);
        var topAvail = Math.Max(1, w - pad - rightIsland);
        var miniTextCap = Math.Max(0f, (float)rest.Width - 84f);
        var miniWidth = Math.Clamp(
            Math.Max(36f, Math.Min(input.MinimizedTextWidth, miniTextCap) * MiniScale + 20f),
            1f,
            Math.Max(1f, (float)rest.Width));
        var mini = new Rect(rest.X + (rest.Width - miniWidth) * 0.5, top ? 6 : h - 26, miniWidth, 20);

        // A rail-bound landing shares the pose spring. At the hand-off the two
        // projections have exactly the same footprint, including during docking.
        const float handoff = 0.56f;
        var rail = Unit(input.VerticalToolbar);
        var turn = rail * Unit((oc - 0.42f) / 0.58f);
        var mv = turn * (dock < handoff ? dock / handoff : 1 + (dock - handoff) / (1 - handoff)) / 2;
        var fold = Unit(2 * mv);
        var unfold = Unit(2 * mv - 1);
        var raiseStrip = Unit(4 * unfold);
        var tuckMore = Unit(4 * unfold - 1);
        var settle = Unit(2 * unfold - 1);
        var column = Unit(3.5f * mv);
        var columnWidth = Column * column;
        var stops = LiftedStops(h, input.Position);
        var height = float.Lerp(stops.Low, stops.High, Unit(input.LiftedExpansion));
        var lifted = new Rect(gx - Q, top ? 0 : h - height, gw + 2 * Q, height);
        var sidebar = new Rect(0, 0, pw, h);
        var panel = Mix(sidebar, lifted, d);
        var sx = (oc - 1) * pw * dock;
        var sy = (top ? -1 : 1) * (1 - oc) * (float)panel.Height * d;
        var addressInset = float.Lerp(Q, pad, d);
        var toolbarInset = Pitch * (1 - settle);
        var rowReservation = inline && integrated ? Pitch : 0;
        var topInset = top ? addressInset + rowReservation : float.Lerp(Q, 28, d);
        var bottomInset = top ? float.Lerp(Q + toolbarInset, 28, d) : addressInset + toolbarInset;
        var padding = new Thickness(Q + columnWidth, topInset + (top && !integrated ? Pitch : 0),
            Q, bottomInset + (!top && !integrated ? Pitch : 0));

        var before = top && !integrated ? Pitch : 0;
        var after = !top && !integrated ? Pitch : 0;
        // Blend all three content origins. At dock == 1 this is exactly the
        // toolbar's settle phase, even if the rail spring is still in flight.
        var dockedSettle = Unit(4 * turn - 3);
        var listMotion = new ListMotion(dock, dockedSettle, panel.Y + padding.Top,
            lifted.Y + (top ? pad + rowReservation : 28) + before, lifted.Bottom - (top ? 28 : pad + Pitch) - after,
            Q + before, h - Q - Pitch - after, h - Q - after);

        var open = integrated && input.ActiveMergedRowInStage is { Width: > 0, Height: > 0 } active
            ? active
            : new Rect(panel.X + padding.Left, top ? panel.Y + topInset : panel.Bottom - bottomInset - Button,
                Math.Max(1, panel.Width - padding.Left - Q), Button);
        var bottomY = float.Lerp(ty, h - Q - Button, u);
        var toolLeft = float.Lerp(gx, (float)panel.X + Q, oc);
        var toolRight = float.Lerp(gx + gw, (float)panel.Right - Q, oc);
        var closed = Mix(rest, mini, m);
        var anchor = Mix(closed, open, oc);
        var widen = Unit((oc - 0.8f) * 5);
        if (inline && integrated)
        {
            // Complete vertical travel before the last fifth of the pull.
            anchor.Y = double.Lerp(closed.Y, open.Y, Unit(oc / 0.8f));
            anchor.Width = double.Lerp(closed.Width, open.Width, widen);
        }
        if (!top)
        {
            var lift = Unit(oc * (1 + dock));
            anchor.Y = bottomY + double.Lerp(closed.Y - ty, open.Y - (h - addressInset - Button), lift);
        }
        // Hold the flanks until the lower address has cleared the toolbar.
        // During a rail turn the whole leading column is reserved immediately.
        var clear = top ? 1 : Unit((bottomY - (float)anchor.Bottom) / 8);
        if (oc is > 0 and < 1)
        {
            var inset = flank * (1 - clear) * (1 - tuckMore);
            var x = Math.Max(anchor.X, toolLeft + Math.Max(columnWidth, inset));
            var end = Math.Min(anchor.Right, toolRight - inset);
            anchor = new Rect(x, anchor.Y, Math.Max(1, end - x), anchor.Height);
        }
        var editWidth = Math.Min(560, topAvail);
        var editX = float.Lerp(Center(w, editWidth, pad, rightIsland), (float)open.X, u);
        editWidth = Math.Clamp(w - editX - rightIsland, 1, editWidth);
        var keyboard = Math.Max(0, input.KeyboardHeight);
        var safeTop = float.Lerp(pad, Q, u);
        var maxBottom = h - (keyboard > 0 ? keyboard + Q : safeTop);
        var sh = Math.Clamp(input.SuggestionsHeight, 0, Math.Max(0, maxBottom - safeTop - Pitch));
        var above = integrated && oc > 0.5f ? anchor.Y > (safeTop + maxBottom - Button) / 2 : !top;
        var offset = sh > 0 ? sh + 8 : 0;
        var lo = safeTop + (above ? offset : 0);
        var hi = maxBottom - Button - (above ? 0 : offset);
        var edit = new Rect(editX, Math.Clamp(anchor.Y, lo, Math.Max(lo, hi)), editWidth, Button);
        var address = Mix(anchor, edit, e);
        // Yield width only while the two objects share the top band.
        // During a merged pull the address clears that band before either widens.
        if (top && (inline || dock < 1) && address.Y < pad + Pitch)
            address.Width = Math.Max(1, Math.Min(address.Width, w - rightIsland - address.X));
        if (inline && integrated)
        {
            captionWidth = float.Lerp(InlineWidth, Math.Max(InlineWidth, w - 2 * pad), widen * (1 - e));
        }
        var suggestions = new Rect(address.X, above ? address.Y - sh - 8 : address.Bottom + 8, address.Width, sh);
        var merged = integrated ? oc * (1 - e) : 0;
        var minimized = m * (1 - oc) * (1 - e);
        var radius = float.Lerp(float.Lerp(ControlRadius, 4, merged), 6, minimized);

        // Back clears the horizontal track before its leading edge folds in.
        // More follows the trailing edge, then moves under the raised track.
        var railX = toolLeft + RailInset - Q;
        var rise = MathF.Pow(Unit((fold - 0.4f) / 0.6f), 1.3f);
        var tuckBack = Unit((fold - 0.7f) / 0.3f);
        var back = new Rect(float.Lerp(toolLeft, railX, tuckBack), float.Lerp(bottomY, RailInset, rise),
            float.Lerp(Button, RailItemWidth, tuckBack), Button);
        var hx = float.Lerp(toolLeft + Button + Q, railX, tuckBack);
        var hr = float.Lerp(toolRight - Button - Q, railX + RailItemWidth, fold);
        var horizontal = new Rect(hx, bottomY, Math.Max(1, hr - hx), Button);
        var railBottom = float.Lerp(bottomY, h - RailInset - Button, tuckMore);
        var more = new Rect(float.Lerp(hr + Q, railX, tuckMore), railBottom,
            float.Lerp(Button, RailItemWidth, tuckMore), Button);
        var ve = float.Lerp(bottomY + Button, railBottom - 8, raiseStrip);
        var v0 = float.Lerp(Button, Math.Max(Button, h - 2 * (RailInset + Pitch)), unfold);
        var vh = Math.Max(1, v0 - Pitch * fw * unfold);
        var vertical = new Rect(railX, ve - vh, RailItemWidth, vh);
        var lensMid = vh - v0 * 0.5f;
        var op = (1 - m * (1 - oc)) * (1 - e);
        var fb = fw * unfold * oc;
        var stripOpacity = op * (mv >= 0.5f || top ? 1 : clear);
        var grip = viewportX < 12 ? new Rect(8, h * 0.34f, 16, Math.Clamp(h * 0.32f, 110f, 220f))
            : new Rect(viewportX - 10, 0, 20, h);
        var topLayout = top && u < 0.5f ? rest.Bottom + 12 : 0;
        var topFixed = top && u < 0.5f ? double.Lerp(rest.Bottom, mini.Bottom, minimized) + 12 : 0;
        var bottomLayout = u <= 0.5f ? pad + Button + 12 : 0;
        // Even a partly faded toolbar occupies the bottom edge until its buttons disappear.
        var bottomFixed = bottomLayout == 0 || minimized < 1 ? bottomLayout : top ? 0 : h - mini.Top + 12;

        return new OnePanelGeometryFrame(
            new Rect(viewportX, 0, Math.Max(1, w - viewportX), h),
            panel, padding, sx, sy, oc * d * 0.28f,
            column, back, more,
            new Rect(back.X, back.Y + Pitch * fb, RailItemWidth, Button), op * fb, float.Lerp(0.75f, 1, fb),
            op, float.Lerp(0.75f, 1, op), u > 0.6f && e < 0.4f,
            horizontal, mv < 0.5f ? stripOpacity : 0,
            vertical, mv >= 0.5f ? stripOpacity : 0,
            open, address, radius, merged, minimized,
            suggestions, above, e, grip, topLayout, topFixed, bottomLayout, bottomFixed,
            d, lensMid, tuckBack, (float)rest.Width, listMotion, inline, captionWidth, captionVisibility);
    }
}
