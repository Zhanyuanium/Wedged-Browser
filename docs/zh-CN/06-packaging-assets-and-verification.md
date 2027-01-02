> **语言**: [English](../06-packaging-assets-and-verification.md) | 简体中文 · [文档总览](./00-index.md)

# 06 · 打包规范、图标光学缩放与真实世界黄金验收门控

本章沉淀自真实平台交付过程中的实战红线，适用于 Windows、macOS、iOS / iPadOS 与 Android 全四端。

---

## 1. 跨平台图标光学缩放与高 DPI 完整度红线

**严禁**将同一份矢量母稿（`assets/icons/source/`）以相同的留白比例直接栅格化输出给所有操作系统。各平台视觉体量规范截然不同，构建脚本必须按平台分轨光学缩放：

| 目标平台 | 光学填充标准 | 高 DPI 与主题变体硬性完整度 |
| :--- | :--- | :--- |
| **Windows 11 26H2+** | 无底板小图标（任务栏 / 开始菜单）与 `.ico` 全部尺寸按实测墨迹边界框放大至 **~91%–94%** 填充（裁去 macOS 式大留白，使视觉体量与 Edge / Terminal / VS Code 平齐）；大磁贴保持 **~88%–90%**。 | 必须补齐 `targetsize-24`、**`targetsize-32`**、**`targetsize-48`** 的 `_altform-unplated` 与 `_altform-lightunplated`（缺失 `48px` unplated 会导致 200% DPI 深色任务栏回退缩水）；必须校验最终 PRI 资源索引已完整收录。 |
| **macOS 27+** | 严格保留 Apple HIG 圆角矩形外边距与阴影呼吸空间（`1024px` 画布内主体占比 `~80%–83%`）。 | 完整 `AppIcon.iconset` / `.icns`（`16pt`–`512pt @1x/@2x`）+ 菜单栏单色模板字形（`18pt @1x/@2x/@3x`）。 |
| **iOS / iPadOS 27+** | 满画布不透明 RGB `1024×1024` 主图（由系统施加连续圆角裁切）+ 透明底单色 `tinted` 图层。 | `.appiconset/Contents.json` 内 `any.png` 与 `tinted.png` 校验通过。 |
| **Android 17+** | Adaptive Icon 前景严格居中于 `108dp` 画布内的 **66dp 安全圆**（缩放约 `64%–68%`）+ `24dp` 通知栏单色字形。 | 覆盖全套 `mdpi`–`xxxhdpi` mipmap、单色主题图标与 `512px` 商店图标。 |

---

## 2. 真实世界黄金验收矩阵

**绝对红线**：**严禁**以离线静态页、单一屏幕姿态或自编玩具扩展替代真实世界验收！各端功能与 UI 合入前，必须完整通过以下四项真实世界验收：

1. **真公网复杂站点负载**：必须在真实公网环境下加载 **`bing.com`**、**`github.com`** 等复杂现代站点，实测首屏渲染、滚动联动、网页吸底栏避让、软键盘输入聚焦、历史前进后退与内容拦截在真实 CSP 及动态 DOM 下零破损。
2. **多姿态真机截图视觉走查（Visual QA）**：移动端与响应式形态必须采集**竖屏、横屏、键盘弹起态（输入态）以及展开态菜单（含「更多菜单」与标签抽屉）**四类真机截图执行视觉走查，确认上下安全区避让、第一方原生材质模糊、排版对齐及零网页控件遮挡裁切。真机必测 <https://xuzhunzhi.github.io>，覆盖横竖屏 × 地址栏顶底四态。页面顶底内容与固定栏均无遮挡，透明 Edge-to-Edge 延伸至胶囊与状态栏背后，上下无纯色黑边。四态底边距一致，竖屏左、右、底等距。
3. **跨端扩展引擎黄金试金石：真实 `Dark Reader`**：四端扩展运行时（Windows WebView2 Shim、Apple `WKWebExtensionController` 适配层与 Android Isolated-World 运行时）均必须以**真实原版 `Dark Reader`** 在上述真公网复杂站点（`bing.com`、`github.com`）上完成端到端验收，验证动态主题分析、跨域样式拉取与 Popup 面板实时调控完整可用。
4. **驻留与进程自愈 (C-08)** 长时驻留、休眠唤醒或断网重连后须能正常导航。分别验证 WebContent 和网络进程异常终止后自动恢复。遇 TLS 或网络错误，双端均须显示原生错误提示和重试入口，严禁静默无响应。

---

## 3. 动效与手势合入硬门控：真机录屏逐帧核验

**前端动画满刷零掉帧硬红线**：全平台**所有前端交互与手势动画**（侧边栏开合/调宽、Lifted 面板上下拖动、空间与标签分页、滚动收缩、窗口岛）在目标屏幕刷新率下**必须跑满近似满帧**（120Hz 设备接近 **120fps**，60Hz 设备接近 **60fps**；即便低电量模式仍保持 120Hz 的设备亦不得掉帧）。**严禁**在动画热路径触发同步布局重排、主线程软件截图或阻塞 I/O。除录屏抽帧外，须在目标真机（覆盖 Release 构建）上记录帧耗时 P95/P99（如 Android `adb shell dumpsys gfxinfo <package> framestats`），并按帧预算（`1000 毫秒 ÷ 刷新率 Hz`）报告余量；出现掉帧尖峰或旗舰机余量不足即判门控失败。

**绝对红线**：仅靠“零警告编译通过 + 单元测试通过 + 静态截图美观”**绝不能**验收任何手势与交互动效！静态截图完全掩盖坐标反馈震荡、半空卡死、单胶囊假回弹、缩略图内容突变与滑一次后锁死等致命体感灾难。

四端凡涉及手势、响应式过渡或滚动联动的改动，合入前**必须**执行真机/真模拟器录屏（Windows：`winapp ui record --fps 30 --frames`；Apple：`xcrun simctl io recordVideo` / ScreenCaptureKit；Android：`adb shell screenrecord`）并逐帧审查验证以下五项：
1. **1:1 连续跟手与零白闪**：页面、工作区与胶囊/壳层同步平稳运动，交接无瞬间跳变或白闪。从**普通标签页行**起手横滑切换空间，分别测试列表顶部和滚动至少 300 px 后的状态。截取滑动中途帧，核验融入态活动行随整页平移、主网页同步切换。
2. **深滚动无内容突变**：将带编号标记的长页面滚至深中段（`scrollY >> 0`）后再横滑切换，确认当前页绝不跳回顶部、切走再切回仍稳守原滚动位置。
3. **高速连续甩滑不吞手势**：在弹簧尚未停稳前以 ~120–150ms 间隔连续高速甩滑 $\ge 3$ 次（覆盖标签与 Spaces），每一次都必须连贯推进、绝不锁死。
4. **空中反向打断**：向相邻页/空间甩出后 ~80–120ms 立即反手抓回（同时覆盖触屏与精密触控板输入），确认零跳变空中接管并平滑取消切换。拖动中途不松手折返，将宽侧栏拖回再拉出，全程连续跟手。
5. **激活输入态连续跨断点缩放 & 单调防抖滚动**：在聚焦输入态往返拖拽跨越宽/窄断点，以及快速上下滚动页面，确认曲线单调顺滑、无列表跳位与鬼畜抖动。实测胶囊**外框宽度**，滚动缩小后必须比静息态更窄。

---

## 4. 系统级行为真人入口复现红线

交付用户验收的本机或真机安装物须在临时 worktree 删除后仍可独立使用。安装包及启动入口均不得指向该 worktree。

涉及操作系统壳集成的功能，**严禁**仅凭 CLI 或调试器拉起（`dotnet run`、`xcodebuild`、`adb shell am start`）的结果替代验收，必须从真实用户入口实测：

- **启动前台交接与 Z 序**：在桌面已有其他常规活跃窗口的前提下，直接通过真实系统启动器（Windows 开始菜单 / Shell `IApplicationActivationManager` / Finder / Dock / Android Launcher）启动主窗与独立 PWA 窗，核验窗口位于普通窗口栈最前、无系统异常闪烁告警（如 `HSHELL_FLASH`），且用户主动切往他窗时不抢回焦点。
- **容器外系统资产、本地文件交接与直启校验**：凡图标、系统**「打开方式」/「分享菜单」本地文件交接**、开始菜单/应用目录快捷方式、桌面独立 PWA 入口，一律在**应用进程与沙盒容器之外**验证物理文件可读性并模拟真人操作直启，第一时间暴露 MSIX VFS、App Sandbox、Scoped Storage 重定向及执行别名缺陷。

---

## 5. 质量治理四大方法论、起飞前检查单与轻薄本地门禁

为彻底杜绝“自测报喜、带病合入”、“宽窄/顶底分叉修补”以及“重型脆弱自动化 harness”，全仓四端合入实行四大系统性治理铁律与两级轻量化门禁：

### 5.1 四大系统性质量治理铁律
1. **实现与验收强制分权（独立空上下文 QA 制）**：实现代理（**Builder**）无权自签验收通过；每端合入前必须委派**零开发上下文的独立 QA 代理**（如对抗式**「公公」**角色），在不接触开发历史的前提下，仅凭本宪章与最终安装包对照[《飞行员起飞前检查单》](./verification/preflight-checklist.md)执行对抗式盲测，并善用真机录屏发现静态截图看不出的动效与交互问题。
2. **单一组件真同构（反宽窄/顶底分叉复制铁律）**：宽屏/窄屏（停靠/升起）、顶部/底部地址栏之间只允许变换几何锚点与布局方向，严禁复制渲染结构、边缘渐隐遮罩、滚动缩小/隐藏状态机或菜单逻辑。任何“一侧正常、另一侧异常”的缺陷直接定性为**架构违规（Architectural Violation）**打回合并，严禁打局部补丁掩盖分叉。
3. **主代理对抗式盘问闸门**：主代理收到完工汇报**严禁直接合入报喜**，合入前必先盘问三项硬指标：① **未测盲区**（未覆盖的偏好/姿态组合与输入设备）；② **旧物物理清扫**（源码与构建产物中的 Kill List 是否已彻底归零）；③ **端到端真链路结果**（真公网、真实 Dark Reader、真文件下载、本地文件直开、DevTools、外部冷启 PWA 的实测证据路径）。
4. **正负清单派发制（Do & Kill List）**：每次迭代任务必须同时立清正向必达的用户态标准（**Do List**）与负向必须物理拔除的旧残留黑名单（**Kill List**，如已取缔的 `Authorize Local Projects` 本地项目菜单项/授权横幅、文字字符充当 UI 图标、无响应死按钮及商店包越界私有符号）。

### 5.2 标准化《飞行员起飞前检查单》与硬件 `HUMAN-GATE` 必过关
独立 QA 代理必须逐行实测填写 **[`docs/zh-CN/verification/preflight-checklist.md`](./verification/preflight-checklist.md)**（英文主版见 [`docs/verification/preflight-checklist.md`](../verification/preflight-checklist.md)），对 A（偏好与姿态组合矩阵）、B（多输入与 120Hz 手感录屏矩阵）、C（真机端到端功能硬链路与 Kill List）逐项给出 `[PASS / FAIL / BLOCKED / HUMAN-GATE]` 并附上证据路径；缺证据或任一项 `FAIL` 一律阻断合并。

- **硬件人工必过关（`HUMAN-GATE`）**：对于系统自动化框架物理上无法合成的真实硬件输入（最典型如 **macOS 27 实体触屏**），独立 QA **严禁**仅凭鼠标/指针通过就签发最终合并放行，必须显式标为 **`HUMAN-GATE`** 并经真人实机手测确认后方可合入 `main`。
- **零僵尸进程纪律**：任何构建测试与 QA 轮次（尤其是 macOS XCUITest / iOS 模拟器 / Windows UI 自动化）结束前必须显式关闭并清理全部测试 Runner、模拟器与自动化会话，绝不遗留高 CPU 占用或「自动化正在运行」挂起进程。

### 5.3 轻薄本地一键门禁脚本（杜绝重型 Harness）
严禁引入重型测试框架或脆弱 UI 自动化套壳；仅将机器可确定性判定的编译、单测、静态检查与二进制 Kill List 扫描收敛为 4 个轻薄脚本：
- **Rust 核心工作区**：[`scripts/verify-rust.ps1`](../../scripts/verify-rust.ps1) — 全工作区单测、`--no-default-features` 商店轨 FFI 单测与 `clippy -D warnings`。
- **Windows (`Wedged.WinUI`)**：[`scripts/verify-windows.ps1`](../../scripts/verify-windows.ps1) — x64 Debug 零错误编译 + 静态 Kill List 扫描。
- **Android (`app.doubao.wedged`)**：[`scripts/verify-android.ps1`](../../scripts/verify-android.ps1) — `directDist` / `storeCompliant` 双风味单测、双风味 APK 编译，以及源码/APK Kill List 与 Play `[STORE-GATE]` 扫描。
- **Apple (`macOS` & `iOS`)**：[`scripts/verify-apple.sh`](../../scripts/verify-apple.sh) — `swift test`、Direct/Store 双轨构建，以及源码与 Store 产物 `nm`/`strings` 零 `_WK*`/`install_extension_package`/`Cr24` 扫描。
