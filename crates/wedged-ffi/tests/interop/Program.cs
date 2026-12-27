// Publish with Native AOT after build-rust-and-bindings.ps1. Run again with
// --fallback in a directory without wedged_ffi.dll to test native load failure.
using System.Runtime.CompilerServices;
using System.Text.Json;
using Wedged.WinUI.Bridge;
using Wedged.WinUI.Contracts;

static void Check(bool ok, [CallerArgumentExpression(nameof(ok))] string? expression = null)
{
    if (!ok) throw new InvalidOperationException(expression);
}

Check(!JsonSerializer.IsReflectionEnabledByDefault);
if (args is ["--fallback"])
{
    using var fallback = RustCoreBridge.CreateDefaultOrFallback(":memory:");
    Check(fallback is InMemoryFallbackCoreService);
    Console.WriteLine("Missing DLL fallback passed.");
    return;
}

var root = Directory.CreateTempSubdirectory("wedged-interop-");
try
{
    var db = Path.Combine(root.FullName, "profile", "wedged.db");
    using var core = RustCoreBridge.CreateDefaultOrFallback(db);
    Check(core is RustCoreBridge);
    int events = 0;
    BrowserViewModel? latest = null;
    core.StateChanged += vm => { events++; latest = vm; };
    var initial = core.GetViewModel();
    var work = core.CreateSpace("工作");
    var tab = core.OpenTab("https://example.org/");
    Check(latest?.ActiveTabId == tab.Id && events == 2);
    Check(core.GetTabHistorySnapshot(tab.Id) is null);
    core.UpdateTabNavigation(tab.Id, tab.Url, "标题", null, false, true, false);
    core.SaveTabHistorySnapshot(tab.Id, new(0, [new(tab.Url, "标题")], 1.5, 3));
    Check(core.GetTabHistorySnapshot(tab.Id)?.Entries.Single().Title == "标题");
    Check(core.GetTabContextMenu(tab.Id).Any(item => item.Children.Count > 0));
    Check(core.QueryOmniBar("example").Any(s => s.Kind == OmniBarSuggestionKind.OpenTab));
    Check(core.GetSettings().Any(s => s.Kind == SettingItemKind.Toggle));
    Check(core.CheckAdblockUrl("https://doubleclick.net/ad.js", tab.Url, "script").Blocked);
    Check(core.GetCosmeticFilters(tab.Url).HideSelectors.Count > 0);
    Check(events == 4);
    Check(core.RecordBlockedRequest(tab.Id, tab.Url).Adblock.TotalBlockedCount == 1);
    Check(core.ToggleSiteAllowlist("example.org").Adblock.CurrentSiteAllowlisted);
    Check(!core.SetAdblockEnabled(false).Adblock.Enabled);
    Check(core.UpdateSetting("adblock.enabled", "true").Adblock.Enabled);
    var background = core.OpenTab("example.net", work.ActiveSpaceId, tab.Id, false);
    Check(core.EvaluateMemoryPolicyTick(long.MaxValue).Single() == (background.Id, TabMemoryTier.Suspended));
    core.SetTabMemoryTier(background.Id, TabMemoryTier.Suspended);
    core.ActivateTab(background.Id);
    core.TogglePinTab(background.Id);
    core.MoveTab(background.Id, initial.ActiveSpaceId, null, 0);
    core.CloseTab(background.Id);
    core.SwitchSpace(initial.ActiveSpaceId);
    core.DeleteSpace(work.ActiveSpaceId);
    Check(events == 16);
    var project = Directory.CreateDirectory(Path.Combine(root.FullName, "site"));
    Check(core.RegisterLocalProject(project.FullName).EntryUrl.EndsWith("/index.html"));
    var pwa = core.PreparePwaInstall(new("Test", tab.Url, "/", null, null, null), root.FullName);
    Check(File.Exists(pwa.IconPath));
    core.UpdatePwaShortcutPath(pwa.Id, "test.lnk");
    Check(core.ListPwaApps().Single().ShortcutPath == "test.lnk");
    var src = Directory.CreateDirectory(Path.Combine(root.FullName, "source"));
    File.WriteAllText(Path.Combine(src.FullName, "manifest.json"),
        """{"name":"Interop","version":"1","manifest_version":3}""");
    var ext = core.InstallExtensionPackage(src.FullName, Path.Combine(root.FullName, "extensions"));
    Check(ext.TargetProfile == "WinWebView2");
    Check(!core.SetExtensionEnabled(ext.ExtensionId, false).Extensions.Single().Enabled);
    Check(core.RemoveExtension(ext.ExtensionId).Extensions.Count == 0);
    Check(core.GetSyncStatusJson().Contains(initial.DeviceNodeId));
    Check(events == 22);
    Console.WriteLine("Native bridge passed with 22 state changes.");
}
finally
{
    root.Delete(recursive: true);
}
