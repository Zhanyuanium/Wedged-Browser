using System.Runtime.InteropServices;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Services;

// Direct COM ABI calls avoid runtime-generated RCWs. All acquired interfaces
// have a matching Release, including interfaces returned by QueryInterface.
internal static unsafe partial class PwaShell
{
    private static readonly Guid ShellLink = new("00021401-0000-0000-C000-000000000046");
    private static readonly Guid ShellLinkW = new("000214F9-0000-0000-C000-000000000046");
    private static readonly Guid PersistFile = new("0000010B-0000-0000-C000-000000000046");
    private static readonly Guid PropertyStore = new("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99");

    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    private struct PropertyKey
    {
        public Guid Format;
        public uint Id;
    }

    [StructLayout(LayoutKind.Explicit, Size = 24)]
    private struct PropVariant
    {
        [FieldOffset(0)] public ushort Type;
        [FieldOffset(8)] public char* Text;
    }

    [LibraryImport("ole32.dll")]
    private static partial int CoCreateInstance(in Guid clsid, nint outer, uint context, in Guid iid, out nint instance);

    [LibraryImport("shell32.dll")]
    private static partial int SHGetPropertyStoreForWindow(nint hwnd, in Guid iid, out nint store);

    [LibraryImport("shell32.dll")]
    private static partial void SHChangeNotify(int eventId, uint flags, nint item1, nint item2);

    private static nint Slot(nint obj, int index) => (*(nint**)obj)[index];
    private static void Check(int hr) => Marshal.ThrowExceptionForHR(hr);

    private static void Set(nint store, uint id, string value)
    {
        PropertyKey key = new() { Format = new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), Id = id };
        fixed (char* text = value)
        {
            // VT_LPWSTR is borrowed only for the synchronous SetValue call.
            PropVariant variant = new() { Type = 31, Text = text };
            var setValue = (delegate* unmanaged[Stdcall]<nint, PropertyKey*, PropVariant*, int>)Slot(store, 6);
            Check(setValue(store, &key, &variant));
        }
    }

    internal static string Arguments(string id, string? directory)
    {
        if (string.IsNullOrEmpty(id) || !id.All(c => char.IsAsciiLetterOrDigit(c) || c is '-' or '_'))
            throw new InvalidDataException("Invalid PWA identifier.");
        var args = $"--pwa={id}";
        if (directory == null) return args;
        // A trailing backslash would escape the closing quote on Windows.
        directory = Path.TrimEndingDirectorySeparator(directory);
        if (Path.EndsInDirectorySeparator(directory)) directory += "\\";
        return args + $" --user-data-dir=\"{directory}\"";
    }

    private static void Stamp(nint store, PwaAppInfo app, string command)
    {
        try
        {
            Set(store, 2, command);
            Set(store, 3, app.IconPath);
            Set(store, 4, app.Name);
            Set(store, 5, string.IsNullOrWhiteSpace(app.Aumid) ? $"app.doubao.wedged.pwa.{app.Id}" : app.Aumid);
            Check(((delegate* unmanaged[Stdcall]<nint, int>)Slot(store, 7))(store)); // Commit
        }
        finally { Marshal.Release(store); }
    }

    internal static void StampWindow(nint hwnd, PwaAppInfo app, string? directory)
    {
        var command = $"\"{AppPaths.Executable()}\" {Arguments(app.Id, directory)}";
        Check(SHGetPropertyStoreForWindow(hwnd, PropertyStore, out var store));
        Stamp(store, app, command);
    }

    internal static bool IsAppShortcut(string path, string id, string? directory = null)
    {
        if (!File.Exists(path)) return false;
        nint link = 0;
        try
        {
            Check(CoCreateInstance(ShellLink, 0, 1, ShellLinkW, out link));
            Check(Marshal.QueryInterface(link, PersistFile, out var file));
            try
            {
                // Read without resolving or launching the target.
                fixed (char* name = path)
                    Check(((delegate* unmanaged[Stdcall]<nint, char*, uint, int>)Slot(file, 5))(file, name, 0));
            }
            finally { Marshal.Release(file); }
            var expected = Arguments(id, directory);
            var args = new char[expected.Length + 2];
            fixed (char* buffer = args)
                Check(((delegate* unmanaged[Stdcall]<nint, char*, int, int>)Slot(link, 10))(link, buffer, args.Length));
            return args[expected.Length] == '\0' && args.AsSpan(0, expected.Length).SequenceEqual(expected);
        }
        catch
        {
            // An unreadable shortcut belongs to someone else. Leave it in place.
            return false;
        }
        finally { if (link != 0) Marshal.Release(link); }
    }

    internal static void CreateShortcuts(PwaAppInfo app, string exe, string? directory, params string[] paths)
    {
        var arguments = Arguments(app.Id, directory);
        Check(CoCreateInstance(ShellLink, 0, 1, ShellLinkW, out var link));
        try
        {
            fixed (char* path = exe, args = arguments, icon = app.IconPath)
            {
                // IShellLinkW::SetPath, SetArguments, SetIconLocation
                Check(((delegate* unmanaged[Stdcall]<nint, char*, int>)Slot(link, 20))(link, path));
                Check(((delegate* unmanaged[Stdcall]<nint, char*, int>)Slot(link, 11))(link, args));
                Check(((delegate* unmanaged[Stdcall]<nint, char*, int, int>)Slot(link, 17))(link, icon, 0));
            }
            Check(Marshal.QueryInterface(link, PropertyStore, out var store));
            Stamp(store, app, $"\"{exe}\" {arguments}");
            Check(Marshal.QueryInterface(link, PersistFile, out var file));
            try
            {
                var save = (delegate* unmanaged[Stdcall]<nint, char*, int, int>)Slot(file, 6);
                foreach (var path in paths)
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(path)!);
                    fixed (char* name = path) Check(save(file, name, 1));
                }
            }
            finally { Marshal.Release(file); }
        }
        finally { Marshal.Release(link); }
        SHChangeNotify(0x08000000, 0, 0, 0); // SHCNE_ASSOCCHANGED
    }
}
