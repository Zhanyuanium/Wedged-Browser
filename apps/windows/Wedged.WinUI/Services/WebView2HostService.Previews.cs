using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Windows.Storage.Streams;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService
{
    // All access stays on the UI dispatcher. A swipe only promotes an existing node.
    private const int PreviewCapacity = 16;
    private sealed record Preview(LinkedListNode<string> Node, byte[] Bytes, string Url, double ScrollY);
    private readonly LinkedList<string> _recent = new();
    private readonly Dictionary<string, Preview> _previews = new();

    private const int PreviewIdleMs = 500;
    private readonly Microsoft.UI.Dispatching.DispatcherQueueTimer _previewTimer;
    private long _previewDueMs;
    internal event Action<string, byte[]>? PreviewUpdated;

    public byte[]? GetCachedTabPreview(string tabId)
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

    private void SchedulePreview(Tab tab)
    {
        if (_disposed || _active != tab || tab.Loading) return;
        // A scroll frame only moves the deadline. Leave the pending timer alone.
        _previewDueMs = Environment.TickCount64 + PreviewIdleMs;
        if (!_previewTimer.IsRunning) ArmPreviewTimer(PreviewIdleMs);
    }

    private void ArmPreviewTimer(long delayMs)
    {
        _previewTimer.Interval = TimeSpan.FromMilliseconds(delayMs);
        _previewTimer.Start();
    }

    private void OnPreviewTimerTick()
    {
        if (_disposed || _active is not { } tab) return;
        var remaining = _previewDueMs - Environment.TickCount64;
        if (remaining > 0) ArmPreviewTimer(remaining);
        else _ = CaptureTabPreviewAsync(tab.Id);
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
            if (_active == tab) await CaptureTabPreviewAsync(tab.Id);
        }
    }

    public async Task<byte[]?> CaptureTabPreviewAsync(string tabId)
    {
        if (_disposed || !_tabs.TryGetValue(tabId, out var tab) || tab != _active || tab.Loading)
            return GetCachedTabPreview(tabId);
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
            // WebView2 can queue input behind PNG encoding for hundreds of ms.
            // These transient neighbor previews are decoded by BitmapImage.
            await tab.Page.CapturePreviewAsync(CoreWebView2CapturePreviewImageFormat.Jpeg, stream);
            if (stream.Size is 0 or > (8 << 20) || _disposed || tab.Closed) return null;
            using var reader = new DataReader(stream.GetInputStreamAt(0));
            var size = (uint)stream.Size;
            if (await reader.LoadAsync(size) != size || _disposed || tab.Closed || version != tab.NavigationVersion)
                return null;
            var bytes = new byte[size];
            reader.ReadBytes(bytes);
            if (tab.Scroll != scroll || tab.Page.Source != url) return null;
            RemovePreview(tab.Id);
            if (_recent.Count == PreviewCapacity) RemovePreview(_recent.Last!.Value);
            _previews.Add(tab.Id, new Preview(_recent.AddFirst(tab.Id), bytes, url, scroll));
            PreviewUpdated?.Invoke(tab.Id, bytes);
            return bytes;
        }
        catch (Exception ex)
        {
            Debug.WriteLine(ex);
            return GetCachedTabPreview(tab.Id);
        }
    }
}
