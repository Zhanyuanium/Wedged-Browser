> **语言**: [English](../03-responsive-ux-and-motion.md) | 简体中文 · [文档总览](./00-index.md)

# 03 — 响应式交互体系与 120Hz 跟手物理动效标准

## 1. 全平台统一宽窄响应式交互范式

`Wedged` 摒弃将“桌面版”与“移动版”割裂为两套交互心智的传统做法，全平台统一采用**基于窗口有效宽度的响应式断点范式**——在 Windows 或 macOS 上将桌面窗口拉窄跨越断点，即自动无缝变形为窄屏底部胶囊形态；平板或折叠屏处于宽屏/横屏时，则自然呈现桌面级侧边栏形态。

```mermaid
flowchart LR
    Wide["宽窗口 / 横屏态: Zen/Arc 纯粹侧边栏 + 右侧 100% 纯净网页画布"]
    Narrow["窄窗口 / 竖屏态: 悬浮底部毛玻璃胶囊地址栏"]
    Drawer["上拉垂直标签列表抽屉 (与宽屏侧边栏 100% 数据结构同构)"]

    Wide <-->|"拖拽缩放窗口 / 屏幕旋转 (WebView 零销毁保活)"| Narrow
    Narrow <-->|"上滑胶囊 1:1 连续跟手拉起/收合"| Drawer
    Narrow -->|"左右横滑胶囊 1:1 连续跟手"| SwitchTab["双网页视口/快照实时联动切标签"]
    Drawer -->|"在抽屉内左右横滑 1:1 连续跟手"| SwitchSpace["工作区 (Spaces) 连续切换"]
```

### 宽窗口 / 横屏模式（Wide Mode）
- **100% 无边框零常驻标题栏**：网页区域顶部同样彻底无边框、无任何形式的常驻标题栏。在 Windows 上，右上角窗口三键（最小化 / 最大化 / 关闭）**平时彻底隐藏**，仅在鼠标指针接近窗口右上顶边热区，或触屏手指从顶部边缘向下滑动时以毛玻璃浮层临时浮出，移开后自动隐退。
- **Zen / Arc 纯粹侧边栏与空白区原生窗口拖动**：将地址栏、Spaces 工作区指示器、Pinned 固定标签网格与层级垂直标签树融于左侧一体式面板（支持一键收起与贴边悬停唤出），右侧留给 **100% 零干扰纯净网页视口**。**整个左侧边栏本身即原生窗口拖动底板**（非客户区 `Caption`），地址栏、按钮、固定网格与标签列表作为交互层覆盖在其上执行各自操作，凡露出来的侧边栏空白区域均直接支持原生拖动窗口，且**不再承担**左右滑动切工作区手势。
- 在**标签页列表 / 工作区指示条**上通过双指触控板或触屏横滑时，相邻工作区的实体标签树**1:1 连续跟手并排滑入滑出**（严禁阈值瞬间切换）。

### 窄窗口 / 竖屏模式（Narrow Mode — 覆盖手机竖屏与缩窄后的桌面窗口）
采用 iPhone Safari 级简约**悬浮底部毛玻璃胶囊地址栏**，围绕四大空间正交的连续手势运转：
1. **左右横滑胶囊（双视口视差协调联动）**：1:1 连续跟手切换相邻标签页——**网页视口与相邻标签页实时快照随手势与胶囊按协调的视差速度差同步平移**（绝非仅胶囊移动而网页瞬间切换）。
2. **上滑拉起胶囊（胶囊连续变形收起为列表当前标签）**：1:1 连续上滑时，**地址胶囊自身随手指向上运动并平滑变形，无缝收起为同构垂直标签列表中的当前活跃标签项**（尺寸、圆角与层级连续插值，其余标签页、固定网格与空间条围绕其展开；严禁把胶囊丢在原地另弹一块割裂面板）。
3. **在标签列表 / 工作区指示条内左右滑动**：相邻工作区实体列表 1:1 连续跟手分页切换（**Spaces**）。
4. **上下滚动网页**：底部悬浮胶囊严格按网页物理滚动像素连续缩小简化，反向回滚时连续舒展还原。

### 三态地址栏视觉一致与跨态平滑变形预留
全平台的**宽屏侧边栏地址栏、浮动地址栏（Omni-Bar）、窄屏悬浮底部胶囊**必须保持统一的视觉语言（一致的胶囊比例、盾牌/安全图标位、字重与描边质感），并从架构上保留对应的布局与合成器锚点结构，确保各平台可平滑实现三态之间以及宽窄切换时的连续过渡变形。

---

## 2. 120Hz 跟手物理动效绝对红线

- **绝对禁令（严禁移动端 Firefox 式伪手势）**：**严禁**任何“手指滑过某个距离阈值后，才触发一段固定时长、不可中途逆转的开关式预设动画（Threshold-Triggered Canned Animation）”！
- **全平台强制物理标准**：无论是移动触控屏，还是桌面精密触控板——特别是 macOS `NSEvent.hasPreciseScrollingDeltas` 完整相位流（`began` / `changed` / `ended` / `momentumPhase`）以及 Windows DirectManipulation 直连 `Microsoft.UI.Composition.Interactions.InteractionTracker`——所有交互动画必须满足：
  1. **1:1 连续位移进度绑定**：手指或触控板的每一亚像素位移在同一渲染帧内直接映射为图层变换。
  2. **全程可中途抢断（Interruptible）**：弹簧回弹途中任意时刻再次触碰或反向滑动，必须零跳变即时接管位置与速度。
  3. **真实瞬时初速度投影（Initial Velocity Projection）**：松手瞬间的真实物理初速度（$\text{px/s}$）直接注入临界阻尼/微欠阻尼物理弹簧求解器，自然决定最终落点与收拢时长。

---

## 3. 四大底层合成与手势防冲突工程铁律

### 3.1 跨断点 WebView 零销毁保活
拖拽桌面窗口跨越宽/窄断点、折叠屏开合或移动设备横竖屏旋转时，承载网页的原生 WebView 容器（`Visual` / `NSView` / `UIView` / `AndroidView` 保活宿主）在原生视图树中**绝对禁止卸载、重建或重置底层渲染表面**！必须确保正在播放的视频、IME 输入框焦点、WebRTC 连接与已挂载的 DevTools 毫发无损，仅允许平滑变换外围导航壳的几何锚点。

### 3.2 视觉合成与第一方当代材质铁律
- **Windows (WinUI 3)**：必须采用无子窗口的 **`CoreWebView2CompositionController`** 彻底根除 HWND Airspace 遮挡顽疾，使悬浮胶囊与侧边栏直接叠加 **In-App `AcrylicBrush`**（实时采样模糊下方动态网页画面），并通过 `CompositionGeometricClip`（`CompositionRoundedRectangleGeometry`）实施 DWM 硬件级无锯齿圆角裁剪。
- **macOS & iOS (SwiftUI + AppKit/UIKit)**：仅对浮动控制层（底部胶囊、悬浮侧边栏、弹出抽屉）施加原生 **Liquid Glass (`.glassEffect()`)**，严禁给 WebView 内容层套玻璃修饰符。**macOS 实锤防闪红线**：承载 SwiftUI 侧边栏或浮动壳的 `NSHostingView` **必须显式设置 `sizingOptions = []`**，彻底阻断拖拽分割线调整侧边栏宽度时 AppKit 与 SwiftUI 双向尺寸测量死循环引发的高频剧烈闪烁。
- **Android (Jetpack Compose)**：全面采用 **Material 3 Expressive** 规范，统一使用 `MotionScheme.expressive()` 物理弹簧驱动位移与形变，并结合 `graphicsLayer` 与硬件 `RenderEffect` 渲染底部胶囊实时背景模糊。

### 3.3 零延迟原生滚动联动 & 严禁逐帧改 WebView 高度
- **致命 Reflow 性能红线**：无论是滚动网页驱动底部胶囊缩水，还是移动端软键盘（`WindowInsets.ime`）升降，**绝对禁止逐帧修改 WebView 的 Layout Height**！逐帧改动视口高度会迫使浏览器内核每帧重排 CSS `100vh`/`100dvh` 与吸底元素，造成灾难性卡顿与页面剧烈抖动。底部胶囊必须作为纯悬浮 Overlay 层，仅通过 GPU 合成矩阵（`Translation` / `Scale` / `Alpha`）变换。
- **原生滚动源直挂（拒绝异步 JSON JS `onscroll` 滞后）**：
  - **iOS**：直接监听原生 `webView.scrollView`（`UIScrollViewDelegate` 与 `panGestureRecognizer`）。
  - **macOS**：挂接 WebKit 内部 `enclosingScrollView` 边界变化通知与 `NSEvent` 滚轮相位流。
  - **Android**：自研子类 **`NestedScrollWebView : NestedScrollingChild3`**，将触摸滚动增量在同一帧内同步泵入 Jetpack Compose 的 `NestedScrollConnection`。
  - **Windows**：将 `CoreWebView2CompositionController` 输入流在合成线程直挂 `InteractionTracker`，辅以极轻量二进制偏移校准，严禁走异步字符串 JSON `PostWebMessage` 轮询。

### 3.4 物理热区空间正交防冲突
为彻底消灭浏览器胶囊手势、操作系统级手势与网页内部手势的三方抢夺：
- 底部悬浮胶囊必须严格锚定在系统底部安全区（Safe Area / 导航手势区）正上方并保留清晰呼吸间距。
- **横滑切标签**与**上滑拉出标签抽屉**的手势命中热区（Hit-Test Bounds）**100% 严格锁死在底部胶囊本体矩形内部**：
  - **屏幕最底端边缘**：100% 归还系统级 Home Indicator 上滑回桌面/多任务切换；
  - **屏幕左右两侧边缘（各 `24pt`）**：100% 归还系统级预测性返回/前进手势（Android 17+ `OnBackInvokedCallback` / iOS 边缘历史侧滑）；
  - **网页视口中部一切区域**：水平滑动手势 100% 无拦截透传给网页 DOM（保障网页图片轮播图、横向数据表格与代码块滚动丝滑零误触）。
