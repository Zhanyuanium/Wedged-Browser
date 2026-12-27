using System.Buffers.Binary;
using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Windows.Storage.Streams;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService
{
    // All access stays on the UI dispatcher. A swipe only promotes an existing node.
    private const int PreviewCapacity = 16;
    private sealed record Preview(LinkedListNode<string> Node, byte[] Bytes, int PixelWidth, int PixelHeight,
        string Url, double ScrollY);
    private readonly LinkedList<string> _recent = new();
    private readonly Dictionary<string, Preview> _previews = new();

    private readonly Microsoft.UI.Dispatching.DispatcherQueueTimer _previewTimer;
    internal event Action<string, byte[]>? PreviewUpdated;

    public byte[]? GetCachedTabPreviewPng(string tabId)
    {
        if (!_previews.TryGetValue(tabId, out var preview)) return null;
        if (_tabs.TryGetValue(tabId, out var tab) &&
            (tab.Page.Source != preview.Url || tab.Scroll != preview.ScrollY)) return null;
        _recent.Remove(preview.Node);
        _recent.AddFirst(preview.Node);
        return preview.Bytes;
    }

    private void RemovePreview(string id)
    {
        if (_previews.Remove(id, out var preview)) _recent.Remove(preview.Node);
    }

    private void SchedulePreview(Tab tab, int milliseconds)
    {
        if (_disposed || _active != tab || tab.Loading) return;
        _previewTimer.Stop();
        _previewTimer.Interval = TimeSpan.FromMilliseconds(milliseconds);
        _previewTimer.Start();
    }

    private async Task RefreshBeforeDetachAsync(Tab tab)
    {
        _previewTimer.Stop();
        if (tab.Loading || _disposed) return;
        try
        {
            // A pending capture may have started before the last scroll event.
            // Bound the wait so a stalled renderer can't block tab switching.
            await RefreshAsync().WaitAsync(TimeSpan.FromMilliseconds(100));
        }
        catch (TimeoutException) { }

        async Task RefreshAsync()
        {
            if (tab.Capture is { } pending) await pending;
            if (_active == tab) await CaptureTabPreviewPngAsync(tab.Id);
        }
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
            var url = tab.Page.Source;
            var scroll = tab.Scroll;
            using var stream = new InMemoryRandomAccessStream();
            await tab.Page.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Png, stream);
            if (stream.Size is < 24 or > (8 << 20) || _disposed || tab.Closed) return null;
            using var reader = new DataReader(stream.GetInputStreamAt(0));
            var size = (uint)stream.Size;
            if (await reader.LoadAsync(size) != size || _disposed || tab.Closed || version != tab.NavigationVersion)
                return null;
            var png = new byte[size];
            reader.ReadBytes(png);
            if (tab.Scroll != scroll || tab.Page.Source != url) return null;
            // PNG IHDR dimensions are physical pixels, independent of XAML DPI.
            var width = BinaryPrimitives.ReadInt32BigEndian(png.AsSpan(16));
            var height = BinaryPrimitives.ReadInt32BigEndian(png.AsSpan(20));
            RemovePreview(tab.Id);
            if (_recent.Count == PreviewCapacity) RemovePreview(_recent.Last!.Value);
            _previews.Add(tab.Id, new Preview(_recent.AddFirst(tab.Id), png, width, height, url, scroll));
            PreviewUpdated?.Invoke(tab.Id, png);
            return png;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return GetCachedTabPreviewPng(tab.Id);
        }
    }
}
