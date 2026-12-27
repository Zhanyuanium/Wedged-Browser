using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
using Wedged.WinUI.Contracts;
using Windows.Storage.Pickers;

namespace Wedged.WinUI.Services;

internal sealed partial class ExtensionHostService : IExtensionHostService
{
    private readonly IWedgedCoreService _core;
    private readonly WebView2HostService _host;
    private readonly Dictionary<string, CoreWebView2BrowserExtension> _installed = new();
    private readonly Dictionary<string, int> _ids = new();
    private readonly Dictionary<int, string> _native = new();
    private readonly Dictionary<CoreWebView2, string> _views = new();
    private readonly Dictionary<CoreWebView2, int> _popups = new();
    private readonly Dictionary<(string Extension, string Action, int? Tab), JsonNode?> _actions = new();
    internal event Action<string, string, int?, JsonNode?>? ActionChanged;
    private Task<string>? _probeId;

    internal ExtensionHostService(IWedgedCoreService core, WebView2HostService host)
    {
        _core = core;
        _host = host;
        host.PrepareTabAsync = PrepareAsync;
        host.TabRemoved += (id, page) =>
        {
            _views.Remove(page);
            if (!_ids.Remove(id, out var real)) return;
            _native.Remove(real);
            foreach (var key in _actions.Keys.Where(k => k.Tab == real).ToArray()) _actions.Remove(key);
        };
    }

    public IReadOnlyDictionary<string, int> GetMappedChromiumTabIds() => new Dictionary<string, int>(_ids);

    private void Map(CoreWebView2 page, int real)
    {
        if (!_views.TryGetValue(page, out var id) || real < 0 || _popups.ContainsValue(real)) return;
        // A subsequent isolated-world handshake may confirm, never reassign,
        // a mapping established by the internal Chromium probe.
        if (_ids.ContainsKey(id) || _native.ContainsKey(real)) return;
        _ids[id] = real;
        _native[real] = id;
    }

    public async Task<InstalledExtensionInfo?> PickAndInstallExtensionAsync(Window hostWindow)
    {
        var picker = new FileOpenPicker();
        picker.FileTypeFilter.Add(".crx");
        picker.FileTypeFilter.Add(".zip");
        WinRT.Interop.InitializeWithWindow.Initialize(picker, WinRT.Interop.WindowNative.GetWindowHandle(hostWindow));
        var file = await picker.PickSingleFileAsync();
        return file == null ? null : await InstallExtensionFromPathAsync(file.Path);
    }

    public async Task<InstalledExtensionInfo> InstallExtensionFromPathAsync(string packageOrFolderPath)
    {
        var root = Directory.CreateDirectory(Path.Combine(_host.UserDataFolder, "Extensions"));
        var info = _core.InstallExtensionPackage(packageOrFolderPath, root.FullName);
        try
        {
            await RegisterAsync(_host.Profile, info);
            return info;
        }
        catch
        {
            _core.RemoveExtension(info.ExtensionId);
            throw;
        }
    }

    // Chromium derives the ID of an unpacked extension without a manifest key
    // from the UTF-16 folder path on Windows. Only use it to look up a profile entry.
    private static string UnpackedId(string path)
    {
        var digest = SHA256.HashData(Encoding.Unicode.GetBytes(path));
        return string.Create(32, digest, static (chars, hash) =>
        {
            for (int i = 0; i < 16; i++)
            {
                chars[2 * i] = (char)('a' + (hash[i] >> 4));
                chars[2 * i + 1] = (char)('a' + (hash[i] & 15));
            }
        });
    }

    private async Task RegisterAsync(CoreWebView2Profile profile, InstalledExtensionInfo info,
        IReadOnlyDictionary<string, CoreWebView2BrowserExtension>? existing = null)
    {
        // Older packages stored the virtual AppData spelling in the profile.
        var previous = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Wedged", "UserData", "Extensions");
        if (_host.CustomUserDataFolder == null && Path.GetDirectoryName(info.UnpackedDir) == previous)
            info = info with { UnpackedDir = Path.Combine(_host.UserDataFolder, "Extensions", Path.GetFileName(info.UnpackedDir)) };
        var extension = existing?.GetValueOrDefault(info.ExtensionId) ?? existing?.GetValueOrDefault(UnpackedId(info.UnpackedDir));
        if (extension == null)
        {
            await NormalizePreludeNamesAsync(info);
            extension = await profile.AddBrowserExtensionAsync(info.UnpackedDir);
        }
        if (extension.IsEnabled != info.Enabled) await extension.EnableAsync(info.Enabled);
        _installed[info.ExtensionId] = extension;
    }

    // WebView2 rejects reserved "_" asset names with E_ACCESSDENIED. Only
    // adjust generated Rust artifacts inside our own unpack directory.
    private async Task NormalizePreludeNamesAsync(InstalledExtensionInfo info)
    {
        var root = Path.GetFullPath(info.UnpackedDir) + Path.DirectorySeparatorChar;
        var owned = Path.Combine(_host.UserDataFolder, "Extensions") + Path.DirectorySeparatorChar;
        if (!root.StartsWith(owned, StringComparison.OrdinalIgnoreCase)) return;
        string[] names = ["_wedged_wv2_shim_bg.js", "_wedged_wv2_shim_ui.js", "_wedged_wv2_probe.js"];
        if (!names.All(n => File.Exists(Path.Combine(root, n)))) return;
        var manifest = JsonNode.Parse(await File.ReadAllTextAsync(Path.Combine(root, "manifest.json")))!;
        var background = manifest["background"];
        string?[] sources = ["manifest.json", info.DefaultPopupPath, (string?)background?["service_worker"],
            (string?)background?["page"], names[0], names[1]];
        foreach (var source in sources.OfType<string>().Distinct())
        {
            var path = Path.GetFullPath(source.TrimStart('/'), root);
            if (!path.StartsWith(root, StringComparison.OrdinalIgnoreCase)) throw new InvalidDataException("Invalid shim path.");
            var original = await File.ReadAllTextAsync(path);
            var text = original;
            foreach (var name in names) text = text.Replace(name, name[1..], StringComparison.Ordinal);
            if (text != original) await File.WriteAllTextAsync(path, text);
        }
        foreach (var name in names) File.Move(Path.Combine(root, name), Path.Combine(root, name[1..]));
    }

    public async Task SetExtensionEnabledAsync(string extensionId, bool enabled)
    {
        await _installed[extensionId].EnableAsync(enabled);
        _core.SetExtensionEnabled(extensionId, enabled);
    }

    public async Task RemoveExtensionAsync(string extensionId)
    {
        await _installed[extensionId].RemoveAsync();
        _installed.Remove(extensionId);
        foreach (var key in _actions.Keys.Where(k => k.Extension == extensionId).ToArray()) _actions.Remove(key);
        _core.RemoveExtension(extensionId);
    }

    private async Task<string> InitializeExtensionsAsync(CoreWebView2Profile profile)
    {
        // AddBrowserExtensionAsync reinstalls even an unchanged extension. This
        // can take seconds, restart workers and open first-run tabs on every launch.
        var apps = _core.GetViewModel().Extensions;
        var existing = (await profile.GetBrowserExtensionsAsync()).ToDictionary(extension => extension.Id);
        var root = Directory.CreateDirectory(Path.Combine(_host.UserDataFolder, "TabProbe")).FullName;
        if (!existing.TryGetValue(UnpackedId(root), out var probe))
        {
            // This extension has no host permissions. Its own initial page can
            // read the enclosing Chromium tab ID even for duplicate URLs.
            await File.WriteAllTextAsync(Path.Combine(root, "manifest.json"),
                """{"manifest_version":3,"name":"Wedged Tab Probe","version":"1.0"}""");
            await File.WriteAllTextAsync(Path.Combine(root, "probe.html"),
                """<!doctype html><script src="probe.js"></script>""");
            await File.WriteAllTextAsync(Path.Combine(root, "probe.js"),
                """chrome.tabs.getCurrent(t=>chrome.webview.postMessage({kind:"wedged.probe",tabId:t.id}));""");
            probe = await profile.AddBrowserExtensionAsync(root);
        }
        foreach (var info in apps) _ = RestoreExtensionAsync(profile, info, existing);
        return probe.Id;
    }

    private async Task RestoreExtensionAsync(CoreWebView2Profile profile, InstalledExtensionInfo info,
        IReadOnlyDictionary<string, CoreWebView2BrowserExtension> existing)
    {
        try { await RegisterAsync(profile, info, existing); }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }

    private async Task PrepareAsync(string id, CoreWebView2 page)
    {
        _views.Add(page, id);
        try
        {
            if (_probeId is { IsFaulted: true } or { IsCanceled: true }) _probeId = null;
            _probeId ??= InitializeExtensionsAsync(page.Profile);
            var probeId = await _probeId.WaitAsync(TimeSpan.FromMilliseconds(400));
            if (!_views.ContainsKey(page)) return;
            var url = $"chrome-extension://{probeId}/probe.html";
            var probe = new TaskCompletionSource<int>(TaskCreationOptions.RunContinuationsAsynchronously);
            void Receive(CoreWebView2 sender, CoreWebView2WebMessageReceivedEventArgs args)
            {
                if (args.Source != url) return;
                var message = JsonNode.Parse(args.WebMessageAsJson);
                if ((string?)message?["kind"] == "wedged.probe" && message?["tabId"] is { } tab)
                    probe.TrySetResult((int)tab);
            }
            page.WebMessageReceived += Receive;
            try
            {
                page.Navigate(url);
                Map(page, await probe.Task.WaitAsync(TimeSpan.FromMilliseconds(400)));
            }
            finally { page.WebMessageReceived -= Receive; }
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
        if (!_views.ContainsKey(page)) return;
        try { await AttachWorkerRelayAsync(page).WaitAsync(TimeSpan.FromMilliseconds(400)); }
        catch (Exception ex) { Debug.WriteLine(ex); }
    }

    public async Task<UIElement?> CreateExtensionPopupElementAsync(string extensionId, double width = 380, double height = 520)
    {
        var info = _core.GetViewModel().Extensions.SingleOrDefault(x => x.ExtensionId == extensionId);
        if (info is not { Enabled: true, DefaultPopupPath: { Length: > 0 } path } ||
            !_installed.TryGetValue(extensionId, out var extension)) return null;
        var prefix = $"chrome-extension://{extension.Id}/";
        var view = new WebView2 { Width = width, Height = height };
        try
        {
            await view.EnsureCoreWebView2Async(await _host.EnvironmentAsync());
            var page = view.CoreWebView2;
            _popups.Add(page, -1);
            view.Unloaded += (_, _) =>
            {
                _popups.Remove(page);
                view.Close();
            };
            page.NavigationStarting += (_, e) => e.Cancel = !e.Uri.StartsWith(prefix, StringComparison.Ordinal);
            page.WebMessageReceived += async (_, e) =>
            {
                if (!e.Source.StartsWith(prefix, StringComparison.Ordinal) || !_popups.ContainsKey(page)) return;
                try
                {
                    var message = JsonNode.Parse(e.WebMessageAsJson)!.AsObject();
                    if (message["popupTabId"] is JsonValue self) _popups[page] = (int)self;
                    if ((string?)message["kind"] == "wedged.probe")
                        _popups[page] = (int)message["tabId"]!;
                    else if (await ReplyAsync(extensionId, message) is { } reply && _popups.ContainsKey(page))
                        page.PostWebMessageAsJson(reply);
                }
                catch (Exception ex) { Debug.WriteLine(ex); }
            };
            page.Navigate(prefix + path.TrimStart('/'));
            return view;
        }
        catch
        {
            if (view.CoreWebView2 != null) _popups.Remove(view.CoreWebView2);
            view.Close();
            throw;
        }
    }

    // Never trust a content page's WebMessage extensionId. A worker has no
    // window, so connect to the Prelude port in its Chromium isolated world.
    private async Task AttachWorkerRelayAsync(CoreWebView2 page)
    {
        var contexts = new Dictionary<int, string>();
        var created = page.GetDevToolsProtocolEventReceiver("Runtime.executionContextCreated");
        var destroyed = page.GetDevToolsProtocolEventReceiver("Runtime.executionContextDestroyed");
        var calls = page.GetDevToolsProtocolEventReceiver("Runtime.bindingCalled");
        destroyed.DevToolsProtocolEventReceived += (_, e) =>
        {
            using var doc = JsonDocument.Parse(e.ParameterObjectAsJson);
            contexts.Remove(doc.RootElement.GetProperty("executionContextId").GetInt32());
        };
        created.DevToolsProtocolEventReceived += async (_, e) =>
        {
            try
            {
                using var doc = JsonDocument.Parse(e.ParameterObjectAsJson);
                var context = doc.RootElement.GetProperty("context");
                var id = context.GetProperty("id").GetInt32();
                contexts.Remove(id);
                if (!Uri.TryCreate(context.GetProperty("origin").GetString(), UriKind.Absolute, out var origin) ||
                    origin.Scheme != "chrome-extension" || context.GetProperty("auxData").GetProperty("isDefault").GetBoolean()) return;
                var extension = _installed.FirstOrDefault(pair => pair.Value.Id == origin.Host);
                if (extension.Key == null) return;
                contexts[id] = extension.Key;
                await page.CallDevToolsProtocolMethodAsync("Runtime.addBinding",
                    $$"""{"name":"wedgedPort","executionContextId":{{id}}}""");
                await EvaluateAsync(page, id, """
                    (() => {
                      const port = chrome.runtime.connect({name:'wedged.registry.v1'});
                      port.onMessage.addListener(m => wedgedPort(JSON.stringify(m)));
                      globalThis.wedgedReply = data => port.postMessage(data);
                      port.postMessage({kind:'ready',popup:false});
                    })()
                    """);
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
        };
        calls.DevToolsProtocolEventReceived += async (_, e) =>
        {
            try
            {
                using var doc = JsonDocument.Parse(e.ParameterObjectAsJson);
                var call = doc.RootElement;
                var id = call.GetProperty("executionContextId").GetInt32();
                if (!call.GetProperty("name").ValueEquals("wedgedPort") || !contexts.TryGetValue(id, out var extension)) return;
                var message = JsonNode.Parse(call.GetProperty("payload").GetString()!)!.AsObject();
                if ((string?)message["kind"] == "wedged.probe") Map(page, (int)message["tabId"]!);
                else if (await ReplyAsync(extension, message) is { } reply && contexts.GetValueOrDefault(id) == extension)
                    await EvaluateAsync(page, id, $"wedgedReply({reply})");
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
        };
        await page.CallDevToolsProtocolMethodAsync("Runtime.enable", "{}");
    }

    private static async Task EvaluateAsync(CoreWebView2 page, int context, string expression)
    {
        var literal = JsonSerializer.Serialize(expression, WedgedJsonContext.Default.String);
        await page.CallDevToolsProtocolMethodAsync("Runtime.evaluate", $$"""{"contextId":{{context}},"expression":{{literal}}}""");
    }

    private async Task<string?> ReplyAsync(string extension, JsonObject request)
    {
        if ((string?)request["kind"] != "wedged.route" || !_installed.TryGetValue(extension, out var installed)
            || !installed.IsEnabled) return null;
        var reply = new JsonObject { ["kind"] = "wedged.reply", ["requestId"] = (string?)request["requestId"] };
        try
        {
            reply["result"] = await RouteAsync(extension, (string)request["method"]!, request["args"]!.AsArray());
        }
        catch (Exception ex) { reply["error"] = ex.Message; }
        var excluded = new JsonArray();
        foreach (var id in _popups.Values.Where(value => value >= 0)) excluded.Add((JsonNode?)JsonValue.Create(id));
        reply["popupTabIds"] = excluded;
        return reply.ToJsonString();
    }

    private JsonArray Tabs(JsonObject? filter = null)
    {
        var vm = _core.GetViewModel();
        var result = new JsonArray();
        var index = 0;
        foreach (var space in vm.Spaces)
        foreach (var tab in space.PinnedTabs.Concat(space.TreeTabs))
        {
            if (!_ids.TryGetValue(tab.Id, out var id) || _popups.ContainsValue(id)) continue;
            var active = tab.Id == _host.ActiveId;
            var position = index++;
            if (filter?["active"] is { } a && (bool)a != active ||
                filter?["pinned"] is { } p && (bool)p != tab.IsPinned ||
                filter?["windowId"] is { } w && (int)w is not (1 or -2) ||
                filter?["index"] is { } i && (int)i != position) continue;
            result.Add((JsonNode)new JsonObject
            {
                ["id"] = id, ["index"] = position, ["windowId"] = 1, ["active"] = active,
                ["highlighted"] = active, ["pinned"] = tab.IsPinned, ["url"] = tab.Url,
                ["title"] = tab.Title, ["status"] = tab.IsLoading ? "loading" : "complete",
                ["favIconUrl"] = tab.FaviconUrl, ["audible"] = tab.IsAudible, ["incognito"] = false
            });
        }
        return result;
    }

    private static string SafeUrl(JsonNode? value)
    {
        var url = (string?)value ?? "about:blank";
        if (url == "about:blank" || Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Scheme is "http" or "https") return url;
        throw new ArgumentException("Unsupported navigation scheme.");
    }

    private string Resolve(int id) => !_popups.ContainsValue(id) && _native.TryGetValue(id, out var native)
        ? native : throw new ArgumentException("Unknown tab.");

    private JsonNode? Describe(string native) => Tabs().FirstOrDefault(t => (int?)t?["id"] == _ids.GetValueOrDefault(native))?.DeepClone();

    private async Task<JsonNode?> RouteAsync(string extension, string method, JsonArray args)
    {
        var first = args.FirstOrDefault();
        switch (method)
        {
            case "tabs.query": return Tabs(first?.AsObject());
            case "windows.getCurrent":
            case "windows.getLastFocused":
            case "windows.getAll":
                var window = new JsonObject { ["id"] = 1, ["focused"] = true, ["type"] = "normal", ["incognito"] = false };
                if ((bool?)first?["populate"] == true) window["tabs"] = Tabs();
                return method == "windows.getAll" ? new JsonArray(window) : window;
            case "tabs.create":
                var activate = (bool?)first?["active"] ?? true;
                var tab = _core.OpenTab(SafeUrl(first?["url"]), activate: activate, pinned: (bool?)first?["pinned"] ?? false);
                await _host.OpenAsync(tab.Id, tab.Url, activate);
                return Describe(tab.Id);
            case "tabs.update":
                var changes = args.Last()!.AsObject();
                var native = first is JsonValue ? Resolve((int)first) : _host.ActiveId ?? throw new InvalidOperationException("No active tab.");
                var page = _host.Lookup(native)!;
                if ((bool?)changes["active"] == true)
                {
                    _core.ActivateTab(native);
                    await _host.ActivateTabAsync(native, page.Source);
                }
                if (changes["url"] != null) page.Navigate(SafeUrl(changes["url"]));
                if (changes["muted"] is { } muted) page.IsMuted = (bool)muted;
                if (changes["pinned"] is { } pinned && (bool?)Describe(native)?["pinned"] != (bool)pinned)
                    _core.TogglePinTab(native);
                return Describe(native);
            case "tabs.remove":
                var ids = first is JsonArray array ? array.Select(i => (int)i!).ToArray() : new[] { (int)first! };
                foreach (var id in ids.Select(Resolve).ToArray())
                {
                    await _host.CloseTabAsync(id);
                    _core.CloseTab(id);
                }
                var vm = _core.GetViewModel();
                var next = vm.Spaces.SelectMany(s => s.PinnedTabs.Concat(s.TreeTabs)).FirstOrDefault(t => t.Id == vm.ActiveTabId);
                if (next != null) await _host.ActivateTabAsync(next.Id, next.Url);
                return null;
            case "action.setBadgeText":
            case "action.setBadgeBackgroundColor":
            case "action.setBadgeTextColor":
            case "action.setIcon":
                var target = (int?)first?["tabId"];
                if (target.HasValue) Resolve(target.Value);
                _actions[(extension, method, target)] = first?.DeepClone();
                ActionChanged?.Invoke(extension, method, target, first);
                return null;
            default: throw new ArgumentException("Unknown shell operation.");
        }
    }
}
