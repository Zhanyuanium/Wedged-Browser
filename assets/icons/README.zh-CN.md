# Wedged 图标库

[English](README.md) · [资源索引](catalog.json)

Wedged（`app.doubao.wedged`）的标志取自一封夹在微启门扉间的信。斜射的晨光勾出门缝，浮光双翼系列则将门扉拆成前后错落的两翼，让信笺穿插其间。托盘和通知栏使用专门绘制的小字形，省去火漆印，保留门缝和信封折线。

## 图标家族

| 标识 | 名称 | 平台 |
| --- | --- | --- |
| `threshold-classic` | 微启门扉·经典（默认） | 桌面和移动 |
| `threshold-dramatic` | 斜隙张力 | 移动 |
| `threshold-glass` | 液态霜玻 | 移动 |
| `floating-classic` | 浮光双翼·经典 | 桌面和移动 |
| `floating-luminous` | 浮光双翼·极简霜玻 | 移动 |

每款图标都有对应的 `-mono` 单色版。Windows 和 macOS 菜单栏还提供系统字形 `wedged-glyph-mono`，共六款。[catalog.json](catalog.json) 中的路径均相对于本目录。

Windows 的两款桌面图标基于 `source/desktop/` 自由轮廓母稿收紧了留白：计入光晕后，任务栏图标的宽高各约占画布的 93%，大磁贴约占 89%。macOS 应用图标遵循 macOS 26/27 Liquid Glass 统一圆角矩形（squircle）规范，与 iOS `any.png` 一致改用 `source/mobile/` 铺满画布的不透明 RGB 母稿，交由系统直接裁切圆角矩形，消除双重留白。

## 复现构建

确保 PATH 中有 Bun、librsvg 的 `rsvg-convert` 和 ImageMagick 7 的 `magick`，在仓库根目录执行以下命令。

```sh
bun assets/icons/scripts/build-icons.mjs
```

脚本从本目录的 SVG 母稿和单色清单生成资源，覆盖同名产物并更新索引，自动检查 PNG 尺寸、ICO 帧、ICNS 文件头和 JSON 语法。无需安装 npm 包或 Apple 开发工具。逐字节比对时请保持工具版本及构建环境一致。本次在 Windows 上使用 Bun 1.5.0、librsvg 2.63.5 和 ImageMagick 7.1.2-38 验证。

## 目录结构

- `source/desktop/` 存放两份供 Windows 使用的自由轮廓桌面母稿，`source/mobile/` 存放五份供 iOS、Android 及 macOS 应用图标使用的铺满画布不透明母稿，`source/monochrome/` 存放六份白色单色母稿及清单。
- `dist/windows/` 提供内嵌 PNG 帧的 ICO 和 WinUI/MSIX 资源。`monochrome/` 下的 light 表示白色图形，dark 表示黑色图形，PNG 按像素尺寸分目录存放。
- `dist/macos/` 提供铺满画布的不透明 RGB iconset、ICNS 和 Xcode 应用图标集，由系统统一裁切圆角矩形。512 pt 的 @2x 槽位对应 1024 像素。菜单栏默认使用 `menubar/WedgedMenuBar.imageset`，同级目录提供五款主题模板。
- `dist/ios/` 提供五套 iPhone 与 iPad 通用图标集。每套包含不透明 RGB 默认图和透明背景的白色 tinted 图，均为 1024 像素。
- `dist/android/` 按款式提供启动器 mipmap 和 Play 商店图标。`monochrome/drawable-*` 使用 108 dp 画布，按各款轮廓将 SVG 居中缩放至 64%～68%，确保图形位于直径 66 dp 的安全圆内。共用的 `notification/` 采用 24 dp 系统字形。
