using System.Net.Http;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Wedged.WinUI.Contracts;

namespace Wedged.WinUI.Services;

internal sealed record DebugTarget(string Id, string Type, string Url, string Title, string WebSocketDebuggerUrl);

[JsonSourceGenerationOptions(PropertyNamingPolicy = JsonKnownNamingPolicy.CamelCase)]
[JsonSerializable(typeof(DebugTarget[]))]
internal sealed partial class DiscoveryJson : JsonSerializerContext;

internal sealed class DevToolsService(WebView2HostService host) : IDevToolsService
{
    private static readonly HttpClient Client = new(new HttpClientHandler { UseProxy = false, AllowAutoRedirect = false })
    {
        Timeout = TimeSpan.FromSeconds(3),
        MaxResponseContentBufferSize = 4 << 20
    };

    private readonly Grid _pane = new();
    private WebView2? _frontend;
    private int _generation;
    public UIElement DevToolsHostElement => _pane;
    public bool IsOpen => _frontend != null;
    public event Action<bool>? OpenStateChanged;

    public async Task OpenForTabAsync(string tabId)
    {
        var page = host.Lookup(tabId) ?? throw new InvalidOperationException("Tab is not running.");
        var generation = ++_generation;
        // Multiple tabs can share both URL and title. Ask this renderer for its own target.
        using var result = JsonDocument.Parse(await page.CallDevToolsProtocolMethodAsync("Target.getTargetInfo", "{}"));
        var id = result.RootElement.GetProperty("targetInfo").GetProperty("targetId").GetString();
        for (int attempt = 0; attempt < 12 && generation == _generation; attempt++)
        {
            if (attempt > 0) await Task.Delay(125);
            if (host.Lookup(tabId) != page) return;
            try
            {
                var lines = await File.ReadAllLinesAsync(host.GetDevToolsPortFilePath());
                if (!ushort.TryParse(lines.FirstOrDefault(), out var port) || port == 0) continue;
                var address = $"127.0.0.1:{port}";
                var bytes = await Client.GetByteArrayAsync($"http://{address}/json");
                if (generation != _generation || host.Lookup(tabId) != page) return;
                var targets = JsonSerializer.Deserialize(bytes, DiscoveryJson.Default.DebugTargetArray);
                var target = targets?.SingleOrDefault(t => t.Type == "page" && t.Id == id &&
                    (t.Url == page.Source || t.Title == page.DocumentTitle) &&
                    t.WebSocketDebuggerUrl == $"ws://{address}/devtools/page/{id}");
                if (target is null) continue;
                var view = _frontend ?? new WebView2();
                if (_frontend == null)
                {
                    _pane.Children.Add(view);
                    try
                    {
                        await view.EnsureCoreWebView2Async(await host.EnvironmentAsync());
                        if (generation != _generation || host.Lookup(tabId) != page) return;
                        _frontend = view;
                    }
                    finally
                    {
                        if (_frontend != view)
                        {
                            _pane.Children.Remove(view);
                            view.Close();
                        }
                    }
                    OpenStateChanged?.Invoke(true);
                }
                view.CoreWebView2.Navigate($"http://{address}/devtools/inspector.html?ws={address}/devtools/page/{target.Id}");
                return;
            }
            catch (Exception ex) when (attempt < 11 && ex is IOException or HttpRequestException or JsonException) { }
        }
        if (generation == _generation) throw new InvalidOperationException("The WebView2 debug endpoint has no matching page.");
    }

    public Task CloseAsync()
    {
        ++_generation;
        if (_frontend is { } view)
        {
            _frontend = null;
            _pane.Children.Remove(view);
            view.Close();
            OpenStateChanged?.Invoke(false);
        }
        return Task.CompletedTask;
    }
}
