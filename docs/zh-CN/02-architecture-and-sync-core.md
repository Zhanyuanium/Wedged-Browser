> **语言**: [English](../02-architecture-and-sync-core.md) | 简体中文 · [文档总览](./00-index.md)

# 02 — 跨平台核心架构、实时同步预留与内存生命周期

## 1. 无头 Rust 核心（~65%）+ 原生薄壳（~35%）分层契约

`Wedged` 严格执行 `Crux` 式**无平台副作用纯核心（Side-Effect-Free Core）**架构。Rust 核心独占所有确定性状态演进、本地存储与全文检索、CRX 解包转换、内容拦截引擎及中性语义 UI 投影；绝对不直接操作平台 UI 控件或触发未受控的 OS 级副作用。

```mermaid
flowchart TD
    Shell["四端原生薄壳 (~35%: WinUI 3 / SwiftUI+AppKit+UIKit / Compose)"]
    Pool["原生 WebView 容器池与 120Hz 物理弹簧合成器 (帧循环零 FFI)"]
    Bridge["零反射 FFI 桥接层: facet 字节流模型 + UniFFI ([LibraryImport] / Swift 6 / K2)"]
    Core["无头 Rust 核心 (~65%: Crux 式纯函数状态机)"]
    Store["本地优先底座: SQLite (WAL + FTS5) + OpLog/CRDT + adblock-rust + CRX 转换器"]

    Shell <-->|"120Hz 原生线程直连"| Pool
    Shell -->|"离散 CommitEvent / 平台能力回执"| Bridge
    Bridge -->|"ViewModel 投影与副作用指令"| Shell
    Bridge <--> Core
    Core <--> Store
```

### FFI 与序列化硬性标准
- **高频数据面（`facet`）**：视图模型快照、同构标签树与地址栏联想流一律通过 `facet` 生成确定性紧凑字节流跨越边界，彻底杜绝运行时反射开销。
- **控制与能力面（`UniFFI`）**：生命周期指令与强类型回调采用 `UniFFI` 导出。Windows 端强制使用 `uniffi-bindgen-cs` 生成基于 `.NET 11 [LibraryImport]` 的源代码级互操作桩，确保 Native AOT（`PublishAot=true`）零反射干净链接。

---

## 2. 中性语义 UI Schema：黄金抽象区 vs 绝对禁区

为实现 ~65% 核心逻辑复用且绝不退化为迟钝的跨平台自绘 UI 框架，必须死守以下边界：

| 黄金抽象区（必须在 Rust 核心同构统一） | 绝对禁区（触碰即违规的硬红线） |
| :--- | :--- |
| **同构工作区与标签树**：唯一权威的 `Space -> Pinned 网格 -> 层级标签树` 模型，同时驱动宽屏侧边栏与窄屏上拉标签抽屉。 | **严禁发明像素几何或动画 DSL**：禁止在 Rust 中定义 `FlexRow`、`Padding`、`CornerRadius`、色值或 `SpringCurve`；语义节点由各端薄壳映射为地道原生控件。 |
| **声明式设置树（Settings Schema）**：强类型分组设置描述（开关、枚举、快捷键、扩展配置项），交由四端原生表单渲染。 | **严禁 FFI 介入 120Hz 帧级循环**：拖拽、擦除切页、滚动联动与弹簧回弹 100% 在原生 UI/合成线程闭环；仅在手势落定（Settle）后向 Rust 发送单次离散 `CommitEvent`。 |
| **上下文菜单与命令面板语义树**：统一 Action ID、快捷键提示与启用/勾选语义状态。 | **严禁阻塞 UI 帧预算的同步数据库调用**：一切落盘经由异步无锁 WAL 队列执行，严禁卡住 8.33ms 渲染帧预算。 |
| **Omni-Bar 混合联想流**：FTS5 历史记录、书签、已打开标签、快捷指令与搜索建议在 Rust 内统一打分排序输出。 | |

---

## 3. 本地优先与跨设备实时 E2EE 同步预留纲领

Spaces、Pinned 固定标签树、活动会话、书签、历史与扩展配置等所有用户资产，均在本地以 0ms 延迟写入 **`SQLite (WAL + FTS5)`**，且数据模型**从 Day 1 起原生具备端到端加密（E2EE）实时/近实时增量流式同步能力**（无缝对接 WebSocket / WebTransport / 无状态 Relay）：

1. **全面禁用自增整数主键（No `AUTOINCREMENT` IDs）**：严禁使用本地自增整数标识任何用户资产！所有实体在创建瞬间必须分配全局唯一的 **UUIDv7** 或 **ULID**。
2. **HLC 混合逻辑时钟（Hybrid Logical Clock）**：每笔状态变更强制携带 `(physical_unix_ms, logical_counter, device_node_id)` HLC 时间戳，彻底消除多设备物理时钟漂移引发的因果倒置。
3. **CRDT / 幂等 OpLog 树排序**：标签树跨层级移动与同级排序强制采用 **Fractional Indexing（分数索引）+ Move-Tree CRDT / LWW-Element-Set** 语义；每次修改在更新本地 SQLite 物化视图表的同时，原子追加一条可随时加密外发的幂等 `sync_oplog` 记录。
4. **Tombstone 墓碑软删除**：同步表严禁直接执行物理 `DELETE FROM`。删除操作一律更新 `deleted_at_hlc` 墓碑标记，防止乱序副本合并时“死而复生”；仅在超越多端确认同步水位线后由后台 Compaction 归档清理。

---

## 4. WebView 三级内存压榨状态机与各端实锤红线

所有标签页均受控于三级确定性内存状态机：
**`Active`**（当前可见及最近 MRU 热池） $\rightarrow$ **`Suspended`**（冻结定时器与媒体、压降工作集内存） $\rightarrow$ **`Serialized / Disposed`**（视口快照与导航历史落盘，彻底销毁原生 WebView 释放渲染进程；再次聚焦时原地无缝重建恢复）。

### 四端调研实锤执行规范与生死红线

- **Windows (`Edge WebView2`)**：
  - 全局严格共享**单一 `CoreWebView2Environment`**，启动参数必须注入 `--disable-features=SpareRenderer,SpareRendererForSitePerProcess,BackForwardCache` 斩断后台预热进程冗余。
  - 进入 `Suspended` 时设置 `MemoryUsageTargetLevel = Low` 并调用 `TrySuspendAsync()`。
  - **调研实锤**：WebView2 **至今没有原生 `SaveState` API**！销毁实例进入 `Disposed` 前，薄壳**必须**调用 CDP `Page.getNavigationHistory` 提取完整前进后退历史栈与滚动偏移写入 Rust SQLite。
- **macOS & iOS (`WKWebView`)**：
  - **调研实锤**：**`WKProcessPool` 在现代 WebKit 中已彻底废弃沦为空操作（No-op）**，代码中严禁出现！进程与存储隔离完全且仅由 **`WKWebsiteDataStore`** 掌控（默认持久化库、按 Profile UUID 划分库、以及 `.nonPersistent()` 无痕库）。
  - 进入 `Disposed` 时提取 `webView.interactionState`（`Data`）与缩略图存入 Rust，并从容器池彻底断开 `WKWebView` 强引用，促使系统立刻回收对应 `WebContent` 渲染进程。
- **Android (`System WebView`) —— 单渲染进程连坐全灭致命红线**：
  - **调研实锤**：同一 `Profile` 下的所有 `WebView` 实例全部挤在**唯一一个共享沙盒渲染进程（`sandboxed_process`）**内！若像桌面端一样驻留十几个实例，任意重度网页触发 OOM 或系统 LMK 查杀，将引发 `onRenderProcessGone` 导致**所有已打开标签页瞬间连坐团灭**。
  - **硬上限铁律**：Android 薄壳内存中的热驻留 `WebView` 实例池**严格限制在 $\le 2\text{--}3$ 个**（当前页 + 上一个刚访问的热页）。被挤出热池的标签必须立即截取硬件位图快照、调用 **`WebViewCompat.saveState()`**（强制开启体积裁剪限流，严防超出 Android **1MB Binder / Bundle 事务上限**引发 `TransactionTooLargeException` 崩溃）、移出视图树并执行 `webView.destroy()`。

---

## 5. 启动前台交接、限时秒关与会话恢复铁律

源自桌面端真实打包与系统启动器实测沉淀：
1. **首毫秒显窗激活（尊重 OS 前台窗口期）**：严禁在首次显窗激活（`Activate()`）前执行同步重初始化（加载 FFI 动态库、数据库迁移、扫盘修复快捷方式等），以免拖过期系统授予的前台激活权；严禁盲目强调 `SetForegroundWindow` 或长期 `TOPMOST` 抢焦（会触发任务栏闪烁并抢夺用户切走后的焦点）。若系统启动器/搜索面板（如 Windows `SearchHost`）仍在播放退场动画，仅在短上限内（$\le 500\text{ms}$）礼貌等待其交还前台后再激活。
2. **关窗清理硬超时预算（杜绝僵尸锁死）**：退出生命周期（`Closing` / `Dispose`）**严禁**执行无超时上限的跨进程异步等待（例如串行等待每个标签的 CDP 历史抓取）。关闭清理必须受硬预算封顶（如整体 $\le 500\text{ms}$），超时即同步释放控制器并确保进程干净退出，杜绝僵尸进程锁住 `UserData` 或 SQLite 导致下次重开加载失败。
3. **安全会话恢复**：重启恢复持久化标签时，严禁让空字符串或未加载完的 `about:blank` 历史快照覆盖已持久化的有效 URL。
