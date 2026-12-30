> **语言**: [English](../00-index.md) | 简体中文

# Wedged Browser — 架构与交互最高宪章

## 1. 设计哲学：跳出私有魔改 Chromium 陷阱

**Wedged Browser**（应用内与系统级展示名称严格统一为 **`Wedged`**，全平台统一包名 **`app.doubao.wedged`**）旨在打造极致轻量、瞬时响应且具备纯粹第一方原生体感的跨平台浏览器。

本项目的顶层设计直接吸取了 **Phi Browser** 的反面架构教训——后者自行维护私有魔改 Chromium 分支并将 macOS 视觉交互硬套至全平台，最终导致安装包臃肿、安全补丁滞后、内存居高不下且跨端体验严重割裂。

`Wedged` 确立三大不可动摇的立身纲领：
1. **0 内置浏览器引擎**：100% 采用操作系统自带 WebView（`Edge WebView2`、`Apple WKWebView`、`Android System WebView`），实现极小分发体积、毫秒级冷启动与系统级内核安全更新。
2. **无头无副作用 Rust 核心（~65%）**：纯函数状态机、本地优先且原生预留实时同步的数据底座、扩展/过滤规则引擎与中性语义 UI Schema，零平台 UI 耦合。
3. **四端第一方当代原生薄壳（~35%）**：坚持 120Hz 连续跟手物理弹簧动效、各系统最新一代第一方材质合成，以及精细压榨内存的原生 WebView 保活容器池。

---

## 2. 零历史包袱技术基线速查表

代码库严禁出现任何旧版 OS 兼容分支、运行时反射回退或遗产 API 写法。

| 层级 / 平台 | 最低系统基线 | 强制当代技术栈 | 严禁触碰的遗产红线 |
| :--- | :--- | :--- | :--- |
| **共享核心** | Rust Edition 2024（最新稳定工具链） | `Crux` 式无副作用状态机、`facet`（零反射字节流模型生成）、`UniFFI`、`SQLite (WAL + FTS5)`、`adblock-rust` | 状态机内混入平台 I/O 副作用、像素布局/动画 UI DSL、FFI 介入 120Hz 帧循环 |
| **Windows** | Windows 11 26H2+ | WinUI 3（最新 WinAppSDK、Fluent Design）、C# / .NET 11（`net11.0-windows...`, `PublishAot=true`）、`{x:Bind}`、Source Generators、`[LibraryImport]`、`Microsoft.UI.Composition` (`InteractionTracker`) | 运行时反射、旧 `{Binding}`、`[DllImport]`、WPF/WinForms、带子 HWND 的旧式 WebView 宿主 |
| **macOS & iOS** | macOS 27+ / iOS & iPadOS 27+ | Swift 6+（Strict Concurrency、`@Observable`）、SwiftUI（原生 Liquid Glass `.glassEffect()`）、AppKit `NSView` / UIKit `UIView` WebView 保活容器池 | `ObservableObject`、`@Published`、Combine UI 绑定、已废弃无效的 `WKProcessPool` |
| **Android** | Android 17+ (API 37+) | Kotlin 2.3+ (K2)、Jetpack Compose、Material 3 Expressive（`MotionScheme.expressive()`）、最新 `androidx.webkit`（`JavaScriptExecutionWorld`、`ProfileStore`、`WebViewAssetLoader`） | XML View 布局、`Fragment`、非预测性旧返回拦截器、同进程常驻超过 3 个热 `WebView` 实例 |

---

## 3. 宪章体系导览

后续负责任意模块开发的 Coding Agent 动工前，必须完整精读对应领域的宪章分册：

```mermaid
flowchart LR
    IDX["00: 宪章总纲与索引"] --> D01["01: 产品标识与能力边界"]
    IDX --> D02["02: 核心架构与同步底座"]
    IDX --> D03["03: 响应式交互与120Hz动效"]
    IDX --> D04["04: 扩展体系与内容拦截"]
    IDX --> D05["05: DevTools、本地文件与PWA"]
    IDX --> D06["06: 打包、图标与真机验收"]
    IDX --> D07["07: 交互与视觉设计"]
```

| 宪章分册 | 核心管辖域与强制约束 |
| :--- | :--- |
| **[01 — 产品标识、平台基线与真实能力边界](./01-vision-and-platform-boundaries.md)** | 命名铁律（`Wedged` / `app.doubao.wedged`）、四端基线、能力天花板矩阵、四大系统级不可逾越铁幕、`DIRECT_DIST` 与 `STORE_COMPLIANT` 双轨发行 `[STORE-GATE]` 总清单。 |
| **[02 — 跨平台核心架构、实时同步预留与内存生命周期](./02-architecture-and-sync-core.md)** | Rust/薄壳职责切分、`facet` + `UniFFI` 桥接、语义 Schema 黄金区与禁区、Day-1 UUIDv7/ULID + HLC + CRDT/OpLog 端到端加密同步预留、WebView 三级内存压榨与启动交接/限时秒关红线。 |
| **[03 — 响应式交互体系与 120Hz 跟手物理动效标准](./03-responsive-ux-and-motion.md)** | 全平台宽窄统一范式（窄屏对标 iOS Safari 紧凑三段结构）、核心统一语义菜单主干与受控平台尾槽、单一四态变形地址栏、120Hz 手势弹簧状态机与安全区避让。 |
| **[04 — 扩展兼容架构与高性能内容拦截](./04-extensions-and-content-blocking.md)** | 跨端 CRX/MV3 解包适配、原生扩展控制器与隔离世界 Polyfill 边界、`adblock-rust` 网络/元素隐藏管线及 `WKContentRuleList` 编译策略。 |
| **[05 — 本机开发者工具、本地文件直开与 PWA 容器](./05-devtools-local-files-and-pwa.md)** | 四端本机网页调试架构、一等公民本地文件直觉直开（打开方式 / 系统分享 / `file://`）与可选开发者项目挂载、无框独立 PWA 容器及 iOS 快捷指令主屏方案。 |
| **[06 — 打包规范、图标光学缩放与真实世界黄金验收](./06-packaging-assets-and-verification.md)** | 跨平台图标分轨光学填充、真实世界黄金验收矩阵、动效录屏逐帧核验、真人入口复现红线、独立空上下文 QA 分权制、[《飞行员起飞前检查单》](./verification/preflight-checklist.md)与轻薄本地一键门禁。 |
| **[07 — 交互与视觉设计标准](./07-interaction-and-visual-design.md)** | 外壳设计定稿：单组件真同构（反宽窄/顶底分叉）、短地址与恒定字号截断铁律、横向 ↔ 竖向工具栏、空间切换栏、手势含义、菜单主干、四端外观，以及[可交互原型](../design/one-panel-prototype.html)。 |

---

## 4. 面向 Coding Agent 的全局工程纪律

1. **零旧平台兼容包袱**：无条件信任目标 OS 最低基线。严禁编写面向旧版系统的 `#available` 降级分支、`SDK_INT < 37` 判断或破坏 Native AOT 的反射兜底代码。
2. **`[STORE-GATE]` 双轨发行编译期硬隔离**：
   - **`DIRECT_DIST`（默认主线构建）**：面向官网 / GitHub Release 独立分发（公证 DMG、侧载/自签 IPA、独立 APK、Windows 安装包），开启 100% 满血能力。
   - **`STORE_COMPLIANT`（商店合规构建）**：面向官方应用商店（App Store、Mac App Store、Google Play、Microsoft Store）。凡宪章中标注 **`[STORE-GATE]`** 的私有 API、沙盒外写出或外部扩展获取能力，必须在代码层通过编译特性开关（`cfg(feature = "direct-dist")`、`#if DIRECT_DIST`、Gradle `directDist` / `storeCompliant` 变体）干净隔离，确保商店包在链接期彻底剥离敏感符号。
3. **性能与物理体感高于抽象洁癖**：跨平台共享严格止步于确定性业务状态与语义结构；绝不允许为了复用 UI 代码而牺牲 120Hz 触控/触控板跟手率、原生滚动耦合度或第一方材质合成质量。
4. **敬畏底层实锤事实（Verified Truths）**：严禁臆造系统 WebView 不存在的 API（如臆想 WebView2 有原生 `SaveState`、`WKProcessPool` 仍能合并进程、Android `shouldInterceptRequest` 能读 POST Body 或 WebView 能跑离线 Web Push），一切实现以 `01`～`07` 的调研实锤结论为准绳。
5. **用户视角优先原则（反过度工程化）**：面向用户的入口功能必须先确立最直觉的用户主流程，严禁因底层沙盒或 CORS 顾虑预先过度工程化（如强套虚拟目录服务器或繁琐描述文件安装器）而扭曲核心直觉体验。
6. **统一信息架构主干契约**：功能菜单主干（如「更多菜单」）由 Rust 核心统一语义定义，保证四端信息架构主干一致，各端仅允许追加受控的平台专属尾槽。
7. **第一方当代原生视觉契约**：各端在统一结构下必须严格遵循本平台第一方设计指南（Windows **Fluent Design**、Android **Material 3 Expressive**、Apple **Liquid Glass**），严禁自造粗糙非原生 UI。
8. **真实世界黄金验收矩阵**：严禁以离线静态页、单一姿态或玩具扩展替代真实世界验收；合入前必须通过真公网复杂站（如 `bing.com`、`github.com`）、移动端竖屏/横屏/键盘态/菜单真机截图视觉走查（Visual QA），以及以真实 **Dark Reader** 作为跨端扩展引擎的强制黄金试金石（详见 [06](./06-packaging-assets-and-verification.md)）。
9. **单一组件真同构（反宽窄/顶底分叉复制铁律）**：宽屏/窄屏（停靠/升起）、顶部/底部地址栏之间只允许变换几何锚点与布局方向，严禁复制渲染结构、边缘渐隐、滚动隐藏/缩小状态机或菜单逻辑；任何“一侧正常、另一侧异常”直接定性为**架构违规**并打回合并。
10. **正负清单派发制（Do & Kill List）**：每次迭代任务必须同时立清必须达成的用户态标准（Do List）与必须物理清除的旧残留黑名单（Kill List，如已取缔的本地项目授权菜单项/横幅、字符假图标、死按钮及 `[STORE-GATE]` 越界符号），残留一处即判定未完工。
11. **实现与验收强制分权（独立空上下文 QA 制）**：实现代理（Builder）无权自签验收通过；每端合入前必须由零开发上下文的独立 QA 代理（如「公公」角色）仅凭宪章与最终安装包按[《飞行员起飞前检查单》](./verification/preflight-checklist.md)执行对抗式盲测，善用录屏逐帧揪出截图看不出的动效与交互缺陷。
12. **主代理对抗式盘问闸门**：主代理收到完工汇报严禁直接合入报喜，必先对抗式盘问未测盲区、旧物物理清扫（Kill List 零残留）与端到端真机真链路证据。
