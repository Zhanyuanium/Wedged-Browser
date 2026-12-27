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
        SetTitleBar(AppTitleBar);

        if (AppWindow is not null)
        {
            AppWindow.Title = "Wedged";
            AppWindow.SetIcon("Assets/AppIcon.ico");
            AppWindow.TitleBar.PreferredHeightOption = TitleBarHeightOption.Standard;
            AppWindow.Resize(new SizeInt32(1280, 820));
        }

        RootFrame.Navigate(typeof(MainPage), this);
    }
}
