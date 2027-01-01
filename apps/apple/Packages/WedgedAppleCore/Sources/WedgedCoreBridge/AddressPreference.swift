public enum AddressPreference: String, Sendable {
    case style = "address_bar.style"
    case position = "address_bar.position"

}

extension BrowserViewModel {
    public static let newTabSlot = "wedged:new-tab"
    public var swipeIDs: [String] {
        guard let space = selectedSpace else { return [] }
        return space.pinnedTabs.filter { $0.id == activeTabId }.map(\.id)
            + space.treeTabs.map(\.id) + [Self.newTabSlot]
    }
}
