using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Controls;

/// <summary>Identical resting chrome for the live pill and its two inert paging neighbors.</summary>
public sealed partial class CapsuleFace : UserControl
{
    internal Button AddressButton => Trigger;
    internal Button ShieldButton => Shield;
    internal Button TabsButton => TabCount;
    internal Button NewTabButton => NewTab;
    internal Button MenuButton => Tools;

    public CapsuleFace() => InitializeComponent();

    protected override AutomationPeer OnCreateAutomationPeer() => new FrameworkElementAutomationPeer(this);

    internal void SetAutomation(bool narrow, bool compact)
    {
        AutomationProperties.SetAutomationId(Trigger, compact ? "" : "OmniBarTrigger");
        AutomationProperties.SetAutomationId(Shield, "AdblockShieldButton");
        AutomationProperties.SetAutomationId(TabCount, "CapsuleTabCountButton");
        AutomationProperties.SetAutomationId(NewTab, narrow ? "NewTabButton" : "");
        AutomationProperties.SetAutomationId(Tools, "CapsuleMenuButton");
    }

    internal void Bind(TabNodeSnapshot? tab, int count, AdblockSummary adblock)
    {
        CapsuleDomainText.Text = tab?.IsLocalProject == true && !string.IsNullOrWhiteSpace(tab.Title)
            ? tab.Title : WedgedUiHelpers.ExtractDisplayHost(tab?.Url);
        CapsuleSecurityIcon.Glyph = tab?.IsLocalProject == true ? "\uE8B7"
            : WedgedUiHelpers.IsSecureUrl(tab?.Url) ? "\uE72E" : "\uE774";
        CapsuleTabCountText.Text = count.ToString();
        var blocked = tab?.BlockedCount > 0 ? tab.BlockedCount : adblock.TotalBlockedCount;
        BlockedCount.Text = blocked > 99 ? "99+" : blocked.ToString();
        var key = adblock.Enabled && !adblock.CurrentSiteAllowlisted ? "WedgedShieldActiveBrush" : "WedgedShieldMutedBrush";
        if (Application.Current.Resources.TryGetValue(key, out var value) && value is Brush brush)
            CapsuleShieldIcon.Foreground = brush;
    }

    internal void SetNarrowAmount(double t)
    {
        TabCount.Visibility = NewTab.Visibility = Tools.Visibility = t > 0 ? Visibility.Visible : Visibility.Collapsed;
        TabCount.Opacity = NewTab.Opacity = Tools.Opacity = t;
        TabCount.Width = NewTab.Width = Tools.Width = 34 * t;
        Chrome.ColumnSpacing = 4 * t;
        Handle.Opacity = 0.45 * t;
        LabelGrid.Margin = new Thickness(0, 4 * t, 0, 0);
        Shield.Width = 52 - 18 * t;
        BlockedCount.Visibility = t < 1 ? Visibility.Visible : Visibility.Collapsed;
        BlockedCount.Opacity = 1 - t;
    }
}
