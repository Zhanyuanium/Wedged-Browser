using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Services;

internal sealed class PlatformServiceRegistry : IPlatformServiceRegistry
{
    public IWebViewHostService WebViewHost { get; }
    public IExtensionHostService Extensions { get; }
    public IDevToolsService DevTools { get; }
    public ILocalProjectService LocalProjects { get; }
    public IPwaService Pwa { get; }

    internal PlatformServiceRegistry(IWedgedCoreService core, string? userDataDir)
    {
        var host = new WebView2HostService(core, userDataDir);
        WebViewHost = host;
        Extensions = new ExtensionHostService(core, host);
        DevTools = new DevToolsService(host);
        LocalProjects = new LocalProjectService(core, host);
        Pwa = new PwaService(core, host);
        host.Toast = Pwa.ShowForegroundToast;
    }
}
