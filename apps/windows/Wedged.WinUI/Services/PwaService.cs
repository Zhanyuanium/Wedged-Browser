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
        var candidate = await host.BuildInstallCandidateForActivePageAsync();
        return candidate is null ? null : await InstallPwaAsync(candidate);
    }

    public async Task<PwaAppInfo> InstallPwaAsync(PwaManifestCandidate candidate)
    {
        if (App.CurrentApp.IsPrivateWindow)
            throw new InvalidOperationException(Controls.WedgedStrings.Get("pwa.unavailable"));

        // Check the execution alias before registering the app in Rust.
        var executable = AppPaths.Executable();
        var icons = Directory.CreateDirectory(host.CustomUserDataFolder is { } profile
            ? Path.Combine(profile, "PwaIcons") : AppPaths.IconDirectory);
        var app = await Task.Run(() => core.PreparePwaInstall(candidate, icons.FullName));
        VerifyFile(app.IconPath);
        // Page metadata can suggest a name already used by a different app.
        bool Taken(string path) => File.Exists(path) && !PwaShell.IsAppShortcut(path, app.Id, host.CustomUserDataFolder);
        var (desktop, programs) = ShortcutPaths(app);
        for (var copy = 2; Taken(desktop) || Taken(programs); copy++)
            (desktop, programs) = ShortcutPaths(app, copy);
        PwaShell.CreateShortcuts(app, executable, host.CustomUserDataFolder, desktop, programs);
        VerifyFile(desktop);
        VerifyFile(programs);
        core.UpdatePwaShortcutPath(app.Id, programs);
        return app with { ShortcutPath = programs };
    }

    private static void VerifyFile(string path)
    {
        if (new FileInfo(path) is not { Exists: true, Length: > 0 })
            throw new IOException($"Missing or empty Web App file: {path}");
    }

    private static (string Desktop, string Programs) ShortcutPaths(PwaAppInfo app, int copy = 1)
    {
        var invalid = Path.GetInvalidFileNameChars();
        var name = string.Concat(app.Name.Where(c => !invalid.Contains(c)).Take(80)).Trim(' ', '.');
        if (string.IsNullOrEmpty(name)) name = "Wedged App";
        var file = copy == 1 ? $"{name}.lnk" : $"{name} ({copy}).lnk";
        string In(Environment.SpecialFolder folder) =>
            Path.Combine(Environment.GetFolderPath(folder, Environment.SpecialFolderOption.DoNotVerify), file);
        return (In(Environment.SpecialFolder.DesktopDirectory), In(Environment.SpecialFolder.Programs));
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
                if (!PwaShell.IsAppShortcut(original, app.Id)) continue;
                var oldIcons = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "Wedged", "UserData", "PwaIcons");
                if (Path.GetDirectoryName(app.IconPath) != oldIcons || Path.GetExtension(app.IconPath) != ".ico") continue;
                var icon = Path.Combine(cache, "Local", "Wedged", "UserData", "PwaIcons", Path.GetFileName(app.IconPath));
                if (!File.Exists(icon)) continue;
                string[] paths = PwaShell.IsAppShortcut(desktop, app.Id) ? [desktop, programs] : [programs];
                // The old database already references this now-unvirtualized path.
                Directory.CreateDirectory(oldIcons);
                File.Copy(icon, app.IconPath);
                PwaShell.CreateShortcuts(app, AppPaths.Executable(), null, paths);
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

    public Task LaunchPwaWindowAsync(PwaAppInfo app)
    {
        using var process = Process.Start(AppPaths.Executable(), PwaShell.Arguments(app.Id, host.CustomUserDataFolder))
            ?? throw new InvalidOperationException("Windows could not start the Web App.");
        return Task.CompletedTask;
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
