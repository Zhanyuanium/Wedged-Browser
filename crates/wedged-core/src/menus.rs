//! Shared command order and capabilities from design standard §6.
use crate::i18n::Locale;
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Platform {
    Windows,
    Macos,
    Ios,
    Android,
}

fn yes() -> bool {
    true
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChromeContext {
    pub platform: Platform,
    #[serde(default)]
    pub wide: bool,
    #[serde(default)]
    pub sidebar_open: bool,
    #[serde(default)]
    pub lifted_open: bool,
    #[serde(default = "yes")]
    pub sidebar_collapsible: bool,
    #[serde(default)]
    pub is_private: bool,
    #[serde(default)]
    pub can_install_pwa: bool,
    #[serde(default)]
    pub can_share: bool,
    #[serde(default)]
    pub is_pinned: bool,
    #[serde(default)]
    pub has_url: bool,
    #[serde(default)]
    pub direct_dist: bool,
    #[serde(default)]
    pub has_pwa_apps: bool,
    #[serde(default)]
    pub has_extensions: bool,
    #[serde(default = "yes")]
    pub has_tab: bool,
    #[serde(default = "yes")]
    pub can_open_file: bool,
    #[serde(default = "yes")]
    pub can_devtools: bool,
}

#[derive(Clone, Serialize, PartialEq, Debug)]
#[serde(rename_all = "camelCase")]
pub struct MenuEntry {
    pub id: &'static str,
    pub label: &'static str,
    pub enabled: bool,
    pub visible: bool,
    pub is_separator: bool,
    pub children: Vec<MenuEntry>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ChromeMenus {
    pub page_menu: Vec<MenuEntry>,
    pub more_menu: Vec<MenuEntry>,
}

fn divider(id: &'static str) -> MenuEntry {
    MenuEntry {
        id,
        label: "",
        enabled: false,
        visible: true,
        is_separator: true,
        children: vec![],
    }
}

pub fn chrome_menus(locale: Locale, c: ChromeContext) -> ChromeMenus {
    let item = |id: &'static str, enabled| MenuEntry {
        id,
        label: locale.text(id),
        enabled,
        visible: true,
        is_separator: false,
        children: vec![],
    };
    let desktop = matches!(c.platform, Platform::Windows | Platform::Macos);
    let link = c.has_tab && c.has_url;
    let extensions =
        c.direct_dist || c.has_extensions || matches!(c.platform, Platform::Macos | Platform::Ios);
    let page_menu = vec![
        item("page.share", link && c.can_share),
        item("page.copyLink", link),
        MenuEntry {
            id: "tab.pin",
            ..item(if c.is_pinned { "tab.unpin" } else { "tab.pin" }, c.has_tab)
        },
        divider("page.sep1"),
        item("page.find", link),
        item("page.contentBlocking", true),
        MenuEntry {
            visible: extensions,
            ..item("page.extensions", extensions)
        },
        item(
            "page.installPwa",
            link && !c.is_private && c.can_install_pwa,
        ),
        divider("page.sep2"),
        item("page.devtools", c.has_tab && c.can_devtools),
    ];
    // A lifted panel on a wide screen leaves the docked sidebar closed.
    let panel = match (c.wide, c.sidebar_open, c.lifted_open) {
        (true, true, _) => item("more.closeSidebar", c.sidebar_collapsible),
        (true, false, _) => item("more.openSidebar", true),
        (false, _, true) => item("more.closeTabList", true),
        (false, _, false) => item("more.openTabList", true),
    };
    let mut more_menu = vec![
        MenuEntry {
            children: page_menu.clone(),
            ..item("more.thisPage", true)
        },
        divider("more.sep1"),
        item("more.privateWindow", true),
        item("more.history", !c.is_private),
        item("more.downloads", true),
        divider("more.sep2"),
        panel,
        item("more.settings", true),
    ];
    if desktop || (c.has_pwa_apps && !c.is_private) {
        more_menu.push(divider("more.tail"));
        if desktop {
            more_menu.push(item("more.newWindow", true));
            if c.can_open_file {
                more_menu.push(item("more.openFile", true));
            }
        }
        if c.has_pwa_apps && !c.is_private {
            more_menu.push(item("more.webApps", true));
        }
    }
    ChromeMenus {
        page_menu,
        more_menu,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn trunks_and_panel_states() {
        for platform in ["android", "ios", "macos", "windows"] {
            for locale in [Locale::En, Locale::ZhCn] {
                let menus = chrome_menus(
                    locale,
                    serde_json::from_value(json!({
                        "platform":platform, "hasUrl":true, "wide":true, "liftedOpen":true,
                        "canShare":true,"isPinned":true,"canInstallPwa":true,"directDist":true
                    }))
                    .unwrap(),
                );
                let page = menus.page_menu;
                let more = menus.more_menu;
                assert_eq!(
                    page.iter().map(|m| m.id).collect::<Vec<_>>(),
                    [
                        "page.share",
                        "page.copyLink",
                        "tab.pin",
                        "page.sep1",
                        "page.find",
                        "page.contentBlocking",
                        "page.extensions",
                        "page.installPwa",
                        "page.sep2",
                        "page.devtools"
                    ]
                );
                assert!(
                    page.iter()
                        .all(|m| m.visible && (m.is_separator || m.enabled))
                );
                assert_eq!(page[2].label, locale.text("tab.unpin"));
                assert_eq!(more[0].children, page);
                assert_eq!(
                    more[..8].iter().map(|m| m.id).collect::<Vec<_>>(),
                    [
                        "more.thisPage",
                        "more.sep1",
                        "more.privateWindow",
                        "more.history",
                        "more.downloads",
                        "more.sep2",
                        "more.openSidebar",
                        "more.settings"
                    ]
                );
                assert_eq!(
                    more.len(),
                    if matches!(platform, "windows" | "macos") {
                        11
                    } else {
                        8
                    }
                );
            }
        }
    }

    #[test]
    fn unavailable_commands() {
        for (wide, open, key) in [
            (false, false, "more.openTabList"),
            (false, true, "more.closeTabList"),
            (true, true, "more.closeSidebar"),
        ] {
            let menus = chrome_menus(
                Locale::En,
                serde_json::from_value(json!({
                    "platform":"android","wide":wide,"sidebarOpen":open,"liftedOpen":open,
                    "sidebarCollapsible":false,"isPrivate":true,"canInstallPwa":true,"hasUrl":true
                }))
                .unwrap(),
            );
            assert_eq!(menus.more_menu[6].id, key);
            assert_eq!(menus.more_menu[6].enabled, !wide);
            assert!(!menus.page_menu[0].enabled);
            assert!(!menus.page_menu[6].visible);
            assert!(!menus.page_menu[7].enabled);
        }
    }
}
