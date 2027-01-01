using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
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
        WedgedStrings.Localize(this, Refresh);
    }

    private void Refresh()
    {
        Title = WedgedStrings.Settings;
        CloseButtonText = WedgedStrings.Get("common.done");
        AutomationProperties.SetName(this, WedgedStrings.Settings);
        Diagnostics.Header = WedgedStrings.Get("settings.syncStatus");
        DeviceLabel.Text = WedgedStrings.Get("settings.sync");
        TabsLabel.Text = WedgedStrings.Get("tab.tabs");
        RamLabel.Text = WedgedStrings.Get("devtools.memory");
        DynamicSettingsHost.Children.Clear();
        BuildSettingsUi();
        PopulateDiagnostics();
    }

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
                Text = group.Key,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Margin = new Thickness(2, 0, 0, 2)
            });
            foreach (var setting in group) section.Children.Add(CreateSettingRow(setting));
            DynamicSettingsHost.Children.Add(section);
        }
    }

    private Border CreateSettingRow(SettingDescriptor setting)
    {
        var (title, description) = (setting.Title, setting.Description);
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
            SettingItemKind.Choice when setting.Key is "memory.suspendAfterSeconds" or "memory.disposeAfterSeconds"
                => CreateDelaySlider(setting),
            SettingItemKind.Choice => CreateChoiceControl(setting),
            _ => CreateTextControl(setting)
        };
        AutomationProperties.SetName(control, title);
        control.VerticalAlignment = VerticalAlignment.Center;
        var row = new Grid { ColumnSpacing = 12, RowSpacing = 8 };
        if (control is TextBox or Slider)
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

    private Slider CreateDelaySlider(SettingDescriptor setting)
    {
        var choices = setting.Choices;
        var slider = new Slider
        {
            Minimum = 0,
            Maximum = choices.Count - 1,
            StepFrequency = 1,
            TickFrequency = 1,
            TickPlacement = TickPlacement.BottomRight,
            SnapsTo = SliderSnapsTo.Ticks,
            IsThumbToolTipEnabled = false,
            Value = Math.Max(0, choices.ToList().IndexOf(setting.StringValue))
        };
        AutomationProperties.SetAutomationId(slider, setting.Key);
        void Display(int index)
        {
            var label = setting.ChoiceLabels?.ElementAtOrDefault(index) ?? choices[index];
            slider.Header = label;
            AutomationProperties.SetItemStatus(slider, label);
        }
        Display((int)slider.Value);
        slider.ValueChanged += (_, args) =>
        {
            var index = (int)args.NewValue;
            Display(index);
            _coreService.UpdateSetting(setting.Key, choices[index]);
        };
        return slider;
    }

    private ComboBox CreateChoiceControl(SettingDescriptor setting)
    {
        var key = setting.Key;
        var combo = new ComboBox { MinWidth = 112, MaxWidth = 200 };
        var selected = setting.StringValue;
        for (var i = 0; i < setting.Choices.Count; i++)
        {
            var raw = setting.Choices[i];
            var label = setting.ChoiceLabels?.ElementAtOrDefault(i) ?? raw;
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
        DeviceNodeText.Text = WedgedStrings.Format("settings.pending", "count", vm.SyncPendingOpCount.ToString("N0"))
            .Replace("{device}", vm.DeviceNodeId);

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

        MemoryTiersText.Text = $"{active} · {WedgedStrings.Get("tab.suspended")} {suspended} · {WedgedStrings.Get("tab.disposed")} {disposed}";
        PrivateRamText.Text = _platformServices is null ? string.Empty :
            WedgedUiHelpers.FormatBytes(_platformServices.WebViewHost.GetEstimatedPrivateMemoryBytes());
        SyncJsonText.Text = _coreService.GetSyncStatusJson();
    }
}
