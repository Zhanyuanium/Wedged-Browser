using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
using Wedged.WinUI.Contracts;
using Wedged.WinUI.Bridge;
using Wedged.WinUI.Controls;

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

    public Task<InstalledExtensionInfo?> PickAndInstallExtensionAsync(Window hostWindow) =>
        PickAndInstallAsync(hostWindow, folder: false);

    public Task<InstalledExtensionInfo?> PickAndInstallExtensionFolderAsync(Window hostWindow) =>
        PickAndInstallAsync(hostWindow, folder: true);

    private async Task<InstalledExtensionInfo?> PickAndInstallAsync(Window hostWindow, bool folder)
    {
        var path = PickPath(WinRT.Interop.WindowNative.GetWindowHandle(hostWindow), folder);
        return path == null ? null : await InstallExtensionFromPathAsync(path);
    }

    [LibraryImport("ole32.dll")]
    private static partial int CoCreateInstance(in Guid clsid, nint outer, uint context, in Guid iid, out nint instance);

    // IFileOpenDialog inherits IModalWindow and IFileDialog. Use the COM ABI
    // on the owning STA without a runtime-generated RCW under Native AOT.
    private static unsafe string? PickPath(nint owner, bool folder)
    {
        var clsid = new Guid("dc1c5a9c-e88a-4dde-a5a1-60f82a20aef7");
        var iid = new Guid("d57c7288-d4ad-4768-be02-9d969532d960");
        const uint FOS_PICKFOLDERS = 0x20, FOS_FORCEFILESYSTEM = 0x40, FOS_FILEMUSTEXIST = 0x1000;
        const uint SIGDN_FILESYSPATH = 0x80058000;
        const int Cancelled = unchecked((int)0x800704C7);
        Marshal.ThrowExceptionForHR(CoCreateInstance(clsid, 0, 1, iid, out var dialog));
        try
        {
            var slots = *(nint**)dialog;
            var getOptions = (delegate* unmanaged[Stdcall]<nint, uint*, int>)slots[10];
            var setOptions = (delegate* unmanaged[Stdcall]<nint, uint, int>)slots[9];
            uint options;
            Marshal.ThrowExceptionForHR(getOptions(dialog, &options));
            Marshal.ThrowExceptionForHR(setOptions(dialog, options | FOS_FORCEFILESYSTEM |
                (folder ? FOS_PICKFOLDERS : FOS_FILEMUSTEXIST)));
            if (!folder)
            {
                var setFileTypes = (delegate* unmanaged[Stdcall]<nint, uint, char**, int>)slots[4];
                fixed (char* label = WedgedStrings.Pick("扩展包 (*.crx, *.zip)", "Extension packages (*.crx, *.zip)"),
                    pattern = "*.crx;*.zip")
                {
                    char** filter = stackalloc char*[2] { label, pattern }; // COMDLG_FILTERSPEC
                    Marshal.ThrowExceptionForHR(setFileTypes(dialog, 1, filter));
                }
            }
            var show = (delegate* unmanaged[Stdcall]<nint, nint, int>)slots[3];
            var result = show(dialog, owner);
            if (result == Cancelled) return null;
            Marshal.ThrowExceptionForHR(result);
            var getResult = (delegate* unmanaged[Stdcall]<nint, nint*, int>)slots[20];
            nint item;
            Marshal.ThrowExceptionForHR(getResult(dialog, &item));
            try
            {
                var getDisplayName = (delegate* unmanaged[Stdcall]<nint, uint, nint*, int>)(*(nint**)item)[5];
                nint path;
                Marshal.ThrowExceptionForHR(getDisplayName(item, SIGDN_FILESYSPATH, &path));
                try { return Marshal.PtrToStringUni(path); }
                finally { Marshal.FreeCoTaskMem(path); }
            }
            finally { Marshal.Release(item); }
        }
        finally { Marshal.Release(dialog); }
    }

    private string ExtensionsRoot => Path.Combine(_host.UserDataFolder, "Extensions");

    private static bool IsExtensionId(string id) =>
        id.Length == 32 && id.All(c => c is >= 'a' and <= 'p');

    private string OwnedDirectory(InstalledExtensionInfo info)
    {
        var root = ExtensionsRoot;
        var directory = Path.TrimEndingDirectorySeparator(Path.GetFullPath(info.UnpackedDir));
        var expected = Path.Combine(root, info.ExtensionId);
        // Older MSIX builds persisted the virtual AppData spelling.
        var legacy = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Wedged", "UserData", "Extensions", info.ExtensionId);
        if (!IsExtensionId(info.ExtensionId) ||
            (!directory.Equals(expected, StringComparison.OrdinalIgnoreCase) &&
             (_host.CustomUserDataFolder != null || !directory.Equals(legacy, StringComparison.OrdinalIgnoreCase))) ||
            new DirectoryInfo(root).LinkTarget != null || new DirectoryInfo(expected).LinkTarget != null)
            throw new InvalidDataException("Invalid extension directory.");
        return expected;
    }

    private void CleanMatchingOrphan(string source)
    {
        var root = Directory.CreateDirectory(ExtensionsRoot);
        if (root.LinkTarget != null) throw new InvalidDataException("Invalid extensions root.");
        var installed = _core.GetViewModel().Extensions.Select(e => e.ExtensionId).ToHashSet(StringComparer.OrdinalIgnoreCase);
        if (!root.EnumerateDirectories().Any(d => IsExtensionId(d.Name) && !installed.Contains(d.Name))) return;

        // Rust alone knows the CRX, manifest-key and keyless content identity rules.
        // Validate in isolation before touching a single matching orphan.
        var stage = root.CreateSubdirectory($".check-{Guid.NewGuid():N}");
        InstalledExtensionInfo candidate;
        try
        {
            using var check = new RustCoreBridge(":memory:");
            candidate = check.InstallExtensionPackage(source, stage.FullName);
        }
        finally { stage.Delete(recursive: true); }
        if (installed.Contains(candidate.ExtensionId)) return;
        var path = OwnedDirectory(candidate with { UnpackedDir = Path.Combine(root.FullName, candidate.ExtensionId) });
        var input = Path.TrimEndingDirectorySeparator(Path.GetFullPath(source));
        if (Directory.Exists(path) && !input.Equals(path, StringComparison.OrdinalIgnoreCase) &&
            !input.StartsWith(path + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
            Directory.Delete(path, recursive: true);
    }

    private void RemovePackage(InstalledExtensionInfo info)
    {
        var directory = OwnedDirectory(info);
        _core.RemoveExtension(info.ExtensionId);
        if (Directory.Exists(directory)) Directory.Delete(directory, recursive: true);
    }

    public async Task<InstalledExtensionInfo> InstallExtensionFromPathAsync(string packageOrFolderPath)
    {
        if (_core is InMemoryFallbackCoreService)
            throw new InvalidOperationException(WedgedStrings.Pick("扩展安装需要 Rust 核心，请检查 wedged_ffi.dll。",
                "Extension installation requires the Rust core. Check wedged_ffi.dll."));
        var profile = await _host.GetProfileAsync();
        await EnsureInitializedAsync(profile);
        CleanMatchingOrphan(packageOrFolderPath);
        var info = _core.InstallExtensionPackage(packageOrFolderPath, ExtensionsRoot);
        try
        {
            await RegisterAsync(profile, info);
        }
        catch
        {
            RemovePackage(info);
            throw;
        }
        _host.RefreshActivePageForExtensions();
        return info;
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
        info = info with { UnpackedDir = OwnedDirectory(info) };
        var extension = existing?.GetValueOrDefault(info.ExtensionId) ?? existing?.GetValueOrDefault(UnpackedId(info.UnpackedDir));
        var added = extension == null;
        if (extension == null)
        {
            await NormalizePreludeNamesAsync(info);
            extension = await profile.AddBrowserExtensionAsync(info.UnpackedDir);
        }
        try
        {
            if (extension.IsEnabled != info.Enabled) await extension.EnableAsync(info.Enabled);
        }
        catch
        {
            if (added) await extension.RemoveAsync();
            throw;
        }
        _installed[info.ExtensionId] = extension;
    }

    // WebView2 rejects reserved "_" asset names with E_ACCESSDENIED. Only
    // adjust generated Rust artifacts inside our own unpack directory.
    private static async Task NormalizePreludeNamesAsync(InstalledExtensionInfo info)
    {
        var root = info.UnpackedDir + Path.DirectorySeparatorChar;
        foreach (var reserved in new[] { "_metadata", "__MACOSX" })
        {
            var path = Path.Combine(root, reserved);
            if (Directory.Exists(path)) Directory.Delete(path, recursive: true);
        }
        string[] names = ["_wedged_wv2_shim_bg.js", "_wedged_wv2_shim_ui.js", "_wedged_wv2_probe.js"];
        var pending = names.Where(name => File.Exists(Path.Combine(root, name))).ToArray();
        if (pending.Length == 0) return;
        var manifest = JsonNode.Parse(await File.ReadAllTextAsync(Path.Combine(root, "manifest.json")))!;
        var background = manifest["background"];
        List<string?> sources = ["manifest.json", info.DefaultPopupPath, (string?)background?["service_worker"],
            (string?)background?["page"], .. pending];
        if (background?["scripts"] is JsonArray scripts)
            sources.AddRange(scripts.Select(script => (string?)script));
        foreach (var source in sources.OfType<string>().Distinct(StringComparer.OrdinalIgnoreCase))
        {
            var path = Path.GetFullPath(source.TrimStart('/'), root);
            if (!path.StartsWith(root, StringComparison.OrdinalIgnoreCase)) throw new InvalidDataException("Invalid shim path.");
            var original = await File.ReadAllTextAsync(path);
            var text = original;
            foreach (var name in names) text = text.Replace(name, name[1..], StringComparison.Ordinal);
            if (text != original) await File.WriteAllTextAsync(path, text);
        }
        foreach (var name in pending) File.Move(Path.Combine(root, name), Path.Combine(root, name[1..]));
    }

    public async Task SetExtensionEnabledAsync(string extensionId, bool enabled)
    {
        await EnsureInitializedAsync(await _host.GetProfileAsync());
        if (!_installed.TryGetValue(extensionId, out var extension))
        {
            // Preserve the preference for the next successful runtime registration.
            _core.SetExtensionEnabled(extensionId, enabled);
            return;
        }
        var previous = extension.IsEnabled;
        await extension.EnableAsync(enabled);
        try { _core.SetExtensionEnabled(extensionId, enabled); }
        catch
        {
            await extension.EnableAsync(previous);
            throw;
        }
        _host.RefreshActivePageForExtensions();
    }

    public async Task RemoveExtensionAsync(string extensionId)
    {
        await EnsureInitializedAsync(await _host.GetProfileAsync());
        var info = _core.GetViewModel().Extensions.FirstOrDefault(e => e.ExtensionId == extensionId);
        // A failed restore can leave a record without a WebView2 registration.
        if (_installed.TryGetValue(extensionId, out var extension))
        {
            await extension.RemoveAsync();
            _installed.Remove(extensionId);
        }
        foreach (var key in _actions.Keys.Where(k => k.Extension == extensionId).ToArray()) _actions.Remove(key);
        if (info != null) RemovePackage(info);
        _host.RefreshActivePageForExtensions();
    }

    private Task<string> EnsureInitializedAsync(CoreWebView2Profile profile)
    {
        if (_probeId is { IsFaulted: true } or { IsCanceled: true }) _probeId = null;
        return _probeId ??= InitializeExtensionsAsync(profile);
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
        await Task.WhenAll(apps.Select(info => RestoreExtensionAsync(profile, info, existing)));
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
            var probeId = await EnsureInitializedAsync(page.Profile).WaitAsync(TimeSpan.FromMilliseconds(2500));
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
                Map(page, await probe.Task.WaitAsync(TimeSpan.FromMilliseconds(1000)));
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
        await EnsureInitializedAsync(await _host.GetProfileAsync());
        var info = _core.GetViewModel().Extensions.SingleOrDefault(x => x.ExtensionId == extensionId);
        if (info is not { Enabled: true, DefaultPopupPath: { Length: > 0 } path } ||
            !_installed.TryGetValue(extensionId, out var extension)) return null;
        var prefix = $"chrome-extension://{extension.Id}/";
        var view = new WebView2 { Width = width, Height = height };
        try
        {
            await view.EnsureCoreWebView2Async(await _host.EnvironmentAsync());
            var page = view.CoreWebView2;
            // WinUI owns the controller. Use the actual CSS viewport after the
            // flyout is arranged, including any resize during initialization.
            await page.AddScriptToExecuteOnDocumentCreatedAsync("""
                if (window === window.top) {
                    document.addEventListener("DOMContentLoaded", () => {
                        const style = document.documentElement.style;
                        const originalZoom = style.zoom;
                        const fitPopup = () => {
                            style.zoom = innerWidth < 340 ? innerWidth / 340 : originalZoom;
                        };
                        fitPopup();
                        window.addEventListener("resize", fitPopup);
                    }, { once: true });
                }
                """);
            // A timed-out creation or ShowAt may never load the view. Only a
            // displayed popup should be retained and run extension code.
            view.Loaded += (_, _) =>
            {
                _popups.Add(page, -1);
                try { page.Navigate(prefix + path.TrimStart('/')); }
                catch (Exception ex)
                {
                    _popups.Remove(page);
                    Debug.WriteLine(ex);
                }
            };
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
                // A slow profile may finish restoring after the initial navigation deadline.
                if (_probeId is { IsCompleted: false } restoring) await restoring;
                if (!_views.ContainsKey(page)) return;
                var extension = _installed.FirstOrDefault(pair => pair.Value.Id == origin.Host);
                if (extension.Key == null) return;
                contexts[id] = extension.Key;
                await page.CallDevToolsProtocolMethodAsync("Runtime.addBinding",
                    $$"""{"name":"wedgedPort","executionContextId":{{id}}}""");
                await EvaluateAsync(page, id, """
                    (() => {
                      // A Manifest V3 worker can go idle while its document
                      // remains alive. Reopen its registry channel on resume.
                      let port;
                      function connect() {
                        if (port || !chrome.runtime?.id) return;
                        port = chrome.runtime.connect({name:'wedged.registry.v1'});
                        port.onDisconnect.addListener(() => { port = null; });
                        port.onMessage.addListener(m => wedgedPort(JSON.stringify(m)));
                        port.postMessage({kind:'ready',popup:false});
                      }
                      globalThis.wedgedReply = data => port?.postMessage(data);
                      connect();
                      document.addEventListener('visibilitychange', () => {
                        if (!document.hidden) connect();
                      });
                      document.addEventListener('resume', connect);

                      // Dark Reader's document_start fallback is a temporary
                      // full-page paint. A lost worker handshake can strand
                      // it even after the document has finished loading.
                      if (chrome.runtime.getManifest().name !== 'Dark Reader') return;
                      function recover() {
                        const fallback = document.querySelector('style.darkreader--fallback');
                        if (!fallback || document.querySelector('.darkreader:not(.darkreader--fallback)') ||
                            document.documentElement.hasAttribute('data-darkreader-mode')) return;
                        connect();
                        // Leave any subsequent dynamic theme entirely to the
                        // extension. Never edit the site's own stylesheets.
                        fallback.remove();
                      }
                      const loaded = () => setTimeout(recover, 2500);
                      if (document.readyState === 'complete') loaded();
                      else window.addEventListener('load', loaded, {once:true});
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
