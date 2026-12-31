using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Controls;

public sealed record PageMenuState(TabNodeSnapshot? Tab, AdblockSummary Adblock);
public sealed record MoreMenuState(PageMenuState Page, bool IsWide, bool PanelOpen, bool CanTogglePanel);
public sealed record BackHistoryMenuState(bool CanGoForward, bool CanGoBack, NavigationHistorySnapshot? History);

/// <summary>Required handlers keep both page entry points and the toolbar on the same command paths.</summary>
public sealed class BrowserMenuActions
{
    public required Action Share { get; init; }
    public required Action CopyLink { get; init; }
    public required Action TogglePin { get; init; }
    public required Action FindInPage { get; init; }
    public required Action<bool> SetSiteProtection { get; init; }
    public required Action<bool> SetGlobalBlocking { get; init; }
    public required Action Extensions { get; init; }
    public required Action InstallAsWebApp { get; init; }
    public required Action DeveloperTools { get; init; }
    public required Action PrivateWindow { get; init; }
    public required Action History { get; init; }
    public required Action Downloads { get; init; }
    public required Action NewWindow { get; init; }
    public required Action TogglePanel { get; init; }
    public required Action Settings { get; init; }
    public required Action Forward { get; init; }
    public required Action Back { get; init; }
    public required Action<int, string> NavigateHistory { get; init; }
}

public static class BrowserMenus
{
    public static MenuFlyout CreatePageMenuFlyout(PageMenuState state, BrowserMenuActions actions)
    {
        var menu = new MenuFlyout();
        FillPage(menu.Items, state, actions);
        return menu;
    }

    private static void FillPage(IList<MenuFlyoutItemBase> items, PageMenuState state, BrowserMenuActions actions)
    {
        var tab = state.Tab;
        var hasLink = !WedgedUiHelpers.IsBlankOrNewTabUrl(tab?.Url);
        var web = Uri.TryCreate(tab?.Url, UriKind.Absolute, out var uri) &&
                  uri.Scheme is "http" or "https" && !string.IsNullOrEmpty(uri.Host);
        if (hasLink)
        {
            items.Add(Item(WedgedStrings.Share, "\uE72D", actions.Share));
            items.Add(Item(WedgedStrings.CopyLink, "\uE8C8", actions.CopyLink));
        }
        if (tab != null)
        {
            items.Add(Item(tab.IsPinned ? WedgedStrings.UnpinTab : WedgedStrings.PinTab,
                tab.IsPinned ? "\uE77A" : "\uE718", actions.TogglePin));
            items.Add(new MenuFlyoutSeparator());
        }
        if (hasLink) items.Add(Item(WedgedStrings.FindInPage, "\uE721", actions.FindInPage, "Ctrl+F"));

        var blocking = Submenu(WedgedStrings.ContentBlocking, "\uEA18");
        var summary = state.Adblock;
        if (web)
            blocking.Items.Add(Toggle(WedgedStrings.Pick("保护当前站点", "Protect this site"),
                !summary.CurrentSiteAllowlisted, actions.SetSiteProtection));
        blocking.Items.Add(Toggle(WedgedStrings.Pick("拦截广告和追踪器", "Block ads and trackers"),
            summary.Enabled, actions.SetGlobalBlocking));
        ToolTipService.SetToolTip(blocking, WedgedStrings.Pick($"已拦截 {summary.TotalBlockedCount:N0} 个请求",
            $"{summary.TotalBlockedCount:N0} requests blocked"));
        items.Add(blocking);
        items.Add(Item(WedgedStrings.Extensions, "\uEA86", actions.Extensions));
        items.Add(Item(WedgedStrings.InstallAsWebApp, "\uE896", actions.InstallAsWebApp,
            enabled: web && !App.CurrentApp.IsPrivateWindow));
        if (tab != null)
        {
            items.Add(new MenuFlyoutSeparator());
            items.Add(Item(WedgedStrings.DeveloperTools, "\uEC7A", actions.DeveloperTools, "F12"));
        }
    }

    public static MenuFlyout CreateMoreMenuFlyout(MoreMenuState state, BrowserMenuActions actions)
    {
        var menu = new MenuFlyout();
        var page = Submenu(WedgedStrings.ThisPage, "\uE774");
        FillPage(page.Items, state.Page, actions);
        menu.Items.Add(page);
        menu.Items.Add(new MenuFlyoutSeparator());
        menu.Items.Add(Item(WedgedStrings.PrivateWindow, "\uE727", actions.PrivateWindow, "Ctrl+Shift+N"));
        menu.Items.Add(Item(WedgedStrings.History, "\uE81C", actions.History, "Ctrl+H"));
        menu.Items.Add(Item(WedgedStrings.Downloads, "\uE896", actions.Downloads, "Ctrl+J"));
        menu.Items.Add(new MenuFlyoutSeparator());
        var label = state.IsWide
            ? (state.PanelOpen ? WedgedStrings.CloseSidebar : WedgedStrings.OpenSidebar)
            : (state.PanelOpen ? WedgedStrings.CloseTabList : WedgedStrings.OpenTabList);
        var toggle = Item(label,
            "\uE8A0", actions.TogglePanel, "Ctrl+S");
        toggle.IsEnabled = state.CanTogglePanel;
        menu.Items.Add(toggle);
        menu.Items.Add(Item(WedgedStrings.Settings, "\uE713", actions.Settings, "Ctrl+,"));
        menu.Items.Add(new MenuFlyoutSeparator());
        menu.Items.Add(Item(WedgedStrings.NewWindow, "\uE78B", actions.NewWindow, "Ctrl+N"));
        return menu;
    }

    public static MenuFlyout CreateBackHistoryMenuFlyout(BackHistoryMenuState state, BrowserMenuActions actions)
    {
        var menu = new MenuFlyout();
        if (state.CanGoForward) menu.Items.Add(Item(WedgedStrings.Forward, "\uE72A", actions.Forward));
        if (state.CanGoBack) menu.Items.Add(Item(WedgedStrings.Back, "\uE72B", actions.Back));
        if (state.History is { } history)
        {
            var separate = menu.Items.Count > 0;
            for (var i = history.Entries.Count - 1; i >= 0; i--)
            {
                var entryIndex = i;
                var entry = history.Entries[entryIndex];
                if (i == history.CurrentIndex || WedgedUiHelpers.IsBlankOrNewTabUrl(entry.Url)) continue;
                if (separate) menu.Items.Add(new MenuFlyoutSeparator());
                separate = false;
                var item = Item(WedgedUiHelpers.DisplayPageTitle(entry.Title, entry.Url),
                    "\uE81C", () => actions.NavigateHistory(entryIndex, entry.Url));
                ToolTipService.SetToolTip(item, entry.Url);
                menu.Items.Add(item);
            }
        }
        if (menu.Items.Count == 0)
            menu.Items.Add(Item(WedgedStrings.History, "\uE81C", actions.History, "Ctrl+H"));
        return menu;
    }

    private static FontIcon Icon(string glyph) => new()
    {
        FontFamily = new FontFamily("Segoe Fluent Icons"), FontSize = 16, Glyph = glyph
    };

    private static MenuFlyoutSubItem Submenu(string text, string glyph) => new() { Text = text, Icon = Icon(glyph) };

    private static MenuFlyoutItem Item(string text, string glyph, Action invoke, string? shortcut = null, bool enabled = true)
    {
        var item = new MenuFlyoutItem { Text = text, Icon = Icon(glyph), IsEnabled = enabled };
        if (shortcut != null) item.KeyboardAcceleratorTextOverride = shortcut;
        item.Click += (_, _) => invoke();
        return item;
    }

    private static ToggleMenuFlyoutItem Toggle(string text, bool value, Action<bool> set)
    {
        var item = new ToggleMenuFlyoutItem { Text = text, IsChecked = value };
        item.Click += (_, _) => set(item.IsChecked);
        return item;
    }
}
