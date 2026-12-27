using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Windows.Graphics;

namespace Wedged.WinUI;

public sealed partial class MainWindow : Window
{
    public MainWindow()
    {
        InitializeComponent();

        Title = "Wedged";
        ExtendsContentIntoTitleBar = true;

        if (AppWindow is not null)
        {
            AppWindow.Title = "Wedged";
            AppWindow.SetIcon("Assets/AppIcon.ico");

            // 100% frameless window: collapse native persistent titlebar & caption buttons completely.
            // Auto-revealing floating caption controls live inside MainPage (WindowCaptionOverlay),
            // and the left sidebar blank space is registered as NonClientRegionKind.Caption.
            AppWindow.TitleBar.ExtendsContentIntoTitleBar = true;
            AppWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Collapsed;
            AppWindow.TitleBar.ButtonBackgroundColor = Colors.Transparent;
            AppWindow.TitleBar.ButtonInactiveBackgroundColor = Colors.Transparent;

            var display = DisplayArea.GetFromWindowId(AppWindow.Id, DisplayAreaFallback.Primary);
            var work = display.WorkArea;
            var targetWidth = Math.Clamp((int)(work.Width * 0.78), Math.Min(1280, work.Width), work.Width);
            var targetHeight = Math.Clamp((int)(work.Height * 0.84), Math.Min(820, work.Height), work.Height);
            var x = work.X + (work.Width - targetWidth) / 2;
            var y = work.Y + (work.Height - targetHeight) / 2;
            AppWindow.MoveAndResize(new RectInt32(x, y, targetWidth, targetHeight));
        }
    }

    internal void LoadMainPage() => RootFrame.Navigate(typeof(MainPage), this);
}
