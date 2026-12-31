using System.Diagnostics;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Wedged.WinUI.Contracts;
using Windows.Storage.Streams;
using Windows.System;

namespace Wedged.WinUI.Services;

internal sealed partial class WebView2HostService
{
    internal static bool IsLocal(Uri uri) => uri.Host.EndsWith(".local.wedged.invalid", StringComparison.OrdinalIgnoreCase);

    private static bool IsWebPage(string url) =>
        Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Scheme is "https" or "http";

    private static bool IsNavigablePage(string url) =>
        Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Scheme is "https" or "http" or "file";

    private static string ResolveTabTitle(string url, string? documentTitle)
    {
        if (!string.IsNullOrWhiteSpace(documentTitle))
        {
            return documentTitle;
        }

        return LocalFileUri.IsFileUri(url) ? LocalFileUri.GetDisplayTitle(url) : url;
    }

    private async Task InstrumentAsync(Tab tab)
    {
        var page = tab.Page;
        var token = Guid.NewGuid().ToString("N");
        void Publish()
        {
            if (!_disposed && !tab.Closed && IsNavigablePage(page.Source))
                _core.UpdateTabNavigation(tab.Id, page.Source, ResolveTabTitle(page.Source, page.DocumentTitle),
                    page.FaviconUri, tab.Loading, page.CanGoBack, page.CanGoForward, page.IsDocumentPlayingAudio);
        }
        page.NavigationStarting += (_, _) =>
        {
            tab.NavigationVersion++;
            RemovePreview(tab.Id);
            tab.Manifest = null;
            if (_active == tab) PwaManifestDetected?.Invoke(tab.Id, null);
            tab.Loading = true;
        };
        page.SourceChanged += (_, _) => Publish();
        page.HistoryChanged += (_, _) => Publish();
        page.DocumentTitleChanged += (_, _) => Publish();
        page.FaviconChanged += (_, _) => Publish();
        page.IsDocumentPlayingAudioChanged += (_, _) => Publish();
        page.NewWindowRequested += (_, args) =>
        {
            args.Handled = true;
            if (Uri.TryCreate(args.Uri, UriKind.Absolute, out var uri) &&
                (uri.Scheme is "http" or "https" ||
                 (uri.IsFile && Uri.TryCreate(page.Source, UriKind.Absolute, out var src) && src.IsFile)))
                NewTabRequested?.Invoke(args.Uri, tab.Id);
        };
        page.NavigationCompleted += async (sender, args) =>
        {
            tab.Loading = false;
            Publish();
            if (!args.IsSuccess || tab.Closed || _disposed || !IsNavigablePage(page.Source)) return;
            SchedulePreview(tab, 300);
            try
            {
                if (tab.Restore is { } restore)
                {
                    tab.Restore = null;
                    await page.ExecuteScriptAsync(FormattableString.Invariant(
                        $"window.scrollTo({{left:{restore.ScrollX},top:{restore.ScrollY},behavior:'instant'}})"));
                }
                if (!IsWebPage(page.Source)) return;
                var url = page.Source;
                var version = tab.NavigationVersion;
                var candidate = await ProbeAsync(page);
                if (tab.Closed || version != tab.NavigationVersion || url != page.Source) return;
                tab.Manifest = candidate;
                if (_active == tab) PwaManifestDetected?.Invoke(tab.Id, candidate);
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
        };
        page.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All, CoreWebView2WebResourceRequestSourceKinds.All);
        page.WebResourceRequested += (_, args) =>
        {
            if (_disposed || tab.Closed) return;
            var request = args.Request.Uri;
            if (Uri.TryCreate(request, UriKind.Absolute, out var uri) && uri.IsFile) return;
            var source = page.Source;
            var type = args.ResourceContext switch
            {
                CoreWebView2WebResourceContext.XmlHttpRequest or CoreWebView2WebResourceContext.Fetch => "xmlhttprequest",
                _ => args.ResourceContext.ToString().ToLowerInvariant()
            };
            if (!_core.CheckAdblockUrl(request, source, type).Blocked) return;
            args.Response = _environment!.CreateWebResourceResponse(new InMemoryRandomAccessStream(), 403, "Blocked", "Content-Length: 0");
            _core.RecordBlockedRequest(tab.Id, source);
        };
        page.DOMContentLoaded += async (_, _) =>
        {
            if (_disposed || tab.Closed) return;
            // NavigationCompleted can lag behind visible navigation bars while
            // images and third-party resources load. Apply once the DOM exists.
            tab.DomReady = true;
            if (tab == _active) _ = SyncClearanceAsync(tab);
            if (!IsWebPage(page.Source)) return;
            try
            {
                var filters = _core.GetCosmeticFilters(page.Source);
                if (filters.HideSelectors.Count == 0 && string.IsNullOrEmpty(filters.InjectedScript)) return;
                var css = string.Join("\n", filters.HideSelectors.Select(selector => selector + "{display:none!important}"));
                var literal = JsonSerializer.Serialize(css, WedgedJsonContext.Default.String);
                await page.ExecuteScriptAsync($"(()=>{{const s=document.createElement('style');s.textContent={literal};document.documentElement.append(s)}})();\n" +
                    filters.InjectedScript);
            }
            catch (Exception ex) { Debug.WriteLine(ex); }
        };
        page.WebMessageReceived += (_, args) => Receive(tab, args, token);
        await page.AddScriptToExecuteOnDocumentCreatedAsync(PageScript(token, enableBrowserShortcuts: tab.Controller is null));
    }

    private void Receive(Tab tab, CoreWebView2WebMessageReceivedEventArgs args, string token)
    {
        if (tab.Closed || !Uri.TryCreate(args.Source, UriKind.Absolute, out var origin)) return;
        try { HandleMessage(tab, args.WebMessageAsJson, token, origin); }
        catch (JsonException) { } // Untrusted pages may post deeply nested JSON.
    }

    private void HandleMessage(Tab tab, string json, string token, Uri origin)
    {
        using var message = JsonDocument.Parse(json);
        var data = message.RootElement;
        if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("wedged", out var key) ||
            key.ValueKind != JsonValueKind.String || !key.ValueEquals(token) ||
            !data.TryGetProperty("event", out var kind) || kind.ValueKind != JsonValueKind.String) return;
        if (kind.ValueEquals("composition") && tab.Controller != null)
        {
            tab.IsComposing = data.TryGetProperty("active", out var active) && active.ValueKind == JsonValueKind.True;
            return;
        }
        if (kind.ValueEquals("shortcut") && tab.Controller is null && _active == tab && _foreground &&
            data.TryGetProperty("key", out var shortcut) && shortcut.ValueKind == JsonValueKind.Number &&
            shortcut.TryGetUInt16(out var code))
        {
            var keyCode = (VirtualKey)code;
            bool Modifier(string name) => data.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.True;
            var ctrl = Modifier("ctrl");
            var shift = Modifier("shift");
            var alt = Modifier("alt");
            if (IsBrowserShortcut(keyCode, ctrl, shift, alt))
                RequestShortcut(keyCode, ctrl, shift, alt);
            return;
        }
        if (kind.ValueEquals("scroll") && data.TryGetProperty("range", out var range) &&
            range.ValueKind == JsonValueKind.Array && range.GetArrayLength() == 2 &&
            range[0].ValueKind == JsonValueKind.Number && range[0].TryGetDouble(out var y) && double.IsFinite(y) &&
            range[1].ValueKind == JsonValueKind.Number && range[1].TryGetDouble(out var max) && double.IsFinite(max) && max >= 0)
        {
            var top = Math.Clamp(y, 0, max);
            var delta = top - tab.Scroll;
            // Restoring the end of the page after an inset or viewport change
            // moves the scroll offset without any input from the user.
            var reflow = tab.ScrollRange != max && top >= max - 1;
            tab.ScrollRange = max;
            tab.Scroll = top;
            if (delta != 0) SchedulePreview(tab, 200);
            // Preserve the (delta, offset) contract. Zero travel resets the follower
            // on short documents, even if resize alone changed the scroll range.
            if (_active == tab && ((!reflow && delta != 0) || top == 0 || max < 160))
                ActiveViewportScrollChanged?.Invoke(max < 160 ? 0 : delta, top);
            return;
        }
        if (_active == tab && _foreground && origin.Scheme == "https") ForwardToast(data, origin);
    }

    internal void ForwardToast(JsonElement data, Uri origin)
    {
        if (data.TryGetProperty("event", out var kind) && kind.ValueKind == JsonValueKind.String && kind.ValueEquals("toast")
            && data.TryGetProperty("title", out var title) && title.ValueKind == JsonValueKind.String
            && data.TryGetProperty("body", out var body) && body.ValueKind == JsonValueKind.String)
            Toast?.Invoke(title.GetString()!, body.GetString()!, origin.Host);
    }

    internal static string PageScript(string token, bool enableBrowserShortcuts = false) => $$"""
        (() => {
          if (self !== top || !window.chrome?.webview) return;
          const post = chrome.webview.postMessage.bind(chrome.webview);
          const send = message => post({wedged:"{{token}}", ...message});
          if ({{(enableBrowserShortcuts ? "true" : "false")}}) {
            // The WinUI bridge can own focus outside the XAML accelerator route.
            addEventListener('keydown', e => {
              if (!e.isTrusted || e.metaKey || e.isComposing || e.keyCode === 229) return;
              const {ctrlKey:ctrl, shiftKey:shift, altKey:alt} = e;
              const key = /^Key[A-Z]$/.test(e.code) ? e.code.charCodeAt(3)
                : ({ArrowLeft:37, ArrowRight:39, F5:116, F12:123, Comma:188})[e.code] ?? e.keyCode;
              let match;
              if (alt) match = !ctrl && !shift && (key === 37 || key === 39);
              else if (ctrl) {
                const letter = String.fromCharCode(key);
                match = shift ? letter === 'N' || letter === 'P' : key === 188 || 'LTWSFHJRN'.includes(letter);
              } else match = !shift && (key === 116 || key === 123);
              if (!match) return;
              e.preventDefault();
              e.stopImmediatePropagation();
              if (!e.repeat) send({event:'shortcut', key, ctrl, shift, alt});
            }, true);
          } else {
            // Composition controllers receive accelerators before the DOM keydown event.
            const composition = e => {
              if (e.isTrusted) send({event:'composition', active:e.type === 'compositionstart'});
            };
            addEventListener('compositionstart', composition, true);
            addEventListener('compositionend', composition, true);
            addEventListener('blur', composition);
          }
          let lastY, lastMax;
          const reconcile = () => {
            const root = document.scrollingElement;
            if (!root) return;
            const max = Math.max(0, root.scrollHeight - root.clientHeight);
            const y = Math.min(max, Math.max(0, scrollY));
            if (y === lastY && max === lastMax) return;
            lastY = y;
            lastMax = max;
            send({event:'scroll', range:[y, max]});
          };
          let frame = 0;
          const schedule = () => {
            if (!frame) frame = requestAnimationFrame(() => { frame = 0; reconcile(); });
          };
          for (const event of ['pageshow','scroll','resize'])
            addEventListener(event, schedule, {passive:true});
          addEventListener('DOMContentLoaded', () => {
            if (document.body) new ResizeObserver(schedule).observe(document.body);
          }, {once:true});
          const Native = window.Notification;
          if (!Native || !isSecureContext) return;
          window.Notification = new Proxy(Native, {
            construct(target, args) {
              if (target.permission !== 'granted' || document.visibilityState !== 'visible')
                return Reflect.construct(target, args);
              send({event:'toast', title:String(args[0]), body:String(args[1]?.body ?? '')});
              const notification = new EventTarget();
              notification.close = () => notification.dispatchEvent(new Event('close'));
              return notification;
            }
          });
        })()
        """;

    public Task<PwaManifestCandidate?> ProbeActivePageManifestAsync() =>
        _active is null ? Task.FromResult<PwaManifestCandidate?>(null) : ProbeAsync(_active.Page);

    internal static PwaManifestCandidate? PageCandidate(string url, string? title, string? favicon)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https")) return null;
        var name = string.Join(" ", (title ?? "").Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries));
        if (name.Length == 0 || name == url)
            name = uri.Host.StartsWith("www.", StringComparison.OrdinalIgnoreCase) ? uri.Host[4..] : uri.Host;
        return new(name, url, new Uri(uri, "/").AbsoluteUri, null, favicon, null);
    }

    public async Task<PwaManifestCandidate?> BuildInstallCandidateForActivePageAsync()
    {
        if (_disposed || _active is not { Closed: false } tab) return null;
        var page = tab.Page;
        var url = page.Source;
        if (!IsWebPage(url)) return null;
        var version = tab.NavigationVersion;
        bool IsActive() => !_disposed && _active == tab && !tab.Closed;
        bool IsCurrent() => IsActive() && version == tab.NavigationVersion && page.Source == url;

        try
        {
            var candidate = await ProbeInstallCandidateAsync().WaitAsync(TimeSpan.FromSeconds(4));
            if (IsCurrent()) return candidate;
        }
        catch (Exception ex) { Debug.WriteLine(ex); }

        return IsActive() ? PageCandidate(page.Source, page.DocumentTitle, page.FaviconUri) : null;

        async Task<PwaManifestCandidate?> ProbeInstallCandidateAsync()
        {
            if (await ProbeAsync(page) is { } manifest) return manifest;
            if (!IsCurrent()) return null;
            var json = await page.ExecuteScriptAsync("""
                (() => {
                  const meta = selector => document.querySelector(selector)?.content.trim();
                  const name = meta('meta[name="application-name" i]') || meta('meta[property="og:site_name" i]');
                  const theme = meta('meta[name="theme-color" i]');
                  const icon = document.querySelector('link[rel~="apple-touch-icon" i][href]')?.href ||
                               document.querySelector('link[rel~="icon" i][href]')?.href;
                  return [name, /^#(?:[0-9a-f]{3}|[0-9a-f]{6})$/i.test(theme) ? theme : null, icon];
                })()
                """);
            if (!IsCurrent()) return null;
            using var metadata = JsonDocument.Parse(json);
            var values = metadata.RootElement;
            var title = values[0].GetString() ?? page.DocumentTitle;
            var theme = values[1].GetString();
            var icon = values[2].GetString() ?? page.FaviconUri;
            if (PageCandidate(url, title, icon) is not { } candidate) return null;
            var png = await ReadIconAsync(page, icon);
            return candidate with { ThemeColor = theme, IconPngBytes = png };
        }
    }

    private static async Task<PwaManifestCandidate?> ProbeAsync(CoreWebView2 page)
    {
        if (!Uri.TryCreate(page.Source, UriKind.Absolute, out var origin) || origin.Scheme is not ("http" or "https")) return null;
        var links = await page.ExecuteScriptAsync("""
            (() => {
              const manifest = document.querySelector('link[rel~="manifest" i]')?.href;
              const icon = document.querySelector('link[rel~="icon" i]')?.href;
              return manifest ? {manifest,icon} : null;
            })()
            """);
        if (links == "null") return null;
        // ExecuteScriptAsync does not await promises. Fetch with page credentials and CORS.
        var expression = $$"""
            (async ({manifest,icon}) => {
              const response = await fetch(manifest, {signal:AbortSignal.timeout(5000)});
              if (!response.ok) return null;
              const m = await response.json();
              if (!m || typeof m !== 'object' || Array.isArray(m)) return null;
              const base = response.url;
              const start = new URL(m.start_url || location.href, base);
              if (start.origin !== location.origin) return null;
              const scope = new URL(m.scope || '.', m.scope ? base : start);
              const best = m.icons?.find(i => /512x512|any/.test(i.sizes)) || m.icons?.[0];
              const iconUrl = best?.src ? new URL(best.src, base).href : icon;
              const name = m.name?.trim() || m.short_name?.trim() || document.title.trim() || location.hostname;
              return {name,startUrl:start.href,scope:scope.href,themeColor:m.theme_color,iconUrl};
            })({{links}})
            """;
        using var response = await EvaluateAsync(page, expression);
        if (!response.RootElement.GetProperty("result").TryGetProperty("value", out var value)) return null;
        var candidate = value.Deserialize(WedgedJsonContext.Default.PwaManifestCandidate);
        if (candidate is null || !Uri.TryCreate(candidate.StartUrl, UriKind.Absolute, out var start) ||
            start.GetLeftPart(UriPartial.Authority) != origin.GetLeftPart(UriPartial.Authority)) return null;
        return candidate with { IconPngBytes = await ReadIconAsync(page, candidate.IconUrl) };
    }

    private static async Task<byte[]?> ReadIconAsync(CoreWebView2 page, string? iconUrl)
    {
        if (string.IsNullOrWhiteSpace(iconUrl)) return null;
        try
        {
            var url = JsonSerializer.Serialize(iconUrl, WedgedJsonContext.Default.String);
            var expression = $$"""
                (async () => {
                  const image = new Image();
                  image.crossOrigin = 'anonymous';
                  image.src = {{url}};
                  await Promise.race([image.decode(), new Promise((_, reject) => setTimeout(reject, 2000))]);
                  const canvas = document.createElement('canvas');
                  canvas.width = canvas.height = 512;
                  canvas.getContext('2d').drawImage(image, 0, 0, 512, 512);
                  return canvas.toDataURL('image/png').split(',')[1];
                })()
                """;
            using var response = await EvaluateAsync(page, expression).WaitAsync(TimeSpan.FromSeconds(2));
            if (response.RootElement.GetProperty("result").TryGetProperty("value", out var value) &&
                value.TryGetBytesFromBase64(out var png) && png.Length > 0) return png;
        }
        catch (Exception ex) { Debug.WriteLine(ex); }
        // Rust synthesizes a multi-resolution monogram when decoding or CORS fails.
        return null;
    }

    private static async Task<JsonDocument> EvaluateAsync(CoreWebView2 page, string expression)
    {
        var literal = JsonSerializer.Serialize(expression, WedgedJsonContext.Default.String);
        var json = await page.CallDevToolsProtocolMethodAsync("Runtime.evaluate",
            $$"""{"expression":{{literal}},"awaitPromise":true,"returnByValue":true}""");
        return JsonDocument.Parse(json);
    }
}
