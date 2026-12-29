> **语言**: [English](./README.md) | 简体中文

# Wedged Browser

**Wedged**（统一包名：`app.doubao.wedged`）是一款**零内置渲染引擎、纯系统 WebView 驱动、无头 Rust 核心 + 四端第一方当代原生界面**的超轻量现代浏览器，原生覆盖 Windows、macOS、iOS / iPadOS 与 Android。

- **零内置引擎的极致轻量**：安装包仅数 MB，直接复用操作系统常驻 WebView 运行时与硬件媒体解码管线，彻底告别数百 MB 的冗余内核分发。
- **宽窄合一的空间与物理交互**：宽屏桌面/平板呈现优雅的 **Zen / Arc 式垂直工作区侧边栏**，窄屏手机/小窗无缝坍缩为 **Safari 级 120Hz 物理跟手底部悬浮胶囊**。
- **不妥协的专业级能力**：Rust 核心直驱零 JS 开销 `adblock-rust` 原生内容过滤、四端深度定制的 CRX 扩展运行时、宿主内嵌分屏 DevTools、免 CORS 本地多文件项目安全挂载与原生级独立 PWA 容器。
- **零历史包袱无头核心**：单一 Rust (`Crux`) 无副作用状态机统管标签树、`SQLite (WAL + FTS5)` 毫秒级全文历史检索，以及原生面向实时跨端同步的 CRDT/HLC 数据基座。

---

## 全局标识契约与“零历史包袱”准则

- **项目仓库名**：`Wedged Browser`
- **应用名称与全 UI 自称**：**`Wedged`**（全平台桌面/启动器图标、菜单栏、窗口标题与应用内文案严格统一）
- **统一包名 / Bundle ID / Application ID**：**`app.doubao.wedged`**（衍生子组件与 PWA 容器统一使用 **`app.doubao.wedged.*`**）
- **零历史包袱（Zero Legacy Baggage）**：严格锁定最新一代操作系统基线与第一方当代原生技术栈，严禁任何旧平台兼容分支与过时 API 写法。

---

## 目标平台与当代原生技术栈

| 层级 / 平台 | 最低系统基线 | 第一方当代原生技术栈 |
| :--- | :--- | :--- |
| **Shared Core** | 全平台共享 | **Rust (Edition 2024)** · `Crux` 无副作用状态机 · `facet` / `UniFFI` 零反射绑定 · `SQLite (WAL + FTS5)` · CRDT/HLC 实时同步基座 · **`adblock-rust`** |
| **Windows** | **Windows 11 26H2+** | **WinUI 3** (最新 Windows App SDK) · **C# / .NET 11** (`net11.0-windows...`, **Native AOT**) · **Edge WebView2** |
| **macOS** | **macOS 27+** | **Swift 6+** (`@Observable`, Strict Concurrency) · **SwiftUI (Liquid Glass)** · `AppKit` WebView 容器池 · **WebKit** (`WKWebView` + `WKWebExtensionController`) |
| **iOS / iPadOS** | **iOS / iPadOS 27+** | **Swift 6+** (`@Observable`, Strict Concurrency) · **SwiftUI (Liquid Glass)** · `UIKit` WebView 容器池 · **WebKit** (`WKWebView` + `WKWebExtensionController`) |
| **Android** | **Android 17+ (API 37+)** | **Kotlin 2.3+** · **Jetpack Compose (Material 3 Expressive)** · 最新 `androidx.webkit` (`JavaScriptExecutionWorld`、`WebViewAssetLoader`、带 Cookie 请求拦截) |

---

## 架构与子系统能力约束宪章

所有架构纲领、不可逾越红线（Hard Redlines）与平台调研实锤结论均沉淀于 [`docs/zh-CN/`](./docs/zh-CN/00-index.md)：

1. [**00 · 文档总览索引**](./docs/zh-CN/00-index.md) — 全局命名契约、包名命名空间与双轨编译宏约定。
2. [**01 · 愿景与平台物理边界**](./docs/zh-CN/01-vision-and-platform-boundaries.md) — 产品核心定位、最低 OS 基线与系统 WebView 客观能力边界。
3. [**02 · 核心架构与同步基座**](./docs/zh-CN/02-architecture-and-sync-core.md) — Rust `Crux` 无头核心、零反射跨语言桥接、存储引擎与 CRDT/HLC 同步预留设计。
4. [**03 · 响应式交互与物理动效**](./docs/zh-CN/03-responsive-ux-and-motion.md) — 宽窄自适应外壳拓扑、120Hz 可打断手势物理曲线与四端当代原生视觉规范。
5. [**04 · 原生内容过滤与浏览器扩展**](./docs/zh-CN/04-extensions-and-content-blocking.md) — `adblock-rust` 原生拦截管线、CRX3 预清洗与四端扩展运行时红线。
6. [**05 · 内嵌 DevTools、本地项目与 PWA**](./docs/zh-CN/05-devtools-local-files-and-pwa.md) — 内嵌分屏开发者工具、免 CORS 本地多文件目录挂载与独立 PWA 容器规范。
7. [**06 · 打包、图标与真机验收**](./docs/zh-CN/06-packaging-assets-and-verification.md) — 跨平台图标光学缩放、动效录屏逐帧核验门控与系统级行为真人入口复现红线。
8. [**07 · 交互与视觉设计**](./docs/zh-CN/07-interaction-and-visual-design.md) — 外壳设计定稿标准，附[可交互原型](./docs/design/one-panel-prototype.html)。

---

## 双轨发行哲学 (`DIRECT_DIST` & `[STORE-GATE]`)

- **`DIRECT_DIST`（默认主线满血发行）**：面向官网与 GitHub Releases 独立分发（Windows 安装包、Apple Developer ID 公证 `.dmg`、独立 Android `.apk`、自签/侧载 iOS `.ipa`），默认启用 **100% 满血能力**（例如 macOS 原生 `_WKInspector` 零体积内嵌、CWS 扩展一键直装、`~/Applications` 本地签名 PWA 驻留）。
- **`STORE_COMPLIANT`（`[STORE-GATE]` 商店合规隔离轨道）**：所有无法通过官方应用商店（尤其是 **iOS App Store** 与 **Mac App Store**，兼顾 Google Play 与 Microsoft Store）审核的私有 API、沙盒外操作或扩展引导，均在宪章中以 **`[STORE-GATE]`** 醒目标注，并在代码层通过编译特性开关（`DIRECT_DIST` vs `STORE_COMPLIANT`）干净隔离，确保随时可零重构切出商店合规构建。
