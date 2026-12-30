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
                var candidate = await ProbeAsync(page);
                if (tab.Closed || url != page.Source) return;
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
            if (_disposed || tab.Closed || !IsWebPage(page.Source)) return;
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
            tab.Scroll = top;
            if (delta != 0) SchedulePreview(tab, 200);
            // Preserve the (delta, offset) contract. Zero travel resets the follower
            // on short documents, even if resize alone changed the scroll range.
            if (_active == tab && (delta != 0 || top == 0 || max < 160))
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
        // ExecuteScriptAsync does not await promises. Fetch with page credentials and CORS,
        // and let Chromium decode the icon into a bounded PNG before crossing the bridge.
        var expression = $$"""
            (async ({manifest,icon}) => {
              const response = await fetch(manifest, {signal:AbortSignal.timeout(5000)});
              if (!response.ok) return null;
              const m = await response.json();
              const base = response.url;
              const start = new URL(m.start_url || location.href, base);
              if (start.origin !== location.origin) return null;
              const scope = new URL(m.scope || '.', m.scope ? base : start);
              const best = m.icons?.find(i => /512x512|any/.test(i.sizes)) || m.icons?.[0];
              const iconUrl = best?.src ? new URL(best.src, base).href : icon;
              let iconPngBytes;
              if (iconUrl) {
                try {
                  const image = new Image();
                  image.crossOrigin = 'anonymous';
                  image.src = iconUrl;
                  await Promise.race([image.decode(),new Promise((_,reject)=>setTimeout(reject,4000))]);
                  const c = document.createElement('canvas');
                  c.width = c.height = 512;
                  c.getContext('2d').drawImage(image,0,0,512,512);
                  iconPngBytes = c.toDataURL('image/png').split(',')[1];
                } catch {}
              }
              return {name:m.name || m.short_name || document.title,startUrl:start.href,scope:scope.href,
                      themeColor:m.theme_color,iconUrl,iconPngBytes};
            })({{links}})
            """;
        var literal = JsonSerializer.Serialize(expression, WedgedJsonContext.Default.String);
        var json = await page.CallDevToolsProtocolMethodAsync("Runtime.evaluate",
            $$"""{"expression":{{literal}},"awaitPromise":true,"returnByValue":true}""");
        using var response = JsonDocument.Parse(json);
        if (!response.RootElement.GetProperty("result").TryGetProperty("value", out var value)) return null;
        var candidate = value.Deserialize(WedgedJsonContext.Default.PwaManifestCandidate);
        return candidate != null && Uri.TryCreate(candidate.StartUrl, UriKind.Absolute, out var start)
            && start.GetLeftPart(UriPartial.Authority) == origin.GetLeftPart(UriPartial.Authority) ? candidate : null;
    }
}
