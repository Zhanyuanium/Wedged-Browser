import Foundation
import Testing
import WebKit
import WedgedContentBlocking
import WedgedCoreBridge

@MainActor @Test func atomicReplacementAndPolicy() async throws {
    let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: folder) }
    let manager = ContentBlocker(profileID: "test", store: WKContentRuleListStore(url: folder))
    let controller = WKUserContentController()
    controller.addUserScript(
        WKUserScript(source: "void 0", injectionTime: .atDocumentStart, forMainFrameOnly: true))
    let filters = CosmeticFilterResult(hideSelectors: [".ad", "[title='quote']"], injectedScript: "void 1")
    var changes = 0
    try manager.attach(controller, host: "example.org", filters: filters) { changes += 1 }
    let valid = #"[{"trigger":{"url-filter":"ads"},"action":{"type":"block"}}]"#
    try await manager.replace(revision: "A", batches: [valid])
    do {
        try await manager.replace(revision: "B", batches: [valid, "invalid"])
        Issue.record("Invalid rules compiled")
    } catch {
        #expect(manager.revision == "A")
    }
    manager.setAllowlisted(true, host: "sub.example.org")
    #expect(changes == 0)
    manager.setAllowlisted(true, host: "EXAMPLE.ORG")
    #expect(controller.userScripts.map(\.source) == ["void 0"])
    manager.setAllowlisted(false, host: "example.org")
    #expect(controller.userScripts.count == 2)
    manager.setEnabled(false)
    #expect(controller.userScripts.map(\.source) == ["void 0"])
    manager.setEnabled(true)
    #expect(changes == 4)
    #expect(controller.userScripts.count == 2)
    manager.detach(controller)
    #expect(controller.userScripts.map(\.source) == ["void 0"])
}
