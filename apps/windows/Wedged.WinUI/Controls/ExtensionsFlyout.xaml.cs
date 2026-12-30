using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Wedged.WinUI.Contracts;
using static Wedged.WinUI.Controls.WedgedStrings;

namespace Wedged.WinUI.Controls;

public sealed partial class ExtensionsFlyout : UserControl
{
    private IWedgedCoreService? _coreService;
    private IExtensionHostService? _extensions;
    private Window? _hostWindow;
    private Flyout? _hostFlyout;
    private Popup? _hostPopup;
    private bool _suppressHostDismiss;
    private bool _isBinding;

    public ExtensionsFlyout()
    {
        InitializeComponent();
        Heading.Text = Pick("扩展", "Extensions");
        PackageLabel.Text = Pick("安装 .crx / .zip", "Install .crx / .zip");
        FolderLabel.Text = Pick("加载扩展文件夹", "Load folder");
        EmptyLabel.Text = Pick("尚未安装扩展", "No extensions installed yet");
        AutomationProperties.SetName(this, Heading.Text);
        AutomationProperties.SetName(InstallExtensionButton, PackageLabel.Text);
        AutomationProperties.SetName(LoadFolderButton, FolderLabel.Text);
    }

    public void AttachHostFlyout(Flyout flyout)
    {
        if (_hostFlyout == flyout) return;
        if (_hostFlyout != null) _hostFlyout.Closing -= OnHostClosing;
        _hostFlyout = flyout;
        flyout.Closing += OnHostClosing;
    }

    private void OnHostClosing(FlyoutBase sender, FlyoutBaseClosingEventArgs args)
    {
        if (_suppressHostDismiss) args.Cancel = true;
    }

    private void SuppressHostDismiss(bool suppress)
    {
        _suppressHostDismiss = suppress;
        if (!suppress)
        {
            if (_hostPopup != null) _hostPopup.IsLightDismissEnabled = true;
            _hostPopup = null;
            return;
        }
        if (_hostFlyout != null || XamlRoot == null) return;
        // A programmatic Flyout need not have an attached FlyoutBase property.
        // Match only the popup containing this control, never a sibling popup.
        var popups = VisualTreeHelper.GetOpenPopupsForXamlRoot(XamlRoot);
        for (DependencyObject? node = this; node != null; node = VisualTreeHelper.GetParent(node))
        {
            if (popups.FirstOrDefault(p => p.Child == node) is not { IsLightDismissEnabled: true } popup) continue;
            popup.IsLightDismissEnabled = false;
            _hostPopup = popup;
            break;
        }
    }

    public void Configure(IWedgedCoreService coreService, IPlatformServiceRegistry? platformServices, Window? hostWindow)
    {
        _coreService = coreService;
        _extensions = platformServices?.Extensions;
        _hostWindow = hostWindow;
        InstallExtensionButton.IsEnabled = LoadFolderButton.IsEnabled = _extensions != null && hostWindow != null;
        Refresh();
    }

    public void Refresh()
    {
        if (_coreService == null) return;
        _isBinding = true;
        try
        {
            var items = _coreService.GetViewModel().Extensions.Select(ext => new ExtensionFlyoutItem(ext)).ToList();
            ExtensionCountText.Text = Pick($"已安装 {items.Count} 个", $"{items.Count} installed");
            EmptyState.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            ExtensionsRepeater.ItemsSource = items;
        }
        finally { _isBinding = false; }
    }

    private async void OnInstallClick(object sender, RoutedEventArgs e)
    {
        if (_suppressHostDismiss || _extensions == null || _hostWindow == null) return;
        try
        {
            SuppressHostDismiss(true);
            StatusMessageText.Visibility = Visibility.Collapsed;
            var installed = ReferenceEquals(sender, LoadFolderButton)
                ? await _extensions.PickAndInstallExtensionFolderAsync(_hostWindow)
                : await _extensions.PickAndInstallExtensionAsync(_hostWindow);
            if (installed == null) return;
            Refresh();
            ShowStatus(Pick($"已安装 {installed.Name}。", $"Installed {installed.Name}."));
        }
        catch (Exception ex) { ShowStatus(Pick($"安装失败：{ex.Message}", $"Installation failed. {ex.Message}")); }
        finally { SuppressHostDismiss(false); }
    }

    private async void OnExtensionToggled(object sender, RoutedEventArgs e)
    {
        if (_isBinding || _coreService == null || sender is not ToggleSwitch { IsLoaded: true, Tag: string id } toggle)
            return;
        try
        {
            if (_coreService.GetViewModel().Extensions.FirstOrDefault(ext => ext.ExtensionId == id)?.Enabled == toggle.IsOn)
                return;
            toggle.IsEnabled = false;
            if (_extensions != null) await _extensions.SetExtensionEnabledAsync(id, toggle.IsOn);
            else _coreService.SetExtensionEnabled(id, toggle.IsOn);
            StatusMessageText.Visibility = Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            Refresh();
            ShowStatus(Pick($"切换失败：{ex.Message}", $"Could not change extension state. {ex.Message}"));
        }
        finally { toggle.IsEnabled = true; }
    }

    private async void OnRemoveClick(object sender, RoutedEventArgs e)
    {
        if (_coreService == null || sender is not Button { Tag: string id } button) return;
        try
        {
            button.IsEnabled = false;
            if (_extensions != null) await _extensions.RemoveExtensionAsync(id);
            else _coreService.RemoveExtension(id);
            ShowStatus(Pick("已移除扩展。", "Extension removed."));
        }
        catch (Exception ex) { ShowStatus(Pick($"移除失败：{ex.Message}", $"Removal failed. {ex.Message}")); }
        finally
        {
            button.IsEnabled = true;
            Refresh();
        }
    }

    private async void OnOpenPopupClick(object sender, RoutedEventArgs e)
    {
        if (_suppressHostDismiss || sender is not FrameworkElement { Tag: string id } anchor) return;
        try
        {
            SuppressHostDismiss(true);
            var content = _extensions == null ? null : await _extensions.CreateExtensionPopupElementAsync(id);
            if (content == null)
            {
                ShowStatus(Pick("扩展已停用或没有弹出页面。", "This extension is disabled or has no popup."));
                SuppressHostDismiss(false);
                return;
            }
            var popup = new Flyout
            {
                ShouldConstrainToRootBounds = true,
                Placement = FlyoutPlacementMode.RightEdgeAlignedTop,
                Content = content
            };
            popup.Closed += (_, _) => SuppressHostDismiss(false);
            popup.ShowAt(anchor);
        }
        catch (Exception ex)
        {
            SuppressHostDismiss(false);
            ShowStatus(Pick($"无法打开扩展：{ex.Message}", $"Could not open extension. {ex.Message}"));
        }
    }

    private void ShowStatus(string message)
    {
        StatusMessageText.Text = message;
        StatusMessageText.Visibility = Visibility.Visible;
    }
}

public sealed class ExtensionFlyoutItem(InstalledExtensionInfo info)
{
    public ExtensionDisplayItem Item { get; } = new(info);
    public string ToggleLabel => Pick($"启用 {Item.Name}", $"Enable {Item.Name}");
    public string RemoveLabel => Pick($"移除 {Item.Name}", $"Remove {Item.Name}");

    public UIElement Icon
    {
        get
        {
            if (info.IconPath is { Length: > 0 } relative && !Path.IsPathRooted(relative))
            {
                try
                {
                    var root = Path.TrimEndingDirectorySeparator(Path.GetFullPath(info.UnpackedDir)) + Path.DirectorySeparatorChar;
                    var path = Path.GetFullPath(relative, root);
                    if (path.StartsWith(root, StringComparison.OrdinalIgnoreCase) && File.Exists(path))
                    {
                        // Decode before closing the stream so uninstall never waits on a file handle.
                        using var stream = File.OpenRead(path).AsRandomAccessStream();
                        var bitmap = new BitmapImage { DecodePixelWidth = 64 };
                        bitmap.SetSource(stream);
                        return new Image { Source = bitmap, Width = 28, Height = 28 };
                    }
                }
                catch (Exception ex) { Debug.WriteLine(ex); }
            }
            return new Border
            {
                Width = 30, Height = 30, CornerRadius = new CornerRadius(8),
                Background = (Brush)Application.Current.Resources["WedgedRowSelectedBrush"],
                Child = new TextBlock
                {
                    Text = Item.Monogram, HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold
                }
            };
        }
    }
}
