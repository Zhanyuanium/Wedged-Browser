using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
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

    public SettingsDialog(IWedgedCoreService coreService, IPlatformServiceRegistry? platformServices)
    {
        _coreService = coreService;
        _platformServices = platformServices;
        InitializeComponent();

        BuildSettingsUi();
        PopulateDiagnostics();
    }

    private void BuildSettingsUi()
    {
        DynamicSettingsHost.Children.Clear();
        var descriptors = _coreService.GetSettings();

        string? currentSection = null;
        StackPanel? sectionList = null;

        foreach (var setting in descriptors)
        {
            if (!string.Equals(currentSection, setting.Section, StringComparison.Ordinal))
            {
                currentSection = setting.Section;

                var header = new TextBlock
                {
                    Text = currentSection.ToUpperInvariant(),
                    FontSize = 11,
                    FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                    Margin = new Thickness(2, DynamicSettingsHost.Children.Count == 0 ? 0 : 6, 0, 2),
                };
                if (Application.Current.Resources.TryGetValue("WedgedSecondaryTextBrush", out var secBrush) && secBrush is Brush b)
                {
                    header.Foreground = b;
                }
                DynamicSettingsHost.Children.Add(header);

                sectionList = new StackPanel { Spacing = 8 };
                DynamicSettingsHost.Children.Add(sectionList);
            }

            if (setting.Kind == SettingItemKind.Section)
            {
                continue;
            }

            var card = CreateSettingRow(setting);
            sectionList?.Children.Add(card);
        }
    }

    private Border CreateSettingRow(SettingDescriptor setting)
    {
        var rowGrid = new Grid { ColumnSpacing = 14 };
        rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var labelPanel = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        labelPanel.Children.Add(new TextBlock
        {
            Text = setting.Title,
            FontSize = 13,
            FontWeight = Microsoft.UI.Text.FontWeights.Medium,
            TextWrapping = TextWrapping.Wrap,
        });

        if (!string.IsNullOrWhiteSpace(setting.Description))
        {
            var desc = new TextBlock
            {
                Text = setting.Description,
                FontSize = 11,
                Opacity = 0.72,
                TextWrapping = TextWrapping.Wrap,
            };
            labelPanel.Children.Add(desc);
        }

        Grid.SetColumn(labelPanel, 0);
        rowGrid.Children.Add(labelPanel);

        FrameworkElement control = setting.Kind switch
        {
            SettingItemKind.Toggle => CreateToggleControl(setting),
            SettingItemKind.Choice => CreateChoiceControl(setting),
            SettingItemKind.Text => CreateTextControl(setting),
            SettingItemKind.Action => CreateActionControl(setting),
            _ => new TextBlock { Text = setting.StringValue, VerticalAlignment = VerticalAlignment.Center },
        };

        control.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(control, 1);
        rowGrid.Children.Add(control);

        var border = new Border
        {
            Padding = new Thickness(12, 10, 12, 10),
            CornerRadius = new CornerRadius(10),
            BorderThickness = new Thickness(1),
            Child = rowGrid,
        };

        if (Application.Current.Resources.TryGetValue("WedgedCardFillBrush", out var fill) && fill is Brush fillBrush)
        {
            border.Background = fillBrush;
        }
        if (Application.Current.Resources.TryGetValue("WedgedHairlineBrush", out var stroke) && stroke is Brush strokeBrush)
        {
            border.BorderBrush = strokeBrush;
        }

        return border;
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
        var combo = new ComboBox { MinWidth = 112 };
        foreach (var choice in setting.Choices)
        {
            combo.Items.Add(choice);
        }
        combo.SelectedItem = setting.StringValue;
        var key = setting.Key;
        combo.SelectionChanged += (_, _) =>
        {
            if (combo.SelectedItem is string val)
            {
                _coreService.UpdateSetting(key, val);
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
            Width = 180,
        };
        var key = setting.Key;
        box.LostFocus += (_, _) =>
        {
            _coreService.UpdateSetting(key, box.Text);
            PopulateDiagnostics();
        };
        return box;
    }

    private Button CreateActionControl(SettingDescriptor setting)
    {
        var btn = new Button
        {
            Content = string.IsNullOrWhiteSpace(setting.StringValue) ? "Run" : setting.StringValue,
            CornerRadius = new CornerRadius(8),
        };
        var key = setting.Key;
        btn.Click += (_, _) =>
        {
            _coreService.UpdateSetting(key, "invoke");
            PopulateDiagnostics();
        };
        return btn;
    }

    private void PopulateDiagnostics()
    {
        var vm = _coreService.GetViewModel();
        DeviceNodeText.Text = vm.DeviceNodeId;
        SyncOpsText.Text = vm.SyncPendingOpCount.ToString();

        var active = 0;
        var suspended = 0;
        var disposed = 0;
        foreach (var space in vm.Spaces)
        {
            foreach (var tab in space.PinnedTabs)
            {
                IncrementTier(tab.MemoryTier, ref active, ref suspended, ref disposed);
            }
            foreach (var tab in space.TreeTabs)
            {
                IncrementTier(tab.MemoryTier, ref active, ref suspended, ref disposed);
            }
        }

        MemoryTiersText.Text = $"{active} Active · {suspended} Suspended · {disposed} Disposed";

        if (_platformServices is not null)
        {
            var bytes = _platformServices.WebViewHost.GetEstimatedPrivateMemoryBytes();
            PrivateRamText.Text = WedgedUiHelpers.FormatBytes(bytes);
        }
        else
        {
            PrivateRamText.Text = "Preview Canvas (No WebView2 Service)";
        }

        SyncJsonText.Text = _coreService.GetSyncStatusJson();
    }

    private static void IncrementTier(TabMemoryTier tier, ref int active, ref int suspended, ref int disposed)
    {
        switch (tier)
        {
            case TabMemoryTier.Active:
                active++;
                break;
            case TabMemoryTier.Suspended:
                suspended++;
                break;
            case TabMemoryTier.Disposed:
                disposed++;
                break;
        }
    }
}
