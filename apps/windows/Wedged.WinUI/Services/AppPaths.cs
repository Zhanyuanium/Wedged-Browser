using System.Runtime.InteropServices;
using Windows.Storage;

namespace Wedged.WinUI.Services;

internal static partial class AppPaths
{
    [LibraryImport("kernel32.dll")]
    private static partial int GetCurrentPackageFullName(ref uint length, nint name);

    private static bool HasPackageIdentity()
    {
        uint length = 0;
        return GetCurrentPackageFullName(ref length, 0) == 122; // ERROR_INSUFFICIENT_BUFFER
    }

    private static readonly string Local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
    private static readonly ApplicationData? PackageData = HasPackageIdentity() ? ApplicationData.Current : null;

    internal static string DefaultProfile { get; } = ResolveProfile();
    internal static string? PreviousCache => PackageData?.LocalCacheFolder.Path;

    private static string ResolveProfile()
    {
        var profile = Path.Combine(Local, "Wedged");
        if (PreviousCache is not { } cache || File.Exists(Path.Combine(profile, "wedged.db"))) return profile;
        // Keep the original database, WAL and browser profile together on upgrade
        // from a package that virtualized AppData writes.
        var previous = Path.Combine(cache, "Local", "Wedged");
        return File.Exists(Path.Combine(previous, "wedged.db")) ? previous : profile;
    }

    internal static string IconDirectory => Path.Combine(PackageData?.LocalFolder.Path ?? DefaultProfile, "PwaIcons");

    internal static string Executable()
    {
        if (PackageData == null)
            return Environment.ProcessPath ?? throw new InvalidOperationException("Cannot locate Wedged.");
        var alias = Path.Combine(Local, "Microsoft", "WindowsApps", "wedged.exe");
        return File.Exists(alias) ? alias : throw new FileNotFoundException("Enable the Wedged app execution alias.", alias);
    }
}
