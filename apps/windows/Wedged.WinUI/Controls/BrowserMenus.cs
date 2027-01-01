using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Controls;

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
    public required Action OpenFile { get; init; }
    public required Action NewWindow { get; init; }
    public required Action TogglePanel { get; init; }
    public required Action Settings { get; init; }
    public required Action Forward { get; init; }
    public required Action Back { get; init; }
    public required Action<int, string> NavigateHistory { get; init; }
}

public static class BrowserMenus
{
    public static MenuFlyout Create(IEnumerable<ChromeEntry> entries, BrowserMenuActions actions,
        AdblockSummary blocking, bool web, IReadOnlyList<PwaAppInfo> apps, Action<PwaAppInfo> launch)
    {
        var menu = new MenuFlyout();
        Fill(menu.Items, entries);
        return menu;

        void Fill(IList<MenuFlyoutItemBase> items, IEnumerable<ChromeEntry> nodes)
        {
            foreach (var node in nodes.Where(n => n.Visible))
            {
                if (node.IsSeparator)
                {
                    items.Add(new MenuFlyoutSeparator());
                    continue;
                }
                if (node.Children.Length != 0 || node.Id is "page.contentBlocking" or "more.webApps")
                {
                    var sub = Submenu(node.Label, node.Id switch
                    {
                        "page.contentBlocking" => "\uEA18",
                        "more.webApps" => "\uE71D",
                        _ => "\uE774"
                    });
                    sub.IsEnabled = node.Enabled;
                    if (node.Children.Length != 0) Fill(sub.Items, node.Children);
                    else if (node.Id == "more.webApps")
                    {
                        foreach (var app in apps)
                            sub.Items.Add(Item(app.Name, "\uE774", () => launch(app)));
                    }
                    else
                    {
                        if (web) sub.Items.Add(Toggle(WedgedStrings.Get("blocking.protectSite"),
                            !blocking.CurrentSiteAllowlisted, actions.SetSiteProtection));
                        sub.Items.Add(Toggle(WedgedStrings.Get("adblock.enabled.title"), blocking.Enabled, actions.SetGlobalBlocking));
                        ToolTipService.SetToolTip(sub, WedgedStrings.Format("blocking.blocked", "count",
                            blocking.TotalBlockedCount.ToString("N0")));
                    }
                    items.Add(sub);
                    continue;
                }
                (string glyph, Action handler, string? shortcut) = node.Id switch
                {
                    "page.share" => ("\uE72D", actions.Share, null),
                    "page.copyLink" => ("\uE8C8", actions.CopyLink, null),
                    "tab.pin" => ("\uE718", actions.TogglePin, null),
                    "page.find" => ("\uE721", actions.FindInPage, "Ctrl+F"),
                    "page.extensions" => ("\uEA86", actions.Extensions, null),
                    "page.installPwa" => ("\uE896", actions.InstallAsWebApp, null),
                    "page.devtools" => ("\uEC7A", actions.DeveloperTools, "F12"),
                    "more.privateWindow" => ("\uE727", actions.PrivateWindow, "Ctrl+Shift+N"),
                    "more.history" => ("\uE81C", actions.History, "Ctrl+H"),
                    "more.downloads" => ("\uE896", actions.Downloads, "Ctrl+J"),
                    "more.openSidebar" or "more.closeSidebar" or "more.openTabList" or "more.closeTabList"
                        => ("\uE8A0", actions.TogglePanel, "Ctrl+S"),
                    "more.settings" => ("\uE713", actions.Settings, "Ctrl+,"),
                    "more.newWindow" => ("\uE78B", actions.NewWindow, "Ctrl+N"),
                    "more.openFile" => ("\uE8E5", actions.OpenFile, null),
                    _ => throw new InvalidOperationException(node.Id)
                };
                items.Add(Item(node.Label, glyph, handler, shortcut, node.Enabled));
            }
        }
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
