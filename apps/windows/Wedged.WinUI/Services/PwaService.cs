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
    internal bool HasWindows => _windows.Count != 0;
    internal event Action? LastWindowClosed;
    private bool _registered;

    public async Task<PwaAppInfo?> InstallCurrentPageAsPwaAsync(Window hostWindow)
    {
        var candidate = await host.ProbeActivePageManifestAsync();
        return candidate is null ? null : await InstallPwaAsync(candidate);
    }

    public Task<PwaAppInfo> InstallPwaAsync(PwaManifestCandidate candidate)
    {
        var icons = Directory.CreateDirectory(AppPaths.IconDirectory);
        var app = core.PreparePwaInstall(candidate, icons.FullName);
        var (desktop, programs) = ShortcutPaths(app);
        PwaShell.CreateShortcuts(app, host.CustomUserDataFolder, desktop, programs);
        core.UpdatePwaShortcutPath(app.Id, programs);
        return Task.FromResult(app with { ShortcutPath = programs });
    }

    private static (string Desktop, string Programs) ShortcutPaths(PwaAppInfo app)
    {
        var name = string.Concat(app.Name.Where(c => !Path.GetInvalidFileNameChars().Contains(c)).Take(80)).Trim(' ', '.');
        if (string.IsNullOrEmpty(name)) name = "Wedged App";
        var file = $"{name}.lnk";
        return (Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), file),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Programs), file));
    }

    // Upgrade only links attributable to this profile. Never replace another
    // application's shortcut with the same display name or recreate a deleted desktop link.
    internal void RepairVirtualizedShortcuts()
    {
        if (AppPaths.PreviousCache is not { } cache) return;
        foreach (var app in core.ListPwaApps())
        {
            try
            {
                var (desktop, programs) = ShortcutPaths(app);
                if (app.ShortcutPath != programs || File.Exists(programs) || File.Exists(app.IconPath)) continue;
                var original = Path.Combine(cache, "Roaming", "Microsoft", "Windows", "Start Menu", "Programs",
                    Path.GetFileName(programs));
                if (!PwaShell.IsLegacyShortcut(original, app.Id)) continue;
                var oldIcons = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "Wedged", "UserData", "PwaIcons");
                if (Path.GetDirectoryName(app.IconPath) != oldIcons || Path.GetExtension(app.IconPath) != ".ico") continue;
                var icon = Path.Combine(cache, "Local", "Wedged", "UserData", "PwaIcons", Path.GetFileName(app.IconPath));
                if (!File.Exists(icon)) continue;
                string[] paths = PwaShell.IsLegacyShortcut(desktop, app.Id) ? [desktop, programs] : [programs];
                // The old database already references this now-unvirtualized path.
                Directory.CreateDirectory(oldIcons);
                File.Copy(icon, app.IconPath);
                PwaShell.CreateShortcuts(app, null, paths);
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
        }
    }

    internal PwaWindow CreateWindow(PwaAppInfo app)
    {
        var window = new PwaWindow(app, host.CustomUserDataFolder);
        _windows.Add(window);
        window.Closed += (_, _) =>
        {
            _windows.Remove(window);
            if (!HasWindows) LastWindowClosed?.Invoke();
        };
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
