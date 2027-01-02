# Android skins

In **More → Settings → Android skin**, tap **Import** and choose a UTF-8 JSON file up to 64 KiB. Try [Sea](sea.json). The app keeps a local copy. Import the same ID again to replace it. Invalid or missing profiles fall back to Material 3 Expressive.

Version 1 requires `version` (1), `id` (1–64 ASCII letters, digits, dots, underscores or hyphens, starting with a letter or digit, without consecutive or trailing dots), and `name` (1–64 characters). The stored choice uses `custom:` followed by the ID. Unknown fields are rejected. Omit both palettes to follow system dynamic colors or specify both in full with opaque `#RRGGBB` values. Other fields are optional.

- `components` maps button, switch, choice, menu, dialog, row, field, slider, progress and card to Primary, Accent, Base, Card, Raised or Highest. Use contrasting foreground and background colors.
- Corner sizes are in dp. Keep joint ≤ small ≤ row ≤ panel, with panel between 8 and 48 and pressed between 0 and 32.
- Title weight ranges from 400 to 800 and address weight from 400 to 700. Press scale ranges from 0.9 to 1. The expressive motion flag selects the Material motion scheme and expressive indicators.
- Elevation ranges from 0 to 16 dp. `floatingAlpha` (0.5–1.0) and `panelAlpha` (0.5–1.0) control translucent frosted opacity for floating capsules and lifted panels/menus, while `specularAlpha` (0–0.8) controls inner rim and subsurface highlight intensity (all falling back gracefully to opaque tonal surfaces when animations or transparency are reduced). `dialogBlur` ranges from 0 to 64 dp and applies hardware backdrop blur to separate system-supported dialog windows.

# Android 皮肤

在「更多 → 设置 → Android 皮肤」中点「导入」，选择最大 64 KiB 的 UTF-8 JSON 文件。可先试用 [Sea](sea.json)。应用会保存本地副本，相同 ID 再次导入会覆盖旧版本。无效或缺失的皮肤会回退到 Material 3 Expressive。

第 1 版要求提供 `version`（填 1）、`id` 和 `name`。ID 长度为 1 至 64 个字符，可含英文字母、数字、点、下划线、连字符，首字符须为字母或数字，点不能连续或位于末尾。名称长度为 1 至 64 个字符。应用自动给已保存的 ID 加上 `custom:` 前缀。未知字段会导致导入失败。省略两套色板即可跟随系统动态颜色，也可按示例完整提供浅色和深色两套 `#RRGGBB` 色板。其余字段可选。

- `components` 可为按钮、开关、选项组、菜单、对话框、列表行、输入框、滑块、进度条和卡片分配颜色角色。可用值为 Primary、Accent、Base、Card、Raised 或 Highest。请确保前景和背景有足够对比度。
- 圆角单位为 dp。保持 joint ≤ small ≤ row ≤ panel，其中 panel 为 8 至 48，pressed 为 0 至 32。
- 标题字重为 400 至 800，地址字重为 400 至 700。按下缩放比例为 0.9 至 1。expressiveMotion 控制是否使用 Material 表现力动效与进度指示器。
- 阴影高度为 0 至 16 dp。`floatingAlpha`（0.5 至 1.0）与 `panelAlpha`（0.5 至 1.0）控制悬浮胶囊及升起面板/菜单的半透磨砂不透明度，`specularAlpha`（0 至 0.8）控制边缘高光与漫射强度（在关闭动画或设为 1.0 时优雅回退为不透明色调表面）。`dialogBlur` 模糊半径为 0 至 64 dp，在系统支持的独立弹窗窗口上启用硬件背景模糊。
