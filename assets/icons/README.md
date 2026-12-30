# Wedged icons

[简体中文](README.zh-CN.md) · [Asset catalog](catalog.json)

Wedged (`app.doubao.wedged`) takes its mark from a letter wedged in a partly open door. A diagonal shaft of light marks the gap. The floating designs separate the door into two wings around the letter. At tray and notification sizes, the system glyph keeps the gap and envelope fold and drops the wax seal.

## Family

| ID | Design | Platforms |
| --- | --- | --- |
| `threshold-classic` | Threshold Classic, default | Desktop and mobile |
| `threshold-dramatic` | Threshold Dramatic | Mobile |
| `threshold-glass` | Threshold Glass | Mobile |
| `floating-classic` | Floating Threshold Classic | Desktop and mobile |
| `floating-luminous` | Floating Threshold Luminous | Mobile |

Each design has a matching `-mono` mark. All five and `wedged-glyph-mono` are available for Windows and the macOS menu bar. Paths in [catalog.json](catalog.json) are relative to this directory.

Windows renders both desktop variants from the freeform `source/desktop/` masters with tighter framing: including the glow, the artwork spans about 93% of each axis for taskbar icons and 89% for large tiles. Following the macOS 26/27 Liquid Glass squircle specification, macOS app icons use the full-bleed opaque RGB masters from `source/mobile/`—matching iOS `any.png`—so the system masks the squircle directly without double margins.

## Rebuild

Install Bun, librsvg (`rsvg-convert`) and ImageMagick 7 (`magick`) on PATH. Run from the repository root.

```sh
bun assets/icons/scripts/build-icons.mjs
```

The script reads only the local SVG masters and monochrome manifest, rewrites generated files and the catalog, and checks PNG dimensions, ICO frames, ICNS headers and JSON. No npm packages or Apple tools are required. For byte-for-byte comparisons, use the same tool builds. Tested on Windows with Bun 1.5.0, librsvg 2.63.5 and ImageMagick 7.1.2-38.

## Layout

- `source/desktop/` holds two freeform SVGs for Windows. `source/mobile/` holds five full-bleed opaque SVGs shared by iOS, Android and macOS app icons. `source/monochrome/` holds six white SVGs and their manifest.
- `dist/windows/` contains PNG-backed ICO files and WinUI/MSIX images. Under `monochrome/`, light means white ink and dark means black. PNGs are grouped by pixel size.
- `dist/macos/` contains full-bleed opaque RGB iconsets, ICNS files and Xcode app icon sets for OS squircle masking. The 512 pt @2x slot supplies 1024 px. Use `menubar/WedgedMenuBar.imageset` for the system template or a named sibling for a themed template.
- `dist/ios/` contains five universal iPhone/iPad app icon sets. Each pairs an opaque RGB default with a transparent white tinted image at 1024 px.
- `dist/android/` contains launcher mipmaps and Play Store artwork per variant. The `monochrome/drawable-*` layers use 108 dp canvases. Each SVG is centered at 64–68% scale to keep the artwork inside the 66 dp safe circle. The shared `notification/` drawables use the 24 dp glyph.
