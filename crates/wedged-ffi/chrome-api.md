# WedgedEngine chrome integration

These synchronous UniFFI methods use UTF-8 JSON for byte buffers except for the raw image input to `cache_favicon_bytes`. Run network and image operations on a shell worker. Use an app-controlled, profile-specific directory for icons. Keep private windows out of the persistent cache.

## Language and settings

```rust
set_locale(locale: String) -> Result<String>
get_ui_strings() -> Result<Vec<u8>>
get_chrome_menus(context_json: Vec<u8>) -> Result<Vec<u8>>
```

Call `set_locale` after opening each engine and on system language changes. The initial language is `en`. Simplified Chinese tags including `zh`, `zh_CN`, `zh-Hans`, `zh-Hans-CN` and `zh-SG` return `zh-CN`. Other languages return `en`. Refresh strings, settings, menus and the view model after switching. The locale is session state and creates no sync operations.

`get_ui_strings` returns an object like the following excerpt.

```json
{"locale":"zh-CN","strings":{"space.personal":"个人","tab.new":"新建标签页","page.share":"分享","find.count":"第 {current} 项，共 {total} 项"}}
```

The [dictionary](../wedged-core/src/i18n.rs) lists every key. Render named placeholders as plain text. The `{query}` in the search setting description is a literal example of the search URL token. Space names and page titles supplied by users and sites remain data.

`get_settings()` keeps the existing keys, numeric kinds, values and `choices`. Render the localized `section`, `title`, `description` and `choiceLabels[i]`. Send `choices[i]` back through `update_setting`. If labels are absent, use the raw choices. Absent `platforms` means all platforms.

```json
{"key":"ux.androidSkin","section":"界面","title":"Android 皮肤","description":"选择内置皮肤或导入自定义皮肤。","kind":2,"boolValue":false,"stringValue":"m3_expressive","choices":["m3_expressive","hyper_style"],"choiceLabels":["Material 3 Expressive（默认）","Hyper 风格"],"platforms":["android"]}
```

Android may append installed custom profiles to the two built-ins. A profile ID is an optional `custom:` prefix followed by an ASCII alphanumeric first character and ASCII alphanumerics, dots, underscores or hyphens. Consecutive or trailing dots are invalid. The shell loads configuration data and falls back to `m3_expressive` when a referenced profile is missing or incompatible.

`get_tab_context_menu(tab_id)` keeps its original `actionId`, `isEnabled`, `isChecked`, `isSeparator`, `children`, glyph and accelerator fields. Only display labels are localized.

## Chrome menu context

`platform` is required and accepts `windows`, `macos`, `ios` or `android`. All other fields are optional. This example shows the defaults.

```json
{
  "platform": "windows",
  "wide": false, "sidebarOpen": false, "liftedOpen": false, "sidebarCollapsible": true,
  "isPrivate": false, "hasTab": true, "isPinned": false, "hasUrl": false,
  "canShare": false, "canInstallPwa": false, "canDevtools": true, "canOpenFile": true,
  "directDist": false, "hasExtensions": false, "hasPwaApps": false
}
```

Use `sidebarOpen` for the docked sidebar only and `liftedOpen` for the floating panel. Supply `hasUrl=false` for a blank tab. Set capability flags according to the actual handlers available in the shell. Store builds always ignore a true `directDist`. Extension management can still be available for Apple native extensions or an existing registry.

The result contains `pageMenu` and `moreMenu`, both arrays of recursive entries. An example leaf is shown below.

```json
{"id":"tab.pin","label":"取消固定标签页","enabled":true,"visible":true,"isSeparator":false,"children":[]}
```

Skip invisible entries, render separators with native dividers, and use the native submenu indicator for nonempty children. Dispatch enabled leaves by ID. The order below uses vertical bars for separators.

- Page uses `page.share`, `page.copyLink`, `tab.pin` | `page.find`, `page.contentBlocking`, `page.extensions`, `page.installPwa` | `page.devtools`. The `tab.pin` command toggles the current state.
- More uses `more.thisPage` | `more.privateWindow`, `more.history`, `more.downloads` | panel action, `more.settings`. The children of `more.thisPage` exactly match `pageMenu`.
- The panel action is `more.openSidebar` or `more.closeSidebar` on wide layouts, and `more.openTabList` or `more.closeTabList` on narrow layouts. Opening a lifted panel on a wide layout keeps `more.openSidebar` available while the sidebar is collapsed.
- A single divider precedes any tail. Desktop shells have `more.newWindow` and optionally `more.openFile`. Non-private windows with installed apps have `more.webApps`.

## Site icons

```rust
resolve_site_favicon(page_url: String, candidate_urls_json: Vec<u8>, cache_root_dir: String) -> Result<Vec<u8>>
get_cached_favicon(page_url: String, cache_root_dir: String) -> Result<Vec<u8>>
cache_favicon_bytes(page_url: String, image_bytes: Vec<u8>, source_url: Option<String>, cache_root_dir: String) -> Result<Vec<u8>>
```

Pass an HTTP(S) page URL. Send a JSON string array in preference order, such as `["/apple-touch-icon.png","/favicon.png","/manifest-192.png"]`, or `[]`. Resolve checks the origin cache, tries the supplied URLs and then requests `/favicon.ico`. Relative URLs resolve against the page. HTTP(S) fetches use a four-second request timeout, three redirects at most and an eight-second shared network budget. Data URIs support base64 and percent encoding. PNG, ICO, JPEG, WebP, GIF and BMP are sniffed by content. SVG and invalid images are skipped. The input limit is 2 MiB and each decoded dimension is limited to 2048 pixels.

```json
{"ok":true,"path":"/cache/<sha256>.png","sourceUrl":"https://example.org/icon.png","width":128,"height":128}
```

- The filename is lowercase SHA-256 hex of the normalized origin, including a non-default port. The normalized PNG preserves aspect ratio up to 256 pixels. Use the returned path locally. A lookup reads a fixed-size PNG header without network access. `sourceUrl` is nullable and absent provenance is returned as null on disk hits.
- A miss or invalid image returns `{"ok":false,"path":null,"sourceUrl":null,"width":0,"height":0}`. A failed resolution suppresses repeated attempts for the origin for 60 seconds. Malformed JSON, invalid page URLs and cache write errors return an FFI error.
- Raw bytes from a WebView can replace a cached image or recover immediately from a miss. No method modifies a tab automatically. Check the current tab URL before displaying the result. Avoid placing device paths or authenticated URLs in synced tab metadata.

## PWA installation

The existing `prepare_pwa_install` and `prepare_pwa_install_for_platform` methods accept the existing candidate JSON, or the output of `parse_pwa_manifest` with optional additional fields.

```json
{
  "name":"Notes","startUrl":"https://example.org/app/","scope":"/app/",
  "themeColor":null,"iconPngBytes":null,"iconUrl":null,
  "icons":[{"src":"https://example.org/512.png","sizes":"512x512","type":"image/png"}],
  "iconUrls":["https://example.org/touch.png"],"faviconCacheDir":"/cache"
}
```

Use the same favicon directory as the site icon APIs. Priority is inline base64 `iconPngBytes`, manifest `icons` ranked by reported size, ordered `iconUrls`, legacy `iconUrl`, cached PNG for the start origin, origin favicon, then the generated monogram. Prefer absolute icon URLs. The optional directory also accepts `favicon_cache_dir`.

The existing app record and `iconPath` contract are unchanged. Windows receives a 16/32/48/256 ICO, Android a 512 PNG and iOS a 1024 PNG. macOS retains the ICNS path, with a sibling 1024 PNG obtained by replacing `.icns` with `.macos.png`.
