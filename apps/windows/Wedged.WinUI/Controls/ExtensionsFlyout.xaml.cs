using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Wedged.WinUI.Contracts;
using Windows.Foundation;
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

    internal event Action<Flyout>? PopupCreated;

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
        var root = XamlRoot;
        if (_suppressHostDismiss || sender is not FrameworkElement { Tag: string id } anchor ||
            root?.Content is not FrameworkElement rootElement) return;

        try
        {
            // Showing at the root dismisses the extensions menu and unloads the anchor.
            var anchorBounds = anchor.TransformToVisual(rootElement)
                .TransformBounds(new Rect(0, 0, anchor.ActualWidth, anchor.ActualHeight));
            SuppressHostDismiss(true);
            while (rootElement.IsLoaded && root.IsHostVisible)
            {
                var rootSize = root.Size;
                var (hostWidth, hostHeight) = GetPopupSize(rootSize);
                var content = _extensions == null ? null :
                    await _extensions.CreateExtensionPopupElementAsync(id, hostWidth, hostHeight)
                        .WaitAsync(TimeSpan.FromSeconds(5));
                if (content == null)
                {
                    ShowStatus(Pick("扩展已停用或没有弹出页面。", "This extension is disabled or has no popup."));
                    return;
                }

                // WebView2 initialization can span a window resize.
                if (root.Size != rootSize && content is FrameworkElement host)
                {
                    rootSize = root.Size;
                    (host.Width, host.Height) = GetPopupSize(rootSize);
                }

                // WinUI queues ShowAt until the parent flyout is allowed to close.
                SuppressHostDismiss(false);
                await ShowPopupAsync(rootElement, rootSize, anchorBounds, content);
                if (root.Size == rootSize) break;

                // Unloading closes WebView2. Recreate it once the drag settles.
                do
                {
                    rootSize = root.Size;
                    await Task.Delay(100);
                }
                while (root.Size != rootSize);
            }
        }
        catch (Exception ex)
        {
            ShowStatus(Pick($"无法打开扩展：{ex.Message}", $"Could not open extension. {ex.Message}"));
        }
        finally { SuppressHostDismiss(false); }
    }

    private static (double Width, double Height) GetPopupSize(Size rootSize)
    {
        const double idealWidth = 360.0;
        // Let the minimum yield to the gutters on exceptionally small roots.
        var availableWidth = Math.Max(0.0, rootSize.Width - 26.0);
        var availableHeight = Math.Max(0.0, rootSize.Height - 30.0);
        return (Math.Clamp(idealWidth, Math.Min(220.0, availableWidth), availableWidth),
                Math.Clamp(500.0, Math.Min(240.0, availableHeight), availableHeight));
    }

    private async Task ShowPopupAsync(FrameworkElement rootElement, Size rootSize, Rect anchorBounds, UIElement content)
    {
        var root = rootElement.XamlRoot;
        var (hostWidth, hostHeight) = GetPopupSize(rootSize);
        var maxX = Math.Max(12.0, rootSize.Width - 12.0 - (hostWidth + 2.0));
        var maxY = Math.Max(12.0, rootSize.Height - 12.0 - (hostHeight + 2.0));
        var x = Math.Clamp(anchorBounds.Right + 8.0, 12.0, maxX);
        var y = Math.Clamp(anchorBounds.Top, 12.0, maxY);

        var style = new Style(typeof(FlyoutPresenter))
        {
            BasedOn = (Style)Resources["ExtensionPopupPresenterStyle"],
            Setters =
            {
                new Setter(MaxWidthProperty, Math.Max(224.0, rootSize.Width - 20.0)),
                new Setter(MaxHeightProperty, Math.Max(244.0, rootSize.Height - 24.0))
            }
        };
        var popup = new Flyout
        {
            ShouldConstrainToRootBounds = true,
            FlyoutPresenterStyle = style,
            Content = new Border { CornerRadius = new CornerRadius(9), Child = content }
        };
        PopupCreated?.Invoke(popup);
        var opened = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var closed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        popup.Closed += (_, _) => closed.TrySetResult();
        // ShowAt can still be queued behind the parent's closing animation.
        popup.Opened += (_, _) =>
        {
            if (!opened.TrySetResult() || root.Size != rootSize) popup.Hide();
        };
        void OnRootChanged(XamlRoot sender, XamlRootChangedEventArgs args)
        {
            if (sender.Size != rootSize) popup.Hide();
        }

        root.Changed += OnRootChanged;
        try
        {
            popup.ShowAt(rootElement, new FlyoutShowOptions
            {
                Position = new Point(x, y),
                Placement = FlyoutPlacementMode.BottomEdgeAlignedLeft
            });
            // Limit only the opening animation. An open popup can stay up indefinitely.
            await Task.WhenAny(opened.Task, closed.Task).WaitAsync(TimeSpan.FromSeconds(5));
            await closed.Task;
        }
        finally
        {
            root.Changed -= OnRootChanged;
            // Reject a queued Opened event if ShowAt timed out or failed.
            if (opened.TrySetCanceled()) popup.Hide();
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
