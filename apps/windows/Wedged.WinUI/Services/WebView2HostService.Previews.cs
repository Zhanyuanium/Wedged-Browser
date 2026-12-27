using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Windows.Storage.Streams;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService
{
    // All access stays on the UI dispatcher. A swipe only promotes an existing node.
    private const int PreviewCapacity = 16;
    private readonly LinkedList<string> _recent = new();
    private readonly Dictionary<string, (LinkedListNode<string> Node, byte[] Bytes)> _previews = new();

    public byte[]? GetCachedTabPreviewPng(string tabId)
    {
        if (!_previews.TryGetValue(tabId, out var preview)) return null;
        _recent.Remove(preview.Node);
        _recent.AddFirst(preview.Node);
        return preview.Bytes;
    }

    private void RemovePreview(string id)
    {
        if (_previews.Remove(id, out var preview)) _recent.Remove(preview.Node);
    }

    private async Task SchedulePreviewAsync(Tab tab)
    {
        var version = tab.NavigationVersion;
        await Task.Delay(300);
        if (tab == _active && version == tab.NavigationVersion)
            await CaptureTabPreviewPngAsync(tab.Id);
    }

    public async Task<byte[]?> CaptureTabPreviewPngAsync(string tabId)
    {
        if (_disposed || !_tabs.TryGetValue(tabId, out var tab) || tab != _active || tab.Loading)
            return GetCachedTabPreviewPng(tabId);
        if (tab.Capture != null) return await tab.Capture;
        tab.Capture = CaptureAsync(tab);
        try { return await tab.Capture; }
        finally { tab.Capture = null; }
    }

    private async Task<byte[]?> CaptureAsync(Tab tab)
    {
        var version = tab.NavigationVersion;
        try
        {
            using var stream = new InMemoryRandomAccessStream();
            await tab.Page.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png, stream);
            if (stream.Size is 0 or > (8 << 20) || _disposed || tab.Closed) return null;
            using var reader = new DataReader(stream.GetInputStreamAt(0));
            var size = (uint)stream.Size;
            if (await reader.LoadAsync(size) != size || _disposed || tab.Closed || version != tab.NavigationVersion)
                return null;
            var png = new byte[size];
            reader.ReadBytes(png);
            RemovePreview(tab.Id);
            if (_recent.Count == PreviewCapacity) RemovePreview(_recent.Last!.Value);
            _previews.Add(tab.Id, (_recent.AddFirst(tab.Id), png));
            return png;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return GetCachedTabPreviewPng(tab.Id);
        }
    }
}
