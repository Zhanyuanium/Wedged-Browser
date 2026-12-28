import WebKit

/// Maintain these objects by stable ID alongside the host's persistent view pool.
@MainActor
public final class ExtensionTab: NSObject, WKWebExtensionTab {
    public let id: String
    public weak var view: WKWebView?
    fileprivate weak var owner: ExtensionWindow?

    public init(id: String, view: WKWebView?) {
        self.id = id
        self.view = view
    }

    public func window(for context: WKWebExtensionContext) -> (any WKWebExtensionWindow)? { owner }
    public func webView(for context: WKWebExtensionContext) -> WKWebView? { view }
    public func url(for context: WKWebExtensionContext) -> URL? { view?.url }
    public func title(for context: WKWebExtensionContext) -> String? { view?.title }
}

@MainActor
public final class ExtensionWindow: NSObject, WKWebExtensionWindow {
    public var contentTabs: [ExtensionTab] = [] {
        didSet {
            for tab in oldValue where tab.owner === self { tab.owner = nil }
            for tab in contentTabs { tab.owner = self }
        }
    }
    public var activeTabID: String?
    public var privateBrowsing = false

    public func tabs(for context: WKWebExtensionContext) -> [any WKWebExtensionTab] { contentTabs }

    public func activeTab(for context: WKWebExtensionContext) -> (any WKWebExtensionTab)? {
        contentTabs.first { $0.id == activeTabID }
    }

    public func isPrivate(for context: WKWebExtensionContext) -> Bool { privateBrowsing }
}

@MainActor
public final class ExtensionHost: NSObject, WKWebExtensionControllerDelegate {
    public var windows: [ExtensionWindow] = []
    public weak var focused: ExtensionWindow?
    private let present: @MainActor (WKWebExtension.Action, WKWebExtensionContext) async throws -> Void

    public init(present: @escaping @MainActor (WKWebExtension.Action, WKWebExtensionContext) async throws -> Void)
    {
        self.present = present
    }

    public func webExtensionController(
        _ controller: WKWebExtensionController, openWindowsFor context: WKWebExtensionContext
    ) -> [any WKWebExtensionWindow] { windows }

    public func webExtensionController(
        _ controller: WKWebExtensionController, focusedWindowFor context: WKWebExtensionContext
    ) -> (any WKWebExtensionWindow)? { focused }

    public func webExtensionController(
        _ controller: WKWebExtensionController, presentActionPopup action: WKWebExtension.Action,
        for context: WKWebExtensionContext
    ) async throws {
        // Present outside the content tab registry so popup focus never becomes the active tab.
        try await present(action, context)
    }
}

/// Each inspected view uses its own controller. Treat all page messages as
/// untrusted data. Only the bundled frontend may send commands to a frame.
@MainActor
public final class ChobitsuBridge: NSObject, WKScriptMessageHandler {
    private static let channel = "wedgedInspector"
    private let receive: @MainActor (WKFrameInfo, String) -> Void
    private weak var controller: WKUserContentController?
    private var script: WKUserScript?

    public init(receive: @escaping @MainActor (WKFrameInfo, String) -> Void) {
        self.receive = receive
    }

    public func install(on controller: WKUserContentController, bundledSource: String) {
        detach()
        let source = """
            \(bundledSource)
            ;(() => {
              const post = value => window.webkit.messageHandlers.\(Self.channel).postMessage(value);
              window.chobitsu.setOnMessage(message => post(message));
              new PerformanceObserver(list => {
                for (const entry of list.getEntries()) {
                  post(JSON.stringify({method:'Wedged.resourceTiming',params:entry.toJSON()}));
                }
              }).observe({type:'resource', buffered:true});
            })();
            """
        let script = WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: false)
        self.script = script
        self.controller = controller
        controller.add(self, name: Self.channel)
        controller.addUserScript(script)
    }

    public func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        guard userContentController === controller, message.name == Self.channel,
            let packet = message.body as? String
        else { return }
        receive(message.frameInfo, packet)
    }

    public func send(_ packet: String, to frame: WKFrameInfo, in view: WKWebView) async throws {
        guard view.configuration.userContentController === controller, frame.webView === view else {
            throw URLError(.badURL)
        }
        _ = try await view.callAsyncJavaScript(
            "window.chobitsu.sendRawMessage(packet)",
            arguments: ["packet": packet], in: frame, contentWorld: .page)
    }

    public func detach() {
        guard let controller, let script else { return }
        controller.removeScriptMessageHandler(forName: Self.channel)
        let retained = controller.userScripts.filter { $0 !== script }
        controller.removeAllUserScripts()
        for other in retained { controller.addUserScript(other) }
        self.controller = nil
        self.script = nil
    }
}
