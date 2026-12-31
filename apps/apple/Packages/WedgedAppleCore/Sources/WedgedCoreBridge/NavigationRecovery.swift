import OSLog
import WebKit

/// Owns one main-frame load. Never replay a form, a privileged file request,
/// or a certificate failure. A user retry starts a fresh navigation.
@MainActor
public final class NavigationRecovery {
    private struct ContentTerminated: LocalizedError {
        var errorDescription: String? {
            "The web content process stopped. The page could not be restored automatically."
        }
    }

    private static let log = Logger(subsystem: "app.doubao.wedged", category: "Navigation")
    private weak var web: WKWebView?
    private var pending: URL?
    private var committed: URL?
    private var retryURL: URL?
    private var retried = false
    private var timer: Task<Void, Never>?
    private var probe: Task<Void, Never>?
    private var suspended = false
    private var interrupted = false
    private var provisional = false
    public var present: ((NSError?) -> Void)?
    public var hasPendingLoad: Bool { pending != nil }
    public var canRetry: Bool { retryURL != nil }

    public init(_ web: WKWebView) { self.web = web }

    public static func transient(_ error: NSError) -> Bool {
        guard error.domain == NSURLErrorDomain else { return false }
        switch error.code {
        case NSURLErrorNetworkConnectionLost, NSURLErrorTimedOut, NSURLErrorNotConnectedToInternet,
             NSURLErrorCannotFindHost, NSURLErrorCannotConnectToHost, NSURLErrorDNSLookupFailed:
            return true
        case NSURLErrorSecureConnectionFailed:
            let cause = error.userInfo[NSUnderlyingErrorKey] as? NSError
            return cause?.domain == NSOSStatusErrorDomain && cause?.code == Int(errSSLClosedNoNotify)
        default: return false
        }
    }

    public func load(_ url: URL) {
        retried = false
        start(url)
    }

    private func start(_ url: URL) {
        let request = URLRequest(url: url)
        allow(request)
        web?.load(request)
    }

    public func allow(_ request: URLRequest) {
        probe?.cancel()
        timer?.cancel()
        retryURL = nil
        present?(nil)
        let url = request.url
        if pending != url { retried = false }
        provisional = true
        pending = request.httpMethod == "GET" && url?.isWebPage == true ? url : nil
        interrupted = false
        arm()
    }

    // Cover the interval before WebKit starts a provisional navigation too.
    private func arm() {
        guard !suspended, pending != nil else { return }
        timer = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(25)) } catch { return }
            guard let self else { return }
            web?.stopLoading()
            fail(URLError(.timedOut))
        }
    }

    public func commit() {
        timer?.cancel()
        provisional = false
        committed = pending == nil ? nil : web?.url
        pending = nil
        retryURL = nil
        present?(nil)
    }

    public func finish() {
        provisional = false
        timer?.cancel()
        pending = nil
        retried = false
    }

    public func fail(_ error: Error) {
        timer?.cancel()
        let ns = error as NSError
        Self.log.error("Main frame failed: \(ns.domain, privacy: .public) \(ns.code), retried=\(self.retried)")
        if let url = pending, !retried, Self.transient(ns) {
            guard !suspended else { interrupted = true; return }
            retried = true
            timer = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
                self?.start(url)
            }
            return
        }
        retryURL = provisional ? pending : committed
        provisional = false
        pending = nil
        present?(ns)
    }

    public func retry() {
        if let retryURL { load(retryURL) }
    }

    public func terminated() {
        probe?.cancel()
        timer?.cancel()
        Self.log.error("Web content process terminated")
        guard provisional || committed != nil || web?.url != nil else { return }
        interrupted = true
        if !suspended { recover() }
    }

    private func recover() {
        interrupted = false
        if web?.url?.isFileURL == true, !provisional, !retried {
            retried = true
            web?.reload()
            return
        }
        if !provisional { pending = committed }
        guard !retried, let url = pending else {
            fail(ContentTerminated())
            return
        }
        retried = true
        start(url)
    }

    public func pause() {
        suspended = true
        timer?.cancel()
        probe?.cancel()
    }

    public func resume(visible: Bool) {
        suspended = false
        if interrupted || pending != nil {
            recover()
        } else if visible, committed != nil, retryURL == nil, let web, !web.isLoading {
            // Probe only on resume. Do not reload a healthy page or lose its form state.
            probe?.cancel()
            probe = Task { [weak self] in
                do { try await Task.sleep(for: .seconds(5)) } catch { return }
                self?.recover()
            }
            let check = probe
            web.evaluateJavaScript("1", in: nil, in: .defaultClient) { [weak self] result in
                guard check?.isCancelled == false else { return }
                check?.cancel()
                if case .failure = result { self?.recover() }
            }
        }
    }
}
