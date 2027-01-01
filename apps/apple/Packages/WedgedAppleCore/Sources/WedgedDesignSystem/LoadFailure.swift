import SwiftUI
import WebKit
import WedgedCoreBridge

public struct LoadFailure: View {
    private let error: NSError
    private let recovery: NavigationRecovery
    private let dismiss: () -> Void

    public init(_ error: NSError, recovery: NavigationRecovery, dismiss: @escaping () -> Void) {
        self.error = error
        self.recovery = recovery
        self.dismiss = dismiss
    }

    private var detail: String {
        guard error.domain == NSURLErrorDomain else { return error.localizedDescription }
        switch error.code {
        case NSURLErrorTimedOut: return chromeText("error.timeout")
        case NSURLErrorNotConnectedToInternet: return chromeText("error.offline")
        default: return error.localizedDescription
        }
    }

    public var body: some View {
        let tls = error.domain == NSURLErrorDomain && (-1206 ... -1200).contains(error.code)
        VStack(spacing: 12) {
            Label(tls ? chromeText("error.certificate") : chromeText("error.title"),
                  systemImage: tls ? "lock.trianglebadge.exclamationmark" : "exclamationmark.triangle")
                .font(.headline)
            Text(detail).multilineTextAlignment(.center)
            HStack {
                Button(chromeText("common.dismiss"), action: dismiss)
                if recovery.canRetry {
                    Button(chromeText("common.retry")) { recovery.retry() }.buttonStyle(.borderedProminent)
                }
            }
        }.padding(20).frame(maxWidth: 360).background(.regularMaterial, in: .rect(cornerRadius: 20))
    }
}
