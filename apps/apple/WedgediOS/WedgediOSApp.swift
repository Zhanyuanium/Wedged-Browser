import SwiftUI

#if (DIRECT_DIST && STORE_COMPLIANT) || (!DIRECT_DIST && !STORE_COMPLIANT)
#error("Select exactly one distribution track")
#endif

@main
struct WedgediOSApp: App {
    var body: some Scene {
        WindowGroup("Wedged") {
            Text("Wedged")
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }
}
