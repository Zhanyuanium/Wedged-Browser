using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Native Fluent 2 Settings dialog dynamically rendering <see cref="IWedgedCoreService.GetSettings"/>
/// alongside live CRDT sync status and 3-tier memory diagnostics.
/// </summary>
public sealed partial class SettingsDialog : ContentDialog
{
    private readonly IWedgedCoreService _coreService;
    private readonly IPlatformServiceRegistry? _platformServices;

    internal event Action? AddressPreferencesChanged;

    public SettingsDialog(IWedgedCoreService coreService, IPlatformServiceRegistry? platformServices)
    {
        _coreService = coreService;
        _platformServices = platformServices;
        InitializeComponent();
        Title = WedgedStrings.Settings;
        CloseButtonText = WedgedStrings.Pick("完成", "Done");
        AutomationProperties.SetName(this, WedgedStrings.Settings);
        Diagnostics.Header = WedgedStrings.Pick("同步与内存诊断", "Sync and memory diagnostics");
        DeviceLabel.Text = WedgedStrings.Pick("设备 ID", "Device ID");
        SyncLabel.Text = WedgedStrings.Pick("待同步操作", "Pending changes");
        TabsLabel.Text = WedgedStrings.Pick("标签页状态", "Tab status");
        RamLabel.Text = WedgedStrings.Pick("WebView2 内存", "WebView2 memory");
        BuildSettingsUi();
        PopulateDiagnostics();
    }

    private static string SectionName(string section) => section switch
    {
        "Interface" => WedgedStrings.Pick("界面", "Appearance"),
        "Address Bar" => WedgedStrings.Pick("地址栏", "Address bar"),
        "Privacy & Shield" => WedgedStrings.Pick("隐私与防护", "Privacy and protection"),
        "Memory Squeeze" => WedgedStrings.Pick("内存管理", "Memory management"),
        "Search" => WedgedStrings.Pick("搜索", "Search"),
        "Sync" or "Sync (E2EE Ready)" => WedgedStrings.Pick("同步", "Sync"),
        _ => section
    };

    private static (string Title, string Description) Labels(SettingDescriptor setting) => setting.Key switch
    {
        AddressBarSettings.StyleKey => (WedgedStrings.Pick("地址栏样式", "Address bar style"),
            WedgedStrings.Pick("单独显示，或合并到当前标签页。", "Show separately or merge into the active tab.")),
        AddressBarSettings.PositionKey => (WedgedStrings.Pick("地址栏位置", "Address bar position"),
            WedgedStrings.Pick("横向工具栏始终位于底部。", "The horizontal toolbar stays at the bottom.")),
        "ux.sidebarCollapsible" => (WedgedStrings.Pick("允许收起侧边栏", "Allow sidebar collapse"), ""),
        "adblock.enabled" => (WedgedStrings.Pick("拦截广告和跟踪器", "Block ads and trackers"), ""),
        "memory.suspendAfterSeconds" => (WedgedStrings.Pick("挂起闲置标签页", "Suspend idle tabs"),
            WedgedStrings.Pick("暂停后台标签页以节省内存。", "Pause background tabs to save memory.")),
        "memory.disposeAfterSeconds" => (WedgedStrings.Pick("释放闲置标签页", "Unload idle tabs"),
            WedgedStrings.Pick("释放内存并保留浏览历史。", "Free memory and keep navigation history.")),
        "ux.searchEngine" => (WedgedStrings.Pick("搜索引擎网址", "Search engine URL"),
            WedgedStrings.Pick("用 {query} 表示搜索词。", "Use {query} for the search terms.")),
        "sync.enabled" => (WedgedStrings.Pick("启用同步", "Enable sync"),
            WedgedStrings.Pick("配置中继服务器后即可同步。", "Sync when a relay is configured.")),
        _ => (setting.Title, setting.Description)
    };

    private void BuildSettingsUi()
    {
        var groups = _coreService.GetSettings()
            .Where(s => s.Kind is SettingItemKind.Toggle or SettingItemKind.Choice or SettingItemKind.Text)
            .GroupBy(s => s.Section);
        foreach (var group in groups)
        {
            var section = new StackPanel { Spacing = 6 };
            section.Children.Add(new TextBlock
            {
                Text = SectionName(group.Key),
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Margin = new Thickness(2, 0, 0, 2)
            });
            foreach (var setting in group) section.Children.Add(CreateSettingRow(setting));
            DynamicSettingsHost.Children.Add(section);
        }
    }

    private Border CreateSettingRow(SettingDescriptor setting)
    {
        var (title, description) = Labels(setting);
        var labels = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        labels.Children.Add(new TextBlock
        {
            Text = title,
            FontWeight = Microsoft.UI.Text.FontWeights.Medium,
            TextWrapping = TextWrapping.Wrap
        });
        if (!string.IsNullOrWhiteSpace(description))
        {
            labels.Children.Add(new TextBlock
            {
                Text = description,
                Style = (Style)Resources["SettingDescriptionStyle"]
            });
        }

        Control control = setting.Kind switch
        {
            SettingItemKind.Toggle => CreateToggleControl(setting),
            SettingItemKind.Choice => CreateChoiceControl(setting),
            _ => CreateTextControl(setting)
        };
        AutomationProperties.SetName(control, title);
        control.VerticalAlignment = VerticalAlignment.Center;
        var row = new Grid { ColumnSpacing = 12, RowSpacing = 8 };
        if (setting.Kind == SettingItemKind.Text)
        {
            row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            row.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            Grid.SetRow(control, 1);
        }
        else
        {
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            Grid.SetColumn(control, 1);
        }
        row.Children.Add(labels);
        row.Children.Add(control);
        return new Border { Style = (Style)Resources["SettingCardStyle"], Child = row };
    }

    private ToggleSwitch CreateToggleControl(SettingDescriptor setting)
    {
        var toggle = new ToggleSwitch
        {
            IsOn = setting.BoolValue,
            OnContent = string.Empty,
            OffContent = string.Empty,
            MinWidth = 0,
        };
        var key = setting.Key;
        toggle.Toggled += (_, _) =>
        {
            _coreService.UpdateSetting(key, toggle.IsOn ? "true" : "false");
            PopulateDiagnostics();
        };
        return toggle;
    }

    private ComboBox CreateChoiceControl(SettingDescriptor setting)
    {
        var key = setting.Key;
        var combo = new ComboBox { MinWidth = 112, MaxWidth = 200 };
        IReadOnlyList<string> choices = key switch
        {
            AddressBarSettings.StyleKey => new[] { AddressBarSettings.StyleIndependent, AddressBarSettings.StyleIntegrated },
            AddressBarSettings.PositionKey => new[] { AddressBarSettings.PositionBottom, AddressBarSettings.PositionTop },
            _ => setting.Choices
        };
        var selected = AddressBarSettings.NormalizeValue(key, setting.StringValue);
        foreach (var raw in choices)
        {
            var label = key switch
            {
                AddressBarSettings.StyleKey => raw == AddressBarSettings.StyleIntegrated
                    ? WedgedStrings.StyleMerged : WedgedStrings.StyleSeparate,
                AddressBarSettings.PositionKey => raw == AddressBarSettings.PositionTop
                    ? WedgedStrings.PositionTop : WedgedStrings.PositionBottom,
                "memory.suspendAfterSeconds" or "memory.disposeAfterSeconds"
                    when int.TryParse(raw, out var seconds) && seconds % 60 == 0 =>
                    WedgedStrings.Pick($"{seconds / 60} 分钟", $"{seconds / 60} min"),
                _ => raw
            };
            var item = new ComboBoxItem { Content = label, Tag = raw };
            combo.Items.Add(item);
            if (raw == selected) combo.SelectedItem = item;
        }
        combo.SelectionChanged += (_, _) =>
        {
            if (combo.SelectedItem is ComboBoxItem { Tag: string rawValue })
            {
                _coreService.UpdateSetting(key, rawValue);
                if (key is AddressBarSettings.StyleKey or AddressBarSettings.PositionKey)
                    AddressPreferencesChanged?.Invoke();
                PopulateDiagnostics();
            }
        };
        return combo;
    }

    private TextBox CreateTextControl(SettingDescriptor setting)
    {
        var box = new TextBox
        {
            Text = setting.StringValue,
            HorizontalAlignment = HorizontalAlignment.Stretch,
        };
        var key = setting.Key;
        box.LostFocus += (_, _) =>
        {
            _coreService.UpdateSetting(key, box.Text);
            PopulateDiagnostics();
        };
        return box;
    }

    private void PopulateDiagnostics()
    {
        var vm = _coreService.GetViewModel();
        DeviceNodeText.Text = vm.DeviceNodeId;
        SyncOpsText.Text = vm.SyncPendingOpCount.ToString("N0");

        var active = 0;
        var suspended = 0;
        var disposed = 0;
        foreach (var tab in vm.Spaces.SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs)))
        {
            switch (tab.MemoryTier)
            {
                case TabMemoryTier.Active: active++; break;
                case TabMemoryTier.Suspended: suspended++; break;
                case TabMemoryTier.Disposed: disposed++; break;
            }
        }

        MemoryTiersText.Text = WedgedStrings.Pick(
            $"{active} 个活动 · {suspended} 个已挂起 · {disposed} 个已释放",
            $"{active} active · {suspended} suspended · {disposed} unloaded");
        PrivateRamText.Text = _platformServices is null
            ? WedgedStrings.Pick("预览模式", "Preview mode")
            : WedgedUiHelpers.FormatBytes(_platformServices.WebViewHost.GetEstimatedPrivateMemoryBytes());
        SyncJsonText.Text = _coreService.GetSyncStatusJson();
    }
}
