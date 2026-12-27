using System.Diagnostics;
using Microsoft.UI.Xaml;
using Microsoft.Windows.AppNotifications;
using Microsoft.Windows.AppNotifications.Builder;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Windows;

namespace Wedged.WinUI.Services;

internal sealed class PwaService(IWedgedCoreService core, WebView2HostService host) : IPwaService
{
    private readonly HashSet<PwaWindow> _windows = new();
    private bool _registered;

    public async Task<PwaAppInfo?> InstallCurrentPageAsPwaAsync(Window hostWindow)
    {
        var candidate = await host.ProbeActivePageManifestAsync();
        return candidate is null ? null : await InstallPwaAsync(candidate);
    }

    public Task<PwaAppInfo> InstallPwaAsync(PwaManifestCandidate candidate)
    {
        var icons = Directory.CreateDirectory(Path.Combine(host.UserDataFolder, "PwaIcons"));
        var app = core.PreparePwaInstall(candidate, icons.FullName);
        var name = string.Concat(app.Name.Where(c => !Path.GetInvalidFileNameChars().Contains(c)).Take(80)).Trim(' ', '.');
        if (string.IsNullOrEmpty(name)) name = "Wedged App";
        var file = $"{name}.lnk";
        var desktop = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), file);
        var programs = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), file);
        PwaShell.CreateShortcuts(app, desktop, programs);
        core.UpdatePwaShortcutPath(app.Id, programs);
        return Task.FromResult(app with { ShortcutPath = programs });
    }

    internal PwaWindow CreateWindow(PwaAppInfo app)
    {
        var window = new PwaWindow(app);
        _windows.Add(window);
        window.Closed += (_, _) => _windows.Remove(window);
        return window;
    }

    public async Task LaunchPwaWindowAsync(PwaAppInfo app)
    {
        var window = CreateWindow(app);
        window.Activate();
        await window.StartAsync(host);
    }

    public void ShowForegroundToast(string title, string body, string? originHost = null)
    {
        try
        {
            var manager = AppNotificationManager.Default;
            if (!_registered)
            {
                manager.Register();
                _registered = true;
            }
            var builder = new AppNotificationBuilder().AddText(title).AddText(body);
            if (!string.IsNullOrEmpty(originHost)) builder.SetAttributionText(originHost);
            manager.Show(builder.BuildNotification());
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }
}
