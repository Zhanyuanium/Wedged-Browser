> **语言**: [English](../04-extensions-and-content-blocking.md) | 简体中文 · [文档总览](./00-index.md)

# 04 · 原生内容过滤与四端 CRX 浏览器扩展架构

## 1. 双轨解耦哲学：底层流量阻断与功能扩展彻底分离

在系统 WebView（尤其是移动端）内运行重型网络拦截扩展（如完整版 uBlock Origin）会引发灾难性的跨进程 IPC 序列化阻塞与内存溢出。**Wedged** 将“高频底层流量阻断”与“功能/交互型 CRX 扩展”彻底解耦：

- **一等公民原生过滤引擎 (`adblock-rust`)**：直接内置于 Rust 核心（由 `Crux` 状态机统管规则生命周期与站点白名单），零 JS 运行时开销。EasyList / uBO 语法规则在 Rust 层单次编译为序列化二进制快照（`Engine::serialize`），四端零成本共享。
- **四端零拷贝原生执行路径**：
  - **Windows (`WebView2`)**：`WebResourceRequested` 原生网络上下文拦截 + `AddScriptToExecuteOnDocumentCreatedAsync` 注入预编译 Cosmetic CSS 与 Scriptlets。
  - **macOS & iOS (`WKWebView`)**：由 Rust 核心将规则集转译为 WebKit 原生 `WKContentRuleList` 字节码（编译进 WebKit C++ 状态机，零单请求跨进程往返），配合 `WKUserScript` 执行元素隐藏。
  - **Android (`System WebView`)**：`shouldInterceptRequest` **仅在命中阻断规则时**极速返回空 `WebResourceResponse`；放行请求一律返回 `null` 直通 Chromium 原生 C++ 网络栈，配合 Isolated World 注入样式过滤。

---

## 2. Rust 统一 CRX3 解包与 Manifest 预清洗管线

所有 `.crx` / `.zip` 扩展包在交付各端宿主前，均由 Rust 核心统一执行确定性预处理：

1. **CRX3 安全解包与 ID 推导**：校验并剥离 `Cr24` 魔数头与 Protobuf 签名块，按公钥 SHA-256 前 16 字节（base16 `a`–`p`）推导标准 32 位 `ExtensionId`，并内置严格 Zip-Slip 路径穿越防御。
2. **多平台靶向转换矩阵**：

| 目标平台配置 | Manifest 清洗改写规则 | 合成与注入产物 |
| :--- | :--- | :--- |
| **`WinWebView2`** | 保留 MV2/MV3 结构；确保后台与弹窗入口可挂载 | 向 Background 与所有 Popup HTML 顶部注入多标签路由 **Prelude Shim** 与内部探针 |
| **`AppleWKExt`** | 强制改写 MV2 `persistent: false`、`incognito: "spanning"`；剔除 `chrome://`；补齐 `'wasm-unsafe-eval'` | 将依赖 `"offscreen"` 的 MV3 `service_worker` 自动转写为非持久化 Event Page `_wv_bg.html` + 隐藏 `<iframe>` Polyfill |
| **`AndroidIsolated`** | 提取 `content_scripts`、权限声明、`default_popup` 及油猴元数据头 | 生成单实例复用后台宿主模块封装与 `*.ext.wedged.local` 虚拟域资源清单 |

---

## 3. 四端扩展运行时能力矩阵

| 目标平台 | 运行时基座 | 兼容性目标 | 明确不承诺的硬边界 (Explicit Non-Goals) |
| :--- | :--- | :--- | :--- |
| **Windows 11 26H2+** | `Edge WebView2` 原生扩展引擎 + 多标签路由 Prelude Shim | **~85% – 90%** | 浏览器外壳主题皮肤、`chrome.debugger` |
| **macOS 27+ & iOS 27+** | 原生 `WKWebExtensionController` + Manifest/Offscreen 清洗补偿 | **~75% – 85%** | WebKit 未实现的底层 Chrome API (`debugger`、裸套接字等) |
| **Android 17+ (API 37+)** | 自研 `androidx.webkit` `JavaScriptExecutionWorld` 隔离运行时 | **油猴脚本 95%+ · Dark Reader 90%+ · Ruffle (`GET`)** | 强校验 `chrome-extension://` Origin 的加密钱包、完整版 uBO |

---

## 4. 四端架构标准、调研实锤与不可逾越红线

### 4.1 Windows (`Edge WebView2`) — 原生引擎 + 多标签路由 Prelude Shim

- **基建标准**：显式启用 `CoreWebView2EnvironmentOptions.AreBrowserExtensionsEnabled = true`，通过 `CoreWebView2Profile.AddBrowserExtensionAsync` 将清洗后的目录注册至持久化扩展仓。
- **调研实锤坑点（多标签失明与 Popup 抢焦点陷阱）**：
  - `WebView2` 原生无多标签浏览器外壳概念——每个标签页是独立的 `CoreWebView2` 实例，`chrome.tabs.query` 无法感知多标签窗口拓扑。
  - 点击扩展打开独立 Popup `WebView2` 时会抢占 Win32 焦点，导致 `chrome.tabs.query({ active: true, currentWindow: true })` **将 Popup 自身误判为当前激活网页 Tab**！
- **标准解法与铁律红线**：
  - 借助内置探针与 Background/Popup 顶部的 **Prelude Shim**，在 C# 宿主维护 `NativeTabId <-> CoreWebView2 <-> 真实 Chromium tabId` 实时双向映射表。
  - Shim **仅覆写**壳层路由 API（`chrome.tabs.{query, create, update, remove}`、`chrome.windows`、`chrome.action`），并在查询结果中**强制过滤掉所有 Popup 自身的 `tabId`**。
  - **Hard Redline**：一旦路由解析出真实 Chromium `tabId`，数据面通信——特别是 `chrome.tabs.sendMessage`、`chrome.tabs.connect` 与 `chrome.scripting.executeScript`——**必须 100% 走 Chromium 原生 C++ IPC 零模拟直通**，严禁经由 C# 宿主二次序列化中转！

### 4.2 macOS 27+ & iOS 27+ (`WKWebExtensionController`) — 宿主级原生桥接与五大必填修复

- **基建标准**：宿主窗口与标签对象基于 Swift 6 严格并发模型原生实现 `WKWebExtensionWindow`、`WKWebExtensionTab` 与 `WKWebExtensionControllerDelegate`（macOS 与 iOS 共享适配层）。
- **五大必填实战修复（Verified Truths）**：
  1. **Manifest 强制预清洗**：WebKit 遇到非法字段直接拒载。必须强制将 MV2 `background.persistent: true` 改为 `false`、`incognito: "split"` 改为 `"spanning"`，并剔除所有非法 `chrome://` / `edge://` match patterns。
  2. **MV3 `chrome.offscreen` 缺失补偿**：WebKit 缺失 `chrome.offscreen`。自动将依赖 `offscreen` 的 MV3 `service_worker` 转写为非持久化 Event Page (`_wv_bg.html`) + 隐藏 `<iframe>` Polyfill。
  3. **安装后强制引导 `<all_urls>` 一键授权**：WebKit 默认按站点封锁扩展权限。安装完成后必须立即提供醒目的 **`<all_urls>` 站点权限一键授权引导**——否则 Dark Reader 跨域 `fetch` CSS 与 DNR `modifyHeaders` 会**无报错静默失效**！
  4. **WASM 执行保障（如 Ruffle）**：清洗 CSP 时保障 `'wasm-unsafe-eval'`，并提供 `ArrayBuffer` 实例化 fallback 规避自定义协议下 `instantiateStreaming` MIME 校验失败。
  5. **Popup 焦点保持**：对接 `presentPopup`（macOS/iPadOS Popover，iPhone Sheet）时保持激活态 `WKWebExtensionTab` 引用不断裂。
- **`[STORE-GATE]` 商店合规隔离**：
  - `WKWebExtensionController` 本身符合 App Store / MAS 审核规范。
  - `STORE_COMPLIANT` 构建**严禁**内置绕过用户确认的远程热更新脚本源或违规第三方盗版扩展市场直连入口，必须保留用户主动导入/网页触发 + 系统原生权限弹窗。
  - `DIRECT_DIST` 构建可提供无缝 Chrome Web Store (CWS) 一键拉取 CRX3、静默预清洗并直装的满血工作流。

### 4.3 Android 17+ (`System WebView`) — 自研 Isolated World 扩展运行时

- **调研实锤**：Chromium `//android_webview` 编译期硬编码 `enable_extensions = false`（0% 原生扩展支持）。
- **最新 `androidx.webkit` 基建标准**：
  - **真作用域隔离**：全面基于 **`JavaScriptExecutionWorld`（真 V8 Isolated World）** 注入 Content Scripts，与网页共享 DOM 但 JS 全局变量 100% 物理隔离。
  - **单实例复用后台宿主**：通过 `addWebMessageListener` 桥接至进程内**唯一 1 个隐藏极简 Background WebView** 按模块作用域复用托管后台脚本（严禁一扩展一 WebView）。
  - **虚拟安全域与 Cookie 对齐**：使用 `WebViewAssetLoader` 挂载 `https://<ext-id>.ext.wedged.local/` 承载静态资源与 Popup，并开启 `setCookiesIncludedInShouldInterceptRequest(true)`。
- **能力承诺**：
  - **Userscripts（油猴 95%+）**：完整 `GM_*` API、宿主 `OkHttp` 驱动跨域 `GM_xmlhttpRequest`、支持 `@inject-into` 精准投放。
  - **Dark Reader（90%+）**：完整支持动态主题分析引擎、跨域样式拉取与原版 Popup 调控面板。
  - **常规 `GET` 网页下的 Ruffle**：按需由 `OkHttp` 代取主文档响应，剥离 HTTP `Content-Security-Policy` 头并清洗 `<meta>` CSP 以放行 WASM。
- **不可逾越红线与诚实边界（Hard Redlines）**：
  - **严禁拦截 `method != "GET"` 的任何请求**：`shouldInterceptRequest` 无 POST Request Body，拦截非 `GET` 必导致表单、登录与上传数据静默丢失！
  - **严禁在 `OkHttp` 中开启 `followRedirects(true)`**：吞掉 `301/302` 会导致 WebView 顶层地址与安全 `Origin` 错乱；必须将 `3xx` 原样交还 WebView。
  - **严禁全流量接管子资源走 JNI 拷贝**：除 `adblock-rust` 阻断、`*.ext.wedged.local` 资源及显式需剥离 CSP 的主文档 `GET` 请求外，其余请求必须返回 `null` 直通原生网络栈。
  - **诚实边界**：坦诚声明不支持强校验 `chrome-extension://` 协议 Origin 的加密钱包扩展（如 MetaMask）与完整版 uBlock Origin。
