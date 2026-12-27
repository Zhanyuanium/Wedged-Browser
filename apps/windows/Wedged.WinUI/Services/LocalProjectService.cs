using Microsoft.UI.Xaml;
using Wedged.WinUI.Contracts;
using Windows.Storage.Pickers;

namespace Wedged.WinUI.Services;

internal sealed class LocalProjectService(IWedgedCoreService core, WebView2HostService host) : ILocalProjectService
{
    public async Task<LocalProjectInfo?> PickAndOpenFolderAsync(Window hostWindow)
    {
        var picker = new FolderPicker();
        picker.FileTypeFilter.Add("*");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(hostWindow));
        var folder = await picker.PickSingleFolderAsync();
        return folder is null ? null : await MountAndOpenFolderAsync(folder.Path);
    }

    public async Task<LocalProjectInfo?> AuthorizeParentFolderAndOpenAsync(string htmlFilePath)
    {
        if (!File.Exists(htmlFilePath)) return null;
        var path = Path.GetFullPath(htmlFilePath);
        return await MountAndOpenFolderAsync(Path.GetDirectoryName(path)!, Path.GetFileName(path));
    }

    public async Task<LocalProjectInfo> MountAndOpenFolderAsync(string folderPath, string entryRelativePath = "index.html")
    {
        var folder = Path.TrimEndingDirectorySeparator(Path.GetFullPath(folderPath));
        if (!Directory.Exists(folder)) throw new DirectoryNotFoundException(folder);
        var entry = Path.GetRelativePath(folder, Path.GetFullPath(entryRelativePath, folder)).Replace('\\', '/');
        if (Path.IsPathRooted(entry) || entry is "." or ".." || entry.StartsWith("../", StringComparison.Ordinal))
            throw new ArgumentException("The entry must be inside the selected folder.", nameof(entryRelativePath));

        var info = core.RegisterLocalProject(folder, entry);
        var url = new Uri(info.EntryUrl);
        if (url.Scheme != "https" || url.Host != info.VirtualHost || !WebView2HostService.IsLocal(url))
            throw new InvalidDataException("Invalid project origin.");
        host.RegisterProject(info);
        var tab = core.OpenTab(info.EntryUrl);
        await host.ActivateTabAsync(tab.Id, info.EntryUrl);
        return info;
    }
}
