public enum AddressPreference: String, Sendable {
    case style = "address_bar.style"
    case position = "address_bar.position"

    public func label(_ value: String) -> String {
        switch value {
        case "independent": "Independent"
        case "integrated": "Integrated into Tab"
        case "top": "Top"
        case "bottom": "Bottom"
        default: value
        }
    }
}

extension BrowserViewModel {
    public static let newTabSlot = "wedged:new-tab"
    public var swipeIDs: [String] {
        guard let space = selectedSpace else { return [] }
        return space.pinnedTabs.filter { $0.id == activeTabId }.map(\.id)
            + space.treeTabs.map(\.id) + [Self.newTabSlot]
    }
}
