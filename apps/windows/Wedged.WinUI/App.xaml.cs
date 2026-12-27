using Microsoft.UI.Xaml;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI;

public partial class App : Application
{
    public static App CurrentApp => (App)Current;

    public IWedgedCoreService CoreService { get; private set; } = new InMemoryFallbackCoreService();
    public IPlatformServiceRegistry? PlatformServices { get; private set; }
    public Window? MainWindowInstance { get; private set; }

    public App()
    {
        InitializeComponent();
    }

    public void ConfigureCoreService(IWedgedCoreService service) => CoreService = service;
    public void ConfigurePlatformServices(IPlatformServiceRegistry registry) => PlatformServices = registry;

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        MainWindowInstance = new MainWindow();
        MainWindowInstance.Activate();
    }
}
