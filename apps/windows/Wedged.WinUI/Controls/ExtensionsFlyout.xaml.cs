using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Controls;

/// <summary>
/// Manages installed MV3 / CRX3 extensions, enable/disable toggles, removal,
/// installation, and non-stealing Flyout hosting for live extension popups.
/// </summary>
public sealed partial class ExtensionsFlyout : UserControl
{
    private IWedgedCoreService? _coreService;
    private IPlatformServiceRegistry? _platformServices;
    private Window? _hostWindow;
    private bool _isBinding;

    public ExtensionsFlyout()
    {
        InitializeComponent();
    }

    public void Configure(
        IWedgedCoreService coreService,
        IPlatformServiceRegistry? platformServices,
        Window? hostWindow)
    {
        _coreService = coreService;
        _platformServices = platformServices;
        _hostWindow = hostWindow;
        Refresh();
    }

    public void Refresh()
    {
        if (_coreService is null)
        {
            return;
        }

        _isBinding = true;
        try
        {
            var vm = _coreService.GetViewModel();
            var items = new List<ExtensionDisplayItem>(vm.Extensions.Count);
            foreach (var ext in vm.Extensions)
            {
                items.Add(new ExtensionDisplayItem(ext));
            }

            ExtensionCountText.Text = items.Count == 1 ? "1 installed" : $"{items.Count} installed";
            EmptyStateCard.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            ExtensionsRepeater.ItemsSource = items;
        }
        finally
        {
            _isBinding = false;
        }
    }

    private async void OnInstallClick(object sender, RoutedEventArgs e)
    {
        if (_coreService is null)
        {
            return;
        }

        try
        {
            if (_platformServices is not null && _hostWindow is not null)
            {
                var installed = await _platformServices.Extensions.PickAndInstallExtensionAsync(_hostWindow);
                if (installed is not null)
                {
                    ShowStatus($"Installed {installed.Name} v{installed.Version}.");
                    Refresh();
                }
            }
            else
            {
                // Graceful fallback when running standalone UI preview without WebView2 host service
                var demo = _coreService.InstallExtensionPackage("Wedged Sample MV3.crx", "extensions");
                ShowStatus($"Preview mode: registered \"{demo.Name}\".");
                Refresh();
            }
        }
        catch (Exception ex)
        {
            ShowStatus($"Install failed: {ex.Message}");
        }
    }

    private async void OnExtensionToggled(object sender, RoutedEventArgs e)
    {
        if (_isBinding || _coreService is null || sender is not ToggleSwitch { Tag: string extId } toggle)
        {
            return;
        }

        try
        {
            if (_platformServices is not null)
            {
                await _platformServices.Extensions.SetExtensionEnabledAsync(extId, toggle.IsOn);
            }
            else
            {
                _coreService.SetExtensionEnabled(extId, toggle.IsOn);
            }
        }
        catch (Exception ex)
        {
            ShowStatus($"Toggle failed: {ex.Message}");
        }
    }

    private async void OnRemoveClick(object sender, RoutedEventArgs e)
    {
        if (_coreService is null || sender is not FrameworkElement { Tag: string extId })
        {
            return;
        }

        try
        {
            if (_platformServices is not null)
            {
                await _platformServices.Extensions.RemoveExtensionAsync(extId);
            }
            else
            {
                _coreService.RemoveExtension(extId);
            }

            ShowStatus("Extension removed.");
            Refresh();
        }
        catch (Exception ex)
        {
            ShowStatus($"Remove failed: {ex.Message}");
        }
    }

    private async void OnOpenPopupClick(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string extId } anchor)
        {
            return;
        }

        try
        {
            UIElement? popupContent = null;
            if (_platformServices is not null)
            {
                popupContent = await _platformServices.Extensions.CreateExtensionPopupElementAsync(extId, 380, 520);
            }

            if (popupContent is null)
            {
                popupContent = new Border
                {
                    Width = 300,
                    Padding = new Thickness(14),
                    CornerRadius = new CornerRadius(10),
                    Child = new StackPanel
                    {
                        Spacing = 6,
                        Children =
                        {
                            new TextBlock
                            {
                                Text = "Extension Popup Host",
                                FontSize = 13,
                                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                            },
                            new TextBlock
                            {
                                Text = _platformServices is null
                                    ? "Live MV3 popup WebView renders here when WebView2 platform services are active."
                                    : "This extension does not declare a default action popup.",
                                FontSize = 12,
                                Opacity = 0.78,
                                TextWrapping = TextWrapping.Wrap,
                            },
                        },
                    },
                };
            }

            // Non-stealing Flyout keeps main window focus intact
            var popupFlyout = new Flyout
            {
                ShouldConstrainToRootBounds = true,
                Placement = FlyoutPlacementMode.RightEdgeAlignedTop,
                Content = popupContent,
            };
            popupFlyout.ShowAt(anchor);
        }
        catch (Exception ex)
        {
            ShowStatus($"Popup failed: {ex.Message}");
        }
    }

    private void ShowStatus(string message)
    {
        StatusMessageText.Text = message;
        StatusMessageText.Visibility = Visibility.Visible;
    }
}
