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

    public var body: some View {
        let tls = error.domain == NSURLErrorDomain && (-1206 ... -1200).contains(error.code)
        VStack(spacing: 12) {
            Label(tls ? "Secure connection failed (TLS)" : "Couldn’t load page",
                  systemImage: tls ? "lock.trianglebadge.exclamationmark" : "exclamationmark.triangle")
                .font(.headline)
            Text(error.localizedDescription).multilineTextAlignment(.center)
            HStack {
                Button("Dismiss", action: dismiss)
                if recovery.canRetry {
                    Button("Retry") { recovery.retry() }.buttonStyle(.borderedProminent)
                }
            }
        }.padding(20).frame(maxWidth: 360).background(.regularMaterial, in: .rect(cornerRadius: 20))
    }
}
