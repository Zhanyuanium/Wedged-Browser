import Foundation

public enum TabAction: Sendable {
    case command(BrowserCommand)
    case inspect(String)
    case suspend(String)
    case close(String)

    public init?(_ item: ContextMenuItem, tab: TabNodeSnapshot) {
        guard item.isEnabled, !item.isSeparator else { return nil }
        switch item.actionId {
        case "tab.pin": self = .command(.togglePinTab(tab.id))
        case "tab.duplicate":
            self = .command(
                .openTab(
                    url: tab.url, spaceId: tab.spaceId, parentTabId: tab.parentTabId,
                    activate: true, pinned: false))
        case "tab.suspend": self = .suspend(tab.id)
        case "tab.devtools": self = .inspect(tab.id)
        case "tab.close": self = .close(tab.id)
        default:
            let prefix = "tab.move:"
            guard item.actionId.hasPrefix(prefix), item.actionId.count > prefix.count else { return nil }
            self = .command(
                .moveTab(
                    id: tab.id, spaceId: String(item.actionId.dropFirst(prefix.count)),
                    parentTabId: nil, index: .max))
        }
    }
}
