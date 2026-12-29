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
    private var discovery: WKUserScript?
    private var inspected: [WKFrameInfo] = []

    public init(receive: @escaping @MainActor (WKFrameInfo, String) -> Void) {
        self.receive = receive
    }

    private weak var view: WKWebView?
    private static let source: Result<String, Error> = Result {
        let modules = try ["chobitsu", "RequestTimeRanges"].map { name in
            guard let file = Bundle.module.url(forResource: name, withExtension: "js") else {
                throw CocoaError(.fileNoSuchFile)
            }
            return try String(contentsOf: file, encoding: .utf8)
        }
        return """
            (() => {
              if (window.wedgedDetachInspector) return;
              ;\(modules[1])
              const post = packet => window.webkit?.messageHandlers?.wedgedInspector?.postMessage(packet);
              post(JSON.stringify({method:'Wedged.frame'}));
              const ready = () => post(JSON.stringify({method:'Wedged.ready'}));
              if (document.readyState === 'loading') addEventListener('DOMContentLoaded',ready,{once:true});
              else ready();
              function report(entry) {
                post(JSON.stringify({method:'Wedged.resourceTiming',params:{
                  name:entry.name.slice(0,2048),startTime:entry.startTime,duration:entry.duration,
                  phases:window.wedgedRanges(entry)}}));
              }
              const observer = new PerformanceObserver(list => list.getEntries().forEach(report));
              observer.observe({type:'resource',buffered:true});
              performance.getEntriesByType('navigation').forEach(report);
              let api;
              window.wedgedDetachInspector = () => {
                observer.disconnect();
                removeEventListener('DOMContentLoaded',ready);
                api?.setOnMessage(() => {});
                api?.sendRawMessage(JSON.stringify({id:-2,method:'Runtime.disable',params:{}}));
                delete window.wedgedDetachInspector;
              };
              // Chobitsu can throw on origins without storage. Keep frame discovery,
              // snapshots and network timing independent of its console hooks.
              try {
                if (!window.chobitsu) {
                  \(modules[0])
                }
                api = window.chobitsu;
                api.setOnMessage(post);
                api.sendRawMessage(JSON.stringify({id:-1,method:'Runtime.enable',params:{}}));
              } catch (error) {
                post(JSON.stringify({method:'Runtime.exceptionThrown',params:{args:String(error)}}));
              }
            })();
            """
    }

    public func attach(_ web: WKWebView) throws {
        detach()
        let source = try Self.source.get()
        let controller = web.configuration.userContentController
        let script = WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        self.script = script
        self.view = web
        self.controller = controller
        controller.add(self, name: Self.channel)
        controller.addUserScript(script)
        web.evaluateJavaScript(source, completionHandler: nil)
    }

    /// Discover subframes only when explicitly requested. Each frame sends
    /// a tiny registration, then only selected frames get the inspector.
    public func discoverFrames() {
        guard let controller, discovery == nil else { return }
        let source = """
            if (self !== top) webkit.messageHandlers.wedgedInspector.postMessage('{"method":"Wedged.subframe"}');
            """
        let registration = WKUserScript(source: source, injectionTime: .atDocumentEnd, forMainFrameOnly: false)
        discovery = registration
        controller.addUserScript(registration)
        view?.reload()
    }

    public func inspect(_ frame: WKFrameInfo) throws {
        guard !frame.isMainFrame, let view, view === frame.webView, discovery != nil,
            !inspected.contains(where: { $0 === frame }), inspected.count < 32
        else { return }
        inspected.append(frame)
        view.evaluateJavaScript(try Self.source.get(), in: frame, in: .page, completionHandler: nil)
    }

    public func userContentController(
        _ userContentController: WKUserContentController,
        didReceive message: WKScriptMessage
    ) {
        guard userContentController === controller, message.name == Self.channel, message.webView === view,
            message.frameInfo.isMainFrame || discovery != nil,
            let packet = message.body as? String
        else { return }
        if message.frameInfo.isMainFrame, packet == #"{"method":"Wedged.frame"}"# {
            inspected.removeAll()
        }
        receive(message.frameInfo, packet)
    }

    public func detach() {
        guard let controller, let script else { return }
        for frame in inspected {
            view?.evaluateJavaScript(
                "window.wedgedDetachInspector?.()", in: frame, in: .page, completionHandler: nil)
        }
        inspected.removeAll()
        view?.evaluateJavaScript("window.wedgedDetachInspector?.()", completionHandler: nil)
        view = nil
        controller.removeScriptMessageHandler(forName: Self.channel)
        let retained = controller.userScripts.filter { $0 !== script && $0 !== discovery }
        discovery = nil
        controller.removeAllUserScripts()
        for other in retained { controller.addUserScript(other) }
        self.controller = nil
        self.script = nil
    }
}
