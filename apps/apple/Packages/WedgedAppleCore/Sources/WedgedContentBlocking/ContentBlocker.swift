import Foundation
import WebKit
import WedgedCoreBridge

@MainActor
public enum CosmeticScript {
    public static func make(host: String, filters: CosmeticFilterResult) throws -> WKUserScript {
        let css = filters.hideSelectors.map { "\($0) { display: none !important; }" }.joined(separator: "\n")
        let encoded = try JSONEncoder().encode([host.lowercased(), css])
        let source = """
            (() => {
              const [site, css] = \(String(decoding: encoded, as: UTF8.self));
              if (location.hostname.toLowerCase() !== site) return;
              function apply() {
                if (!css) return;
                const style = document.createElement('style');
                style.textContent = css;
                (document.head || document.documentElement).append(style);
              }
              if (document.documentElement) apply();
              else document.addEventListener('DOMContentLoaded', apply, {once: true});
              \(filters.injectedScript)
            })();
            """
        return WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: false)
    }
}

/// One manager per profile, one user content controller per view. Call attach
/// before each navigation and reload when changing policy on a running page
/// to discard scriptlet side effects from the previous document.
@MainActor
public final class ContentBlocker {
    private final class Attachment {
        weak var controller: WKUserContentController?
        let host: String
        let script: WKUserScript?
        let policyChanged: @MainActor () -> Void
        var active = false

        init(
            _ controller: WKUserContentController, host: String, script: WKUserScript?,
            policyChanged: @escaping @MainActor () -> Void
        ) {
            self.controller = controller
            self.host = host
            self.script = script
            self.policyChanged = policyChanged
        }
    }

    private let store: WKContentRuleListStore
    private let profileID: String
    private var lists: [WKContentRuleList] = []
    private var attachments: [ObjectIdentifier: Attachment] = [:]
    private var syncGeneration = UUID()
    private var pending: UUID?

    public func sync(from browser: BrowserStore) async throws {
        let generation = UUID()
        syncGeneration = generation
        pending = nil
        let export = try await browser.exportSafariContentBlockerBatches()
        guard generation == syncGeneration else { return }
        if revision != export.revision {
            try await replace(revision: export.revision, batches: export.batches)
        }
        guard generation == syncGeneration else { return }
        allowlist = Set(export.allowlist.map { $0.lowercased() })
        enabled = export.enabled
        refresh()
    }

    public private(set) var revision: String?
    public private(set) var enabled = true
    public private(set) var allowlist: Set<String> = []

    public init(profileID: String, store: WKContentRuleListStore = .default()) {
        self.profileID = profileID
        self.store = store
    }

    public func attach(
        _ controller: WKUserContentController, host: String, filters: CosmeticFilterResult?,
        policyChanged: @escaping @MainActor () -> Void = {}
    ) throws {
        let script = try filters.map { try CosmeticScript.make(host: host, filters: $0) }
        detach(controller)
        let binding = Attachment(controller, host: host.lowercased(), script: script, policyChanged: policyChanged)
        attachments[ObjectIdentifier(controller)] = binding
        apply(binding)
    }

    public func detach(_ controller: WKUserContentController) {
        if let binding = attachments.removeValue(forKey: ObjectIdentifier(controller)) {
            deactivate(binding)
        }
    }

    public func setEnabled(_ value: Bool) {
        enabled = value
        refresh()
    }

    public func setAllowlisted(_ value: Bool, host: String) {
        if value { allowlist.insert(host.lowercased()) } else { allowlist.remove(host.lowercased()) }
        refresh()
    }

    /// Compile into unique slots. Never expose a partial or superseded batch.
    public func replace(revision: String, batches: [String]) async throws {
        let generation = UUID()
        pending = generation
        var compiled: [WKContentRuleList] = []
        do {
            for (index, json) in batches.enumerated() {
                let id = "\(profileID)-\(generation)-\(index)"
                let list = try await store.compileContentRuleList(forIdentifier: id, encodedContentRuleList: json)
                guard let list else { throw CocoaError(.coderInvalidValue) }
                compiled.append(list)
                guard pending == generation else { throw CancellationError() }
                try Task.checkCancellation()
            }
            try Task.checkCancellation()
        } catch {
            await discard(compiled)
            throw error
        }
        let previous = lists
        for binding in attachments.values where binding.active {
            for list in previous { binding.controller?.remove(list) }
            for list in compiled { binding.controller?.add(list) }
        }
        lists = compiled
        self.revision = revision
        await discard(previous)
    }

    private func discard(_ stale: [WKContentRuleList]) async {
        for list in stale { try? await store.removeContentRuleList(forIdentifier: list.identifier) }
    }

    private func refresh() {
        attachments = attachments.filter { $0.value.controller != nil }
        for binding in attachments.values {
            let wasActive = binding.active
            apply(binding)
            if wasActive != binding.active { binding.policyChanged() }
        }
    }

    private func apply(_ binding: Attachment) {
        guard enabled, !allowlist.contains(binding.host) else {
            deactivate(binding)
            return
        }
        guard let controller = binding.controller, !binding.active else { return }
        for list in lists { controller.add(list) }
        if let script = binding.script { controller.addUserScript(script) }
        binding.active = true
    }

    private func deactivate(_ binding: Attachment) {
        guard let controller = binding.controller, binding.active else { return }
        for list in lists { controller.remove(list) }
        // WebKit only exposes bulk script removal. Preserve unrelated scripts in order.
        if let script = binding.script {
            let others = controller.userScripts.filter { $0 !== script }
            controller.removeAllUserScripts()
            others.forEach { controller.addUserScript($0) }
        }
        binding.active = false
    }
}
