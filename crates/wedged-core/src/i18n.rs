//! Session-local UI text. Each row defines both translations of one wire key.
use std::{collections::BTreeMap, sync::LazyLock};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Locale {
    #[default]
    En,
    ZhCn,
}

pub type Dictionary = BTreeMap<&'static str, &'static str>;

impl Locale {
    pub fn normalize(input: &str) -> Self {
        let tag = input
            .trim()
            .split(['.', '@'])
            .next()
            .unwrap_or_default()
            .replace('_', "-")
            .to_ascii_lowercase();
        match tag.as_str() {
            "zh" | "zh-cn" | "zh-sg" | "zh-hans" => Self::ZhCn,
            _ if tag.starts_with("zh-hans-") => Self::ZhCn,
            _ => Self::En,
        }
    }

    pub fn code(self) -> &'static str {
        match self {
            Self::En => "en",
            Self::ZhCn => "zh-CN",
        }
    }

    pub fn strings(self) -> &'static Dictionary {
        static EN: LazyLock<Dictionary> =
            LazyLock::new(|| ROWS.iter().map(|&(k, en, _)| (k, en)).collect());
        static ZH: LazyLock<Dictionary> =
            LazyLock::new(|| ROWS.iter().map(|&(k, _, zh)| (k, zh)).collect());
        match self {
            Self::En => &EN,
            Self::ZhCn => &ZH,
        }
    }

    pub(crate) fn text(self, key: &str) -> &'static str {
        self.strings()[key]
    }

    pub(crate) fn space_name<'a>(self, id: &str, name: &'a str, initial_space: &str) -> &'a str {
        if id == initial_space && name == Self::En.text("space.personal") {
            self.text("space.personal")
        } else {
            name
        }
    }
}

#[rustfmt::skip]
const ROWS: &[(&str, &str, &str)] = &[
    ("common.ok", "OK", "确定"),
    ("common.confirm", "Confirm", "确认"),
    ("common.cancel", "Cancel", "取消"),
    ("common.close", "Close", "关闭"),
    ("common.delete", "Delete", "删除"),
    ("common.save", "Save", "保存"),
    ("common.import", "Import", "导入"),
    ("common.export", "Export", "导出"),
    ("common.create", "Create", "创建"),
    ("common.rename", "Rename", "重命名"),
    ("common.remove", "Remove", "移除"),
    ("common.edit", "Edit", "编辑"),
    ("common.done", "Done", "完成"),
    ("common.dismiss", "Dismiss", "忽略"),
    ("common.apply", "Apply", "应用"),
    ("common.open", "Open", "打开"),
    ("common.clear", "Clear", "清除"),
    ("common.copy", "Copy", "复制"),
    ("common.paste", "Paste", "粘贴"),
    ("common.retry", "Retry", "重试"),
    ("common.allow", "Allow", "允许"),
    ("common.deny", "Deny", "拒绝"),
    ("common.install", "Install", "安装"),
    ("common.enabled", "Enabled", "已启用"),
    ("common.disabled", "Disabled", "已停用"),
    ("common.loading", "Loading…", "正在加载…"),
    ("address.placeholder", "Search or enter address", "输入网址或搜索"),
    ("address.search", "Search", "搜索"),
    ("address.searchFor", "Search \"{query}\"", "搜索“{query}”"),
    ("address.go", "Go", "前往"),
    ("address.edit", "Edit Address", "编辑地址"),
    ("address.pasteAndGo", "Paste and Go", "粘贴并前往"),
    ("address.clearOrCancel", "Clear or cancel", "清除或取消"),
    ("address.notSecure", "Not Secure", "不安全"),
    ("address.secure", "Secure Connection", "连接安全"),
    ("address.siteInfo", "Site Information", "网站信息"),
    ("nav.back", "Back", "后退"),
    ("nav.forward", "Forward", "前进"),
    ("nav.reload", "Reload", "刷新"),
    ("nav.stop", "Stop", "停止"),
    ("nav.home", "Home", "主页"),
    ("tab.new", "New Tab", "新建标签页"),
    ("tab.tabs", "Tabs", "标签页"),
    ("tab.list", "Tab List", "标签页列表"),
    ("tab.pinned", "Pinned Tabs", "已固定的标签页"),
    ("tab.pin", "Pin Tab", "固定标签页"),
    ("tab.unpin", "Unpin Tab", "取消固定标签页"),
    ("tab.duplicate", "Duplicate Tab", "复制标签页"),
    ("tab.suspend", "Suspend Tab Now", "立即挂起标签页"),
    ("tab.suspended", "Suspended", "已挂起"),
    ("tab.disposed", "Unloaded", "已释放"),
    ("tab.move", "Move to Space", "移至空间"),
    ("tab.devtools", "Inspect in Split DevTools", "在分屏开发者工具中检查"),
    ("tab.close", "Close Tab", "关闭标签页"),
    ("tab.closeOthers", "Close Other Tabs", "关闭其他标签页"),
    ("tab.closeAll", "Close All Tabs", "关闭全部标签页"),
    ("tab.reopen", "Reopen Closed Tab", "重新打开关闭的标签页"),
    ("tab.mute", "Mute Tab", "将标签页静音"),
    ("tab.unmute", "Unmute Tab", "取消标签页静音"),
    ("tab.openLink", "Open Link in New Tab", "在新标签页中打开链接"),
    ("tab.empty", "No tabs", "暂无标签页"),
    ("space.personal", "Personal", "个人"),
    ("space.spaces", "Spaces", "空间"),
    ("space.new", "New Space", "新建空间"),
    ("space.create", "Create Space", "创建空间"),
    ("space.name", "Space Name", "空间名称"),
    ("space.color", "Space Color", "空间颜色"),
    ("space.rename", "Rename Space", "重命名空间"),
    ("space.delete", "Delete Space", "删除空间"),
    ("space.deleteConfirm", "Delete “{name}” and all its tabs?", "删除“{name}”及其所有标签页？"),
    ("space.switch", "Switch Space", "切换空间"),
    ("menu.page", "Page Menu", "页面菜单"),
    ("menu.more", "More", "更多"),
    ("page.share", "Share", "分享"),
    ("page.copyLink", "Copy Link", "复制链接"),
    ("page.linkCopied", "Link copied", "链接已复制"),
    ("page.find", "Find in Page", "在页面中查找"),
    ("page.contentBlocking", "Content Blocking", "内容拦截"),
    ("page.extensions", "Extensions", "扩展"),
    ("page.installPwa", "Install as Web App", "安装为 Web 应用"),
    ("page.devtools", "Developer Tools", "开发者工具"),
    ("more.thisPage", "This Page", "此页面"),
    ("more.privateWindow", "Private Window", "无痕窗口"),
    ("more.history", "History", "历史记录"),
    ("more.downloads", "Downloads", "下载内容"),
    ("more.openSidebar", "Open Sidebar", "打开侧边栏"),
    ("more.closeSidebar", "Close Sidebar", "收起侧边栏"),
    ("more.openTabList", "Open Tab List", "展开标签页列表"),
    ("more.closeTabList", "Close Tab List", "收起标签页列表"),
    ("more.settings", "Settings", "设置"),
    ("more.newWindow", "New Window", "新建窗口"),
    ("more.openFile", "Open File…", "打开文件…"),
    ("more.webApps", "Web Apps", "Web 应用"),
    ("window.close", "Close Window", "关闭窗口"),
    ("window.minimize", "Minimize", "最小化"),
    ("window.maximize", "Maximize", "最大化"),
    ("window.restore", "Restore", "还原"),
    ("window.fullScreen", "Full Screen", "全屏"),
    ("window.exitFullScreen", "Exit Full Screen", "退出全屏"),
    ("private.title", "Private Browsing", "无痕浏览"),
    ("private.newTab", "New Private Tab", "新建无痕标签页"),
    ("private.exit", "Exit Private Browsing", "退出无痕浏览"),
    ("private.description", "Browsing history is not saved in this window.", "此窗口不会保存浏览历史记录。"),
    ("history.empty", "No history", "暂无历史记录"),
    ("history.noPrevious", "No Previous Pages", "没有更早的页面"),
    ("history.noMore", "No more history", "没有更多历史记录"),
    ("history.clear", "Clear History", "清除历史记录"),
    ("history.search", "Search History", "搜索历史记录"),
    ("history.today", "Today", "今天"),
    ("history.yesterday", "Yesterday", "昨天"),
    ("downloads.empty", "No downloads", "暂无下载内容"),
    ("downloads.pending", "Pending", "等待下载"),
    ("downloads.active", "Downloading…", "正在下载…"),
    ("downloads.paused", "Paused", "已暂停"),
    ("downloads.completed", "Completed", "已完成"),
    ("downloads.failed", "Download failed", "下载失败"),
    ("downloads.cancelled", "Cancelled", "已取消"),
    ("downloads.pause", "Pause", "暂停"),
    ("downloads.resume", "Resume", "继续下载"),
    ("downloads.folder", "Downloads Folder", "下载文件夹"),
    ("downloads.showInFolder", "Show in Folder", "在文件夹中显示"),
    ("downloads.showInFinder", "Show in Finder", "在访达中显示"),
    ("downloads.clear", "Clear Downloads", "清除下载记录"),
    ("downloads.progress", "{received} of {total}", "已下载 {received}，共 {total}"),
    ("blocking.protectSite", "Protect this site", "保护当前网站"),
    ("blocking.allowlist", "Allowlist", "白名单"),
    ("blocking.addToAllowlist", "Add to Allowlist", "加入白名单"),
    ("blocking.removeFromAllowlist", "Remove from Allowlist", "移出白名单"),
    ("blocking.blocked", "{count} requests blocked", "已拦截 {count} 个请求"),
    ("blocking.rules", "{count} rules", "{count} 条规则"),
    ("blocking.import", "Import Filter List…", "导入过滤列表…"),
    ("blocking.filterLists", "Filter Lists", "过滤列表"),
    ("extensions.manage", "Manage Extensions", "管理扩展"),
    ("extensions.empty", "No extensions installed", "尚未安装扩展"),
    ("extensions.install", "Install Extension", "安装扩展"),
    ("extensions.installConfirm", "Install “{name}”?", "安装扩展“{name}”？"),
    ("extensions.installWarning", "Only install extensions from sources you trust.", "请仅安装来自可信来源的扩展。"),
    ("extensions.installPackage", "Install CRX or ZIP…", "安装 CRX 或 ZIP 扩展包…"),
    ("extensions.loadSafari", "Load Safari Web Extension…", "加载 Safari 网页扩展…"),
    ("extensions.installById", "Install by Extension ID", "通过扩展 ID 安装"),
    ("extensions.id", "Extension ID (32 letters a–p)", "扩展 ID（32 位 a–p 字母）"),
    ("extensions.popup", "Open Popup", "打开弹窗"),
    ("extensions.permissions", "Permissions", "权限"),
    ("extensions.remove", "Remove Extension", "移除扩展"),
    ("extensions.removeConfirm", "Remove “{name}”?", "移除扩展“{name}”？"),
    ("extensions.failed", "Extension installation failed", "扩展安装失败"),
    ("extensions.unavailable", "Extension service unavailable", "扩展服务不可用"),
    ("extensions.ruffleCsp", "Relax CSP for Ruffle and reload this page", "为 Ruffle 放宽 CSP 并重新加载此页面"),
    ("pwa.installConfirm", "Install “{name}” as a web app?", "将“{name}”安装为 Web 应用？"),
    ("pwa.installed", "Web app installed", "Web 应用已安装"),
    ("pwa.open", "Open as Web App", "作为 Web 应用打开"),
    ("pwa.launch", "Launch", "启动"),
    ("pwa.standalone", "Open in a Separate Window", "在独立窗口中打开"),
    ("pwa.openInBrowser", "Open in Browser", "在浏览器中打开"),
    ("pwa.shortcut", "Create Shortcut", "创建快捷方式"),
    ("pwa.unavailable", "Web app service unavailable", "Web 应用服务不可用"),
    ("pwa.noManifest", "No installable web app manifest found on this page.", "当前页面未检测到可安装的 Web 应用清单。"),
    ("pwa.failed", "Could not install web app", "无法安装 Web 应用"),
    ("file.openLocal", "Open Local File", "打开本地文件"),
    ("file.choose", "Choose a File", "选择文件"),
    ("file.openFolder", "Open Folder…", "打开文件夹…"),
    ("file.localProject", "Local Project", "本地项目"),
    ("file.failed", "Could not open file", "无法打开文件"),
    ("find.placeholder", "Find on this page", "查找页面内容"),
    ("find.previous", "Previous match", "上一个匹配项"),
    ("find.next", "Next match", "下一个匹配项"),
    ("find.close", "Close Find", "关闭查找"),
    ("find.noMatches", "No matches", "没有匹配项"),
    ("find.count", "{current} of {total}", "第 {current} 项，共 {total} 项"),
    ("devtools.elements", "Elements", "元素"),
    ("devtools.console", "Console", "控制台"),
    ("devtools.sources", "Sources", "源代码"),
    ("devtools.network", "Network", "网络"),
    ("devtools.performance", "Performance", "性能"),
    ("devtools.memory", "Memory", "内存"),
    ("devtools.application", "Application", "应用"),
    ("devtools.storage", "Storage", "存储"),
    ("devtools.security", "Security", "安全"),
    ("devtools.frames", "Frames", "框架"),
    ("devtools.inspect", "Inspect Element", "检查元素"),
    ("devtools.detach", "Detached Inspector", "独立检查器"),
    ("devtools.close", "Close Developer Tools", "关闭开发者工具"),
    ("devtools.empty", "No requests recorded", "尚未记录请求"),
    ("devtools.reloadFrames", "Reload to list frames", "重新加载以列出框架"),
    ("devtools.breakpoints", "For breakpoints, select this page from Safari’s Develop menu.", "要使用断点，请在 Safari 的“开发”菜单中选择此页面。"),
    ("devtools.failed", "Could not connect to developer tools", "无法连接开发者工具"),
    ("error.title", "This page can’t be reached", "无法访问此页面"),
    ("error.offline", "Check your internet connection and try again.", "请检查网络连接后重试。"),
    ("error.timeout", "The connection timed out.", "连接超时。"),
    ("error.certificate", "The connection is not private.", "连接不安全。"),
    ("error.webView", "WebView unavailable", "网页视图不可用"),
    ("error.reload", "Reload Page", "重新加载页面"),
    ("error.load", "Could not load {url}", "无法加载 {url}"),
    ("permission.notifications", "Allow {origin} to send notifications in the foreground?", "允许 {origin} 在前台发送通知？"),
    ("a11y.addressBar", "Address bar", "地址栏"),
    ("a11y.toolbar", "Browser toolbar", "浏览器工具栏"),
    ("a11y.sidebar", "Sidebar", "侧边栏"),
    ("a11y.resizeTabList", "Resize Tab List", "调整标签页列表大小"),
    ("a11y.toggleTabList", "Open or close tab list", "展开或收起标签页列表"),
    ("a11y.activeTab", "Current tab", "当前标签页"),
    ("a11y.closeTab", "Close {title}", "关闭“{title}”"),
    ("a11y.spaceSwitcher", "Space switcher", "空间切换器"),
    ("a11y.siteIcon", "Site icon", "网站图标"),
    ("a11y.audio", "Playing audio", "正在播放音频"),
    ("settings.privacy", "Privacy & Shield", "隐私与防护"),
    ("settings.memory", "Memory Squeeze", "内存管理"),
    ("settings.interface", "Interface", "界面"),
    ("settings.addressBar", "Address Bar", "地址栏"),
    ("settings.search", "Search", "搜索"),
    ("settings.sync", "Sync", "同步"),
    ("settings.syncStatus", "Sync status", "同步状态"),
    ("settings.pending", "{count} pending · Device {device}", "{count} 项待同步 · 设备 {device}"),
    ("adblock.enabled.title", "Block ads and trackers", "拦截广告和追踪器"),
    ("adblock.enabled.description", "Filter requests before loading.", "在加载前过滤请求。"),
    ("memory.suspendAfterSeconds.title", "Suspend after (seconds)", "挂起前的等待时间（秒）"),
    ("memory.suspendAfterSeconds.description", "Pause idle background tabs.", "暂停闲置的后台标签页。"),
    ("memory.disposeAfterSeconds.title", "Dispose after (seconds)", "释放前的等待时间（秒）"),
    ("memory.disposeAfterSeconds.description", "Save navigation history and release suspended tabs.", "保存导航历史并释放已挂起的标签页。"),
    ("ux.sidebarCollapsible.title", "Collapsible sidebar", "允许收起侧边栏"),
    ("ux.sidebarCollapsible.description", "Allow the sidebar to collapse.", "允许在宽屏布局中收起侧边栏。"),
    ("address_bar.style.title", "Address bar style", "地址栏样式"),
    ("address_bar.style.description", "Keep the address bar independent or integrate it into the active tab row.", "地址栏可独立显示，也可融入当前标签页所在行。"),
    ("address_bar.position.title", "Address bar position", "地址栏位置"),
    ("address_bar.position.description", "Dock the address bar at the bottom or top of the panel and viewport.", "将地址栏固定在面板和视口的底部或顶部。"),
    ("ux.androidSkin.title", "Android skin", "Android 皮肤"),
    ("ux.androidSkin.description", "Choose a built-in skin or import a custom skin.", "选择内置皮肤或导入自定义皮肤。"),
    ("ux.searchEngine.title", "Search URL", "搜索网址"),
    ("ux.searchEngine.description", "Use {query} for the encoded search terms.", "使用 {query} 表示编码后的搜索词。"),
    ("sync.enabled.title", "Enable sync", "启用同步"),
    ("sync.enabled.description", "Allow synchronization when a relay is configured.", "配置中继服务器后允许同步。"),
    ("choice.60", "1 minute", "1 分钟"),
    ("choice.300", "5 minutes", "5 分钟"),
    ("choice.900", "15 minutes", "15 分钟"),
    ("choice.1800", "30 minutes", "30 分钟"),
    ("choice.3600", "1 hour", "1 小时"),
    ("choice.7200", "2 hours", "2 小时"),
    ("choice.independent", "Separate (default)", "独立（默认）"),
    ("choice.integrated", "Merged into tab", "融入标签页"),
    ("choice.bottom", "Bottom (default)", "底部（默认）"),
    ("choice.top", "Top", "顶部"),
    ("choice.m3_expressive", "Material 3 Expressive (default)", "Material 3 Expressive（默认）"),
    ("choice.hyper_style", "Hyper style", "Hyper 风格"),
];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_tags() {
        for tag in [
            "zh",
            "zh-CN",
            "zh-Hans",
            "zh_CN",
            "zh-SG",
            " ZH_hans_CN.UTF-8 ",
        ] {
            assert_eq!(Locale::normalize(tag).code(), "zh-CN");
        }
        for tag in ["", "fr", "en-US", "zh-Hant", "zh_TW", "zh-HK", "zho"] {
            assert_eq!(Locale::normalize(tag).code(), "en");
        }
    }

    #[test]
    fn dictionaries_are_complete() {
        let en = Locale::En.strings();
        let zh = Locale::ZhCn.strings();
        assert_eq!(en.len(), ROWS.len(), "duplicate key");
        assert!(en.keys().eq(zh.keys()));
        for (key, english, chinese) in ROWS {
            assert!(
                !key.trim().is_empty() && !english.trim().is_empty() && !chinese.trim().is_empty(),
                "{key}"
            );
            let placeholders = |s: &str| {
                s.split('{')
                    .skip(1)
                    .map(|v| v.split('}').next().unwrap().to_owned())
                    .collect::<Vec<_>>()
            };
            assert_eq!(placeholders(english), placeholders(chinese), "{key}");
        }
    }
}
