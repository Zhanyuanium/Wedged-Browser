> **语言**: [English](../01-vision-and-platform-boundaries.md) | 简体中文 · [文档总览](./00-index.md)

# 01 — 产品标识、平台基线与真实能力边界

## 1. 全局命名标识与系统最低基线

全仓库代码、工程清单、打包脚本与 UI 文案必须 100% 遵循唯一标识规范：
- **GitHub 仓库 / 项目名称**：`Wedged Browser`
- **应用显示名称与应用内自称**：**`Wedged`**（系统桌面/启动器图标、macOS 顶栏菜单、窗口标题栏、关于页及一切应用内面向用户的文案一律只称 **`Wedged`**，严禁出现 `Wedged Browser`）。
- **全平台统一包名 / Bundle ID / Application ID**：**`app.doubao.wedged`**（衍生辅助进程、扩展桥接组件与独立 PWA 容器统一采用 `app.doubao.wedged.<subcomponent>` 命名空间）。

| 目标平台 | 操作系统最低基线 | 强制原生 UI 与语言运行时 | 系统 WebView 内核 |
| :--- | :--- | :--- | :--- |
| **Windows** | Windows 11 26H2+ | WinUI 3 (WinAppSDK) + C# / .NET 11 (`PublishAot=true`) | Microsoft Edge WebView2 (`CoreWebView2CompositionController`) |
| **macOS** | macOS 27+ | Swift 6+ (`@Observable`) + SwiftUI Liquid Glass + AppKit `NSView` | Apple `WKWebView` (macOS WebKit) |
| **iOS / iPadOS** | iOS / iPadOS 27+ | Swift 6+ (`@Observable`) + SwiftUI Liquid Glass + UIKit `UIView` | Apple `WKWebView` (iOS WebKit) |
| **Android** | Android 17+ (API 37+) | Kotlin 2.3+ (K2) + Jetpack Compose + M3 Expressive | Android System WebView + 最新 `androidx.webkit` |

---

## 2. 四端能力天花板矩阵

鉴于 `Wedged` 坚守 **0 内置浏览器引擎**铁律，所有功能设计必须实事求是地锚定各系统自带 WebView 的真实物理上限，严禁盲目假设具备桌面完整 Chromium 的内部私有特权：

| 能力维度 | Windows (WebView2) | macOS (`WKWebView`) | iOS / iPadOS (`WKWebView`) | Android (System WebView) |
| :--- | :--- | :--- | :--- | :--- |
| **CRX / MV3 扩展兼容** | 原生 `CoreWebView2Profile.AddBrowserExtensionAsync`（高完整度 MV3） | 原生 `WKWebExtensionController` + Rust CRX 解包与清单转换 | 原生 `WKWebExtensionController` + Rust CRX 解包与清单转换 | **无原生扩展引擎**：Rust CRX Polyfill 结合 `JavaScriptExecutionWorld` 隔离世界注入 + 弹窗 WebView（受限 MV3 子集） |
| **内容与广告拦截** | Rust `adblock-rust`（`WebResourceRequested` 网络拦截 + Cosmetic 注入） | `adblock-rust` 编译为原生 `WKContentRuleList`（单表 ~15 万规则）+ 脚本 | `adblock-rust` 编译为原生 `WKContentRuleList` + Cosmetic 脚本 | Rust `adblock-rust`（`shouldInterceptRequest` + 文档起始 Cosmetic 注入） |
| **本机 DevTools** | 本机回环 CDP (`--remote-debugging-port=0`) 双 WebView2 内嵌分屏 | 通过 `_WKInspector` 原生内嵌 WebKit 审查器 **`[STORE-GATE]`** | 原生 IPC 增强版 Chobitsu + `devtools-frontend`；**无法本机断点单步暂停 JS** | 同进程 `LocalSocket` 直连 `@webview_devtools_remote_<pid>` **100% 真·原生 Chromium CDP** |
| **本地文件访问** | 默认无沙盒直开 `file://`、系统「打开方式」与分享菜单（可选虚拟 HTTPS 开发者项目挂载） | 无沙盒直开 `file://` (`DIRECT_DIST`) / 授权 `loadFileURL`、Finder「打开方式」与分享（可选回环项目挂载） | 「文件」打开方式、系统分享菜单与 `file://`（沙盒授权内 `loadFileURL` 直开，接受系统沙盒自然边界） | 系统「打开方式」(`ACTION_VIEW`)、分享菜单与本地 URI / `file://` 按系统能力直开（可选 SAF 项目挂载） |
| **PWA 安装形态** | `.lnk` + `app.doubao.wedged.pwa.<id>` 独立 AppUserModelID 无框窗口 | 向 `~/Applications` 生成本地 ad-hoc 签名独立 `.app` **`[STORE-GATE]`** | 内置无框独立应用工作台 + 自动/半自动快捷指令（`Shortcuts` / `App Intents`）添加到主屏幕 | `ShortcutManagerCompat` 桌面快捷方式 + 独立最近任务卡片（**必带 `Wedged` 宿主角标**） |

---

## 3. 四大系统级不可逾越铁幕（调研实锤红线）

后续开发 Agent **绝对禁止**编写后台保活黑科技、反射破解或脆弱补丁试图强行突破以下已被实锤的操作系统物理铁幕：

1. **离线后台 Web Push (`PushManager`) 全平台不可用**：四大平台的系统 WebView 均未向第三方宿主开放 W3C `PushManager` / Service Worker 离线唤醒与厂商系统级推送通道（WNS / APNs / FCM）的绑定能力。仅允许网页存活期间将前台 Web Notification 桥接为系统原生通知，严禁承诺网页关闭后的后台离线 Web Push。
2. **iOS / iPadOS 本机无法单步暂停调试 JS**：iOS `WKWebView` 的 JavaScriptCore 远程调试协议未对本机宿主进程开放 Loopback 连接能力。iOS 端内建 DevTools 严格定位于不阻塞线程的 DOM、Console、Network 与 Storage 审查；真正的断点挂起与单步执行必须连接 macOS Safari Web Inspector。
3. **移动端桌面无角标真 PWA 图标的物理限制**：
   - **Android**：系统级无角标真 WebAPK 生成服务（`BIND_WEBAPK_SERVICE`）受系统签名白名单保护，第三方浏览器通过 `ShortcutManager` 创建的桌面图标必然附带 `Wedged` 小角标。
   - **iOS**：不存在任何公开 API 可静默写入无角标主屏图标；明确废弃繁琐且易失效的 `.mobileconfig` WebClip 描述文件假安装引导，统一收口为「内置无框独立应用工作台 + 自动/半自动 `Shortcuts` / `App Intents` 添加到主屏幕」。
4. **Android `shouldInterceptRequest` 永久丢失 POST/PUT 请求体**：Chromium `AwContentsIoThreadClient` 跨 JNI 构造 `WebResourceRequest` 时故意剥离了请求 Body `InputStream`。**严禁在 `shouldInterceptRequest` 中拦截或重发任何 `method != "GET"` 的请求**——非 `GET` 请求必须一律返回 `null` 直通 Chromium 原生 C++ 网络栈。

---

## 4. 发行双轨制与 `[STORE-GATE]` 总清单

`Wedged` 以 **`DIRECT_DIST`**（官网 / GitHub Release 独立发行：公证 DMG、侧载/自签 IPA、独立 APK、Windows 安装包）作为 **100% 满血默认主线**，同时强制通过编译期特性开关维护干净的 **`STORE_COMPLIANT`** 商店合规构建：

- **零私有符号残留铁律**：在 `STORE_COMPLIANT` 构建中，所有 `[STORE-GATE]` 代码必须在编译与链接阶段彻底剔除（严禁仅用运行时 `if` 隐藏），确保二进制静态扫描（如 App Store `otool` / `nm` 私有选择器扫描）零违规命中。
- **过度工程化废案清理**：iOS 本地生成 `.mobileconfig` WebClip 描述文件的假安装链路在 `DIRECT_DIST` 与 `STORE_COMPLIANT` 双轨中均永久废弃，统一由快捷指令（`Shortcuts` / `App Intents`）主屏方案替代。

| 门控标识与平台 | `DIRECT_DIST` 满血能力 | 官方商店审核拦路虎 | `STORE_COMPLIANT` 强制降级方案 |
| :--- | :--- | :--- | :--- |
| **`[STORE-GATE: IOS-SPI]`** (iOS) | 调用 `WKWebView` / 滚动 / 全屏 / 审查相关私有 SPI | App Store 条款 **2.5.1**（静态扫描命中 `_WK*` 私有符号直接拒审） | 彻底剥离所有下划线私有选择器，100% 仅绑定公开 `WKWebView` 与 `UIScrollView` API |
| **`[STORE-GATE: IOS-EXT]`** (iOS) | 支持直接下载/导入任意外部 `.crx` 扩展与脚本源 | App Store 条款 **2.5.2 & 4.7**（严禁下载未受控外部可执行代码或内建插件商店） | 移除外部扩展商店抓取器，仅保留符合平台规范的本地声明式规则或白名单能力 |
| **`[STORE-GATE: MAC-INSPECTOR]`** (macOS) | 直接挂载 `_WKInspector` 唤起独立/内嵌原生 WebKit 审查器 | Mac App Store 条款 **2.5.1**（WebKit 私有 SPI 禁用） | 剔除 `_WKInspector` 调用，回退至公开 `webView.isInspectable = true` + 注入式审查面板 |
| **`[STORE-GATE: MAC-SANDBOX]`** (macOS) | 默认无沙盒 `file://` 直开及直接在 `~/Applications` 生成独立 PWA `.app` 包 | Mac App Store 强制 **App Sandbox** 沙盒隔离限制 | 按系统授予的文件权限直开本地文件；PWA 经 `NSOpenPanel` 显式授权导出或退化为应用内无框独立窗口 |
| **`[STORE-GATE: ANDROID-PLAY]`** (Android) | 一键抓取第三方扩展商店 `.crx` 及宽泛本地存储访问 | Google Play 设备与网络滥用政策 / 外部动态代码市场限制 | 移除内建第三方商店直连下载，要求用户通过系统 SAF 文件选择器显式导入本地扩展包 |
| **`[STORE-GATE: WIN-STORE]`** (Windows) | 独立后台自更新器与无限制桌面外壳集成 | Microsoft Store 禁止 MSIX 包内置绕过商店的自更新逻辑 | `STORE_COMPLIANT` MSIX 构建彻底裁撤内置自更新模块，全权交由商店托管更新 |
