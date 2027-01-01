import SwiftUI
import WedgedCoreBridge

#if (STORE_BUILD && !STORE_COMPLIANT) || (DIRECT_DIST && STORE_COMPLIANT) || (!DIRECT_DIST && !STORE_COMPLIANT)
    #error("Select exactly one distribution track")
#endif
#if STORE_BUILD
    private typealias RequiredStoreBindings = WedgedCoreBridge.StoreCompliantBindings
#endif

@main
struct WedgediOSApp: App {
    #if WEDGED_SMOKE
        init() {
            if CommandLine.arguments.contains("--wedged-chrome") {
                let path = URL.temporaryDirectory.appending(path: UUID().uuidString + "/profile.sqlite")
                setenv("WEDGED_DB_PATH", path.path, 1)
            }
        }
    #endif

    var body: some Scene {
        WindowGroup("Wedged") { BrowserScene() }
    }
}

private struct BrowserScene: View {
    @State private var browser = BrowserController()
    @Environment(\.scenePhase) private var phase
    var body: some View {
        BrowserRoot(controller: browser)
            .ignoresSafeArea(.all)
            .onOpenURL { browser.route($0) }
            .onChange(of: phase) { _, value in
                if value == .background { browser.background() }
                if value == .active { browser.foreground() }
            }
    }
}

private struct BrowserRoot: UIViewControllerRepresentable {
    let controller: BrowserController
    func makeUIViewController(context: Context) -> BrowserController { controller }
    func updateUIViewController(_ controller: BrowserController, context: Context) {}
    static func dismantleUIViewController(_ controller: BrowserController, coordinator: ()) { controller.close() }
}
