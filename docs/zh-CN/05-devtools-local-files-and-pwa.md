> **语言**: [English](../05-devtools-local-files-and-pwa.md) | 简体中文 · [文档总览](./00-index.md)

# 05 · 内嵌开发者工具、本地多文件项目加载与 PWA 规范

## 1. 四端内嵌分屏开发者工具（Embedded Split-Pane DevTools）

**Wedged** 在四端均提供宿主内嵌分屏 DevTools（宽屏右/下停靠分屏，窄屏可拖拽半屏/全屏抽屉）：

| 目标平台 | 通信协议与传输层 | 前端面板来源 | 真单步 JS 断点 | `[STORE-GATE]` 商店隔离点 |
| :--- | :--- | :--- | :--- | :--- |
| **Windows 11 26H2+** | 本机回环 CDP (`127.0.0.1:<随机端口>`) | WebView2 Runtime 内置零体积面板 | **支持 (100% 原生)** | 完全合规 |
| **macOS 27+** | 私有 `_WKInspector` / Chobitsu 降级 | 原生 Safari Web Inspector / `devtools-frontend` | **支持 (`DIRECT_DIST`)** / 否 (`MAS`) | **`[STORE-GATE]`**: MAS 版彻底剔除 `_WKInspector` |
| **Android 17+** | 同进程 `LocalSocket` 自连抽象套接字 CDP | 按 `@<hash>` 离线持久化的 `devtools-frontend` | **支持 (100% 原生 V8)** | 完全合规（动态开关门控） |
| **iOS / iPadOS 27+** | `WKUserScript` + `WKScriptMessageHandler` 原生 IPC | 内置 `devtools-frontend` + Chobitsu | **不支持**（引导连 Mac Safari） | **`[STORE-GATE]`**: 严禁触碰私有 `_WKInspector` |

### 1.1 Windows (`Edge WebView2`) — 本机回环 CDP 双实例分屏
- **Hard Redline**：**严禁**对 `OpenDevToolsWindow()` 弹出的独立窗口调用 Win32 `SetParent` 强行嵌入宿主——跨进程 Chromium Aura 窗口嵌套必引发焦点死锁、DPI 撕裂与 IME 输入法崩溃！
- **标准实现**：初始化环境时必须通过代码 API `CoreWebView2EnvironmentOptions.AdditionalBrowserArguments` 显式传入 `--remote-debugging-port=0`（不可依赖环境变量）。启动后读取 `UserDataFolder\DevToolsActivePort` 获取随机回环端口，在分屏的第二个 `WebView2` 中零体积直连 Runtime 自带的 `http://127.0.0.1:<port>/devtools/inspector.html?ws=127.0.0.1:<port>/devtools/page/<targetId>`。**严禁**附加 `--remote-allow-origins=*`。

### 1.2 macOS 27+ (`WKWebView`) — `[STORE-GATE]` 双轨编译方案
- **`[STORE-GATE]` `DIRECT_DIST` 满血轨道**：在 `#if DIRECT_DIST` 下启用 `WKPreferences` KVC `"developerExtrasEnabled"`，并用 `responds(to:)` 防御包裹调用私有 `_WKInspector` (`attach` / `show`)，零体积原生内嵌纯正 Safari Web Inspector（实锤 100% 通过 Apple Developer ID 公证）。
- **`[STORE-GATE]` `STORE_COMPLIANT` (MAS) 合规轨道**：编译期**彻底剔除**所有 `_WKInspector` 与私有 KVC 字符串防静态扫描拒审；仅开启公开 `webView.isInspectable = true` 并复用与 iOS 相同的增强版 Chobitsu 内嵌面板。

### 1.3 Android 17+ (`System WebView`) — 同进程自连原生 CDP 王牌方案
- **调研实锤**：AOSP SELinux (`allow domain self:unix_stream_socket connectto`) 与 Chromium `CanUserConnectToDevTools` (`peer_uid == getuid()`) **100% 放行宿主进程用 `LocalSocket` 直连自身抽象套接字 `webview_devtools_remote_<pid>`**，无需 Root 与 ADB 即可获得 **100% 真·原生 Chrome DevTools（含真 V8 JS 断点与性能火焰图）**！
- **三大工程与安全铁律**：
  1. **动态生命周期门控**：平时必须保持 `WebView.setWebContentsDebuggingEnabled(false)`；**仅在展开 DevTools 抽屉期间动态置 `true`，收起立即置回 `false`**，严防 USB `adb` 常驻暴露。
  2. **强制 `Host: localhost` 握手校验**：Kotlin 转发桥构造 CDP `/json` 与 WebSocket `Upgrade` 握手时**必须固定写 `Host: localhost`**，否则 Chromium 校验会直接返回 `HTTP 500` 拒绝连接。
  3. **哈希匹配离线前端**：读取 `/json/version` 中当前 WebView 的 `@<git-hash>`，按需拉取并由 `WebViewAssetLoader` 离线持久化匹配的 `devtools-frontend`。

### 1.4 iOS 27+ (`WKWebView`) — 原生 IPC 增强版 Chobitsu + `devtools-frontend`
- **标准架构**：通过 `WKUserScript(..., forMainFrameOnly: false)` 与 `WKScriptMessageHandler` 原生 IPC 桥接被调试页与分屏面板（**100% 无视网页 CSP 封锁并穿透跨域 `<iframe>`**），结合 `PerformanceObserver('resource')` 补齐资源瀑布流，同时开启 `isInspectable = true`。
- **物理边界与 `[STORE-GATE]`**：受限于单线程共享运行环境，明确标注不支持本机 `Debugger.pause` 真单步断点（Sources 面板引导连 Mac Safari）。**`[STORE-GATE]`**：严禁在 `STORE_COMPLIANT` 版调用 iOS 私有 `_WKInspector` SPI。

---

## 2. 免 CORS 本地多文件 HTML 项目加载标准

- **核心红线**：**全面弃用裸 `file://` 加载本地网页项目**（`Origin: null` 必毁 ES Modules `<script type="module">`、`fetch()` 与 Worker）。
- **目录授权优先交互**：四端主推**“授权本地项目文件夹”**；单文件打开检测到相对路径子资源缺失时，顶部立即弹条引导**一键授权父目录**无缝重载。

| 目标平台 | 安全上下文域 (`isSecureContext === true`) | 零 CORS 底层挂载机制 |
| :--- | :--- | :--- |
| **Windows** | `https://<folder-hash>.local.wedged.invalid/` | `CoreWebView2.SetVirtualHostNameToFolderMapping` |
| **Android** | `https://<folder-hash>.local.androidplatform.net/` | SAF `ACTION_OPEN_DOCUMENT_TREE` + 自定义 `WebViewAssetLoader.PathHandler` |
| **macOS & iOS** | `http://127.0.0.1:<随机端口>/<token>/` | Security-Scoped Bookmark + 系统 `Network.framework` (`NWListener` 绑定 `127.0.0.1:0`) |

- **关键平台实现与性能红线**：
  - **按目录隔离 Origin**：每个打开的项目目录均映射至独立哈希子域名（Win/Android）或独立随机端口（macOS/iOS），天然隔离各项目的 `localStorage` 与 `IndexedDB`。
  - **Android SAF $O(1)$ 直读性能红线**：**严禁**在 `PathHandler` 中使用 `DocumentFile.findFile()` 逐级查询（跨进程 Binder IPC 在多模块项目下必卡死）！必须用 `DocumentsContract.buildDocumentUriUsingTree` **$O(1)$ 直读**或预建内存哈希索引，强制修正 `.mjs/.js` (`text/javascript`) 与 `.wasm` (`application/wasm`) MIME Type，并解析 `Range` 头支持 `206 Partial Content` 音视频拖动。
  - **Apple 回环监听准则**：W3C 规范原生认证 `127.0.0.1` 为安全上下文，且彻底规避 `WKURLSchemeHandler` 丢弃 `POST` Body 与 `206 Range` 流媒体失效顽疾；URL 附带随机路径 Token 防本机盲扫，iOS 退后台时优雅挂起 `NWListener` 并在回前台时无感恢复。

---

## 3. 四端 PWA 安装标准与通知边界

所有已安装 Web App 统一归属 **`app.doubao.wedged.pwa.<id>`** 命名空间，由 Rust 核心统一解析清单与合成图标：

- **Windows**：生成多尺寸 `.ico` 与桌面/开始菜单 `.lnk`，通过已注册的 App Execution Alias（`wedged.exe --pwa=<id>`）拉起**100% 无边框宿主窗口**（与主浏览器共享零常驻顶栏 + 顶边浮出控制条规范）；显式绑定窗口级 `AppUserModelID` (`app.doubao.wedged.pwa.<id>`) 与 `PKEY_AppUserModel_RelaunchCommand`，实现独立任务栏身份、分组与右键固定。
- **容器虚拟化穿透红线**：在打包/沙盒运行态（Windows MSIX VFS、macOS App Sandbox、Android Scoped Storage）下，向常规用户数据目录写入可能被静默重定向到容器私有缓存，导致外部系统壳（Explorer / 开始菜单）读不到图标（图标空白）或找不到快捷方式。所有交由系统壳消费的外部产物（`.ico`、`.lnk`、`.app` 启动器）**必须落盘到容器外可直读的真实物理路径**，并在进程外模拟双击直启实测。
- **无边框一视同仁铁律**：桌面端独立 PWA 窗口必须与主浏览器一致保持顶边直抵零常驻标题栏，绝不退回常驻顶部黑条。
- **macOS**：`DIRECT_DIST` 下自动在 `~/Applications/<Name>.app` 生成极薄 Launcher Bundle（`app.doubao.wedged.pwa.<id>`）并调 `/usr/bin/codesign --force --deep -s -` 本地 ad-hoc 签名驻留 Dock。**`[STORE-GATE]`**：`STORE_COMPLIANT` 沙盒版**严禁**静默写 `~/Applications` 与调 `codesign`，降级为用户手动导出或应用内启动台。
- **Android**：`ShortcutManagerCompat.requestPinShortcut` + 独立 `PwaStandaloneActivity`（`FLAG_ACTIVITY_NEW_DOCUMENT | FLAG_ACTIVITY_MULTIPLE_TASKS` 独立最近任务卡片）；坦诚接受无 Google Play 特权真 WebAPK 带来的桌面图标宿主角标客观限制。
- **iOS**：默认提供应用内独立无栏 Web App 工作台 + 基于 `App Intents` / Shortcuts 引导一键添加主屏幕直达跳板。**`[STORE-GATE: IOS-WEBCLIP]`**：本地 HTTP `.mobileconfig` WebClip 描述文件生成器（需跳转系统设置多次验证密码）在 `STORE_COMPLIANT` 构建中必须编译剔除，仅允许在 `DIRECT_DIST` 下作为可选实验性路径。
- **通知统一准则**：四端均将运行期前台/驻留态 `window.Notification` 桥接至各自系统原生通知中心；明确不提供依赖私有云推送网关的离线后台 `PushManager`。
