import SwiftUI
import WebKit
import WedgedCoreBridge
import WedgedDesignSystem
import WedgedMotion

@MainActor final class FrameDriver: NSObject {
    weak var owner: BrowserController?
    @objc func step(_ link: CADisplayLink) {
        guard let owner else {
            link.invalidate()
            return
        }
        owner.frame(link)
    }
}

// The mirrored edge belongs to the stage. Inside the real page bypass
// the extension's decorative hosting view so WebKit and Retry receive taps.
final class PageExtension: UIBackgroundExtensionView {
    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        guard let contentView, bounds.contains(point) else { return nil }
        return contentView.hitTest(contentView.convert(point, from: self), with: event) ?? self
    }
}

@MainActor
final class BrowserController: UIViewController {
    var store: BrowserStore { pool.store }
    let pool: SurfacePool
    let chrome = PanelState()
    let bar = BarContainer()
    private let pageExtension = PageExtension()
    private var previousWidthClass: Bool?
    let banner = UIButton(type: .system)
    let driver = FrameDriver()
    let link: CADisplayLink
    var tabPager: Pager?
    var spacePager: Pager?
    var drawer = DrawerMotion()
    var sidebar = true
    var editingAddress = false
    var draft = ""
    var grab: Grab?
    var source = PagingInput.touch
    private var geometryObservation: NSKeyValueObservation?
    var keyboardTop: CGFloat?
    var pickerPurpose = PickerPurpose.file
    var workspace: URL?
    var ready = false
    var incoming: URL?
    var inspectorPane: InspectorController?
    var isBackground = false
    var wide: Bool { view.bounds.width >= 740 }
    var isPrivate: Bool { pool.profile.isPrivate }
    var safe: CGRect {
        // SwiftUI may extend the representable through the container safe area.
        guard let window = view.window else { return view.safeAreaLayoutGuide.layoutFrame }
        let frame = view.bounds.intersection(view.convert(window.safeAreaLayoutGuide.layoutFrame, from: window))
        guard view.traitCollection.userInterfaceIdiom == .phone,
              let orientation = window.windowScene?.effectiveGeometry.interfaceOrientation,
              orientation.isLandscape else { return frame }
        // UIInterfaceOrientation is opposite the physical device rotation.
        return PanelLayout.phoneSafeArea(frame, in: view.bounds, cameraOnLeft: orientation == .landscapeRight)
    }
    var active: Surface? { pool.current }
    var docked: Bool { wide && sidebar }
    var exposed: Bool { docked || drawer.progress > 0 }
    var busy: Bool { pool.tracking || spacePager?.flying == true || spacePager?.input != nil }
    var travel: CGFloat { chrome.layout.travel }

    init(profile: Profile = .primary) {
        pool = SurfacePool(profile: profile)
        link = CADisplayLink(target: driver, selector: #selector(FrameDriver.step))
        super.init(nibName: nil, bundle: nil)
        driver.owner = self
        pool.host = self
        configureExtensions()
        chrome.actions = self
    }

    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        pageExtension.automaticallyPlacesContentView = false
        pageExtension.contentView = pool
        view.addSubview(pageExtension)
        view.addSubview(bar)
        let current = UIHostingController(rootView: MobileChrome(state: chrome))
        mount(current, in: bar)
        current.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        bar.accepts = { [weak self] point in self?.chrome.hits(point) == true }
        banner.configuration = .prominentGlass()
        banner.isHidden = true
        banner.addAction(
            UIAction { [weak self] _ in
                self?.exitWorkspace()
            }, for: .touchUpInside)
        view.addSubview(banner)
        installInput()
        if workspace == nil {
            addKeyCommand(UIKeyCommand(input: "l", modifierFlags: .command, action: #selector(focusAddress)))
        }
        installWorkspaceExit()
        link.preferredFrameRateRange = .init(minimum: 60, maximum: 120, preferred: 120)
        link.isPaused = true
        link.add(to: .main, forMode: .common)
        let center = NotificationCenter.default
        center.addObserver(
            self, selector: #selector(keyboard(_:)), name: UIResponder.keyboardWillChangeFrameNotification,
            object: nil)
        center.addObserver(
            self, selector: #selector(keyboardDone), name: UIResponder.keyboardDidChangeFrameNotification,
            object: nil)
        center.addObserver(
            self, selector: #selector(background), name: UIApplication.didEnterBackgroundNotification, object: nil)
        center.addObserver(
            self, selector: #selector(foreground), name: UIApplication.willEnterForegroundNotification, object: nil
        )
    }

    func mount<Content: View>(_ child: UIHostingController<Content>, in parent: UIView) {
        addChild(child)
        child.safeAreaRegions = []
        child.view.backgroundColor = .clear
        child.view.frame = parent.bounds
        parent.addSubview(child.view)
        child.didMove(toParent: self)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        // A 180° rotation changes the cutout side without resizing the view.
        geometryObservation = view.window?.windowScene?.observe(\.effectiveGeometry) { [weak self] _, _ in
            Task { @MainActor in self?.view.setNeedsLayout() }
        }
        guard !ready else { return }
        ready = true
        Task {
            await startProfile()
            #if WEDGED_SMOKE && targetEnvironment(simulator)
                await PersistenceSmoke.runIfRequested(self)
            #endif
            LaunchRequests.shared.deliver(to: self)
        }
    }

    private func startProfile() async {
        guard !isBackground else { return }
        await send(.refresh)
        if let incoming {
            self.incoming = nil
            route(incoming)
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if previousWidthClass != wide {
            previousWidthClass = wide
            drawer = .init()
            bindSpaces()
        }
        pageExtension.frame = view.bounds
        bar.bounds = view.bounds
        bar.center = CGPoint(x: view.bounds.midX, y: view.bounds.midY)
        banner.frame = CGRect(x: safe.minX + 28, y: safe.minY + 8, width: safe.width - 56, height: 50)
        positionChrome()
        positionPages()
        inspectorPane?.layout()
    }

    func positionChrome() {
        guard safe.width > 80, safe.height > 120 else { return }
        let hidden = workspace != nil
        bar.isHidden = hidden
        chrome.focused = editingAddress
        chrome.bounds = view.bounds
        chrome.safe = safe
        chrome.sync(wide: wide, sidebar: sidebar, lift: drawer.progress, expansion: drawer.expansion * travel)
        if chrome.moving { wake() }
        chrome.keyboard = keyboardTop
        let scene = view.window?.windowScene
        let statusVisible = scene?.statusBarManager?.isStatusBarHidden == false
        if statusVisible, let scene, let status = scene.statusBarManager?.statusBarFrame {
            chrome.status = view.convert(status, from: scene.effectiveGeometry.coordinateSpace)
        } else {
            chrome.status = .zero
        }
        let extend = chrome.layout.sideStrip != nil
        let left = docked && !hidden ? safe.minX + min(chrome.width, safe.width - 70) + 16
            : (extend ? view.bounds.minX : safe.minX)
        let right = extend ? view.bounds.maxX : safe.maxX
        // Only the sidebar extends beyond the page. Keep the live viewport
        // under the status bar so UIKit never reflects its top edge.
        let frame = CGRect(x: left, y: 0, width: max(1, right - left), height: view.bounds.height)
        if pool.frame != frame { pool.frame = frame }
        clearance()
    }

    func clearance() {
        guard !chrome.moving && !drawer.tracking && !drawer.flying && !pool.tracking && !pool.keyboardAnimating else { return }
        let covered = workspace == nil && !docked
        let layout = chrome.layout
        let top: CGFloat = covered ? layout.webTop : 0
        let bottom: CGFloat = covered ? layout.webBottom : 0
        let insets = UIEdgeInsets(
            top: safe.minY + top, left: max(0, safe.minX - pool.frame.minX),
            bottom: view.bounds.maxY - safe.maxY + bottom, right: max(0, pool.frame.maxX - safe.maxX))
        let showTop = workspace == nil && chrome.status.height > 0 && view.bounds.height > view.bounds.width
        for surface in pool.live.values {
            surface.statusBackdrop.place(over: surface.web, height: showTop ? safe.minY : 0)
            guard surface.web.obscuredContentInsets != insets else { continue }
            // WebKit moves fixed/sticky content with obscuredContentInsets.
            // The scroll view uses .never, so also make both document edges
            // reachable without moving a reader who is already mid-page.
            let scroll = surface.web.scrollView
            let atLeft = abs(scroll.contentOffset.x + scroll.adjustedContentInset.left) < 1
            let atTop = abs(scroll.contentOffset.y + scroll.adjustedContentInset.top) < 1
            surface.web.obscuredContentInsets = insets
            scroll.contentInset = insets
            if atLeft { scroll.contentOffset.x = -insets.left }
            if atTop { scroll.contentOffset.y = -insets.top }
        }
    }

    @objc private func focusAddress() { handle(.focus) }

    @objc func keyboard(_ note: Notification) {
        guard let rect = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect,
            let screen = view.window?.screen
        else { return }
        pool.keyboardAnimating = true
        let frame = view.convert(rect, from: screen.coordinateSpace)
        keyboardTop = frame.maxY >= view.bounds.maxY && frame.minY < safe.maxY ? frame.minY : nil
        positionChrome()
    }
    @objc func keyboardDone() {
        pool.keyboardAnimating = false
        clearance()
    }

    @objc func background() {
        guard !isBackground else { return }
        let deadline = ContinuousClock.now.advanced(by: .milliseconds(500))
        grab = nil
        spacePager = nil
        chrome.spaces = nil
        drawer = .init()
        for page in pool.live.values { page.recovery.pause() }
        if pool.tracking {
            pool.finishTracking()
            chrome.tabs = nil
            if let model = store.model, let id = model.activeTabId {
                tabPager = Pager(scope: .tabs, ids: model.swipeIDs, selected: id)
            }
            refreshChrome()
        }
        isBackground = true
        link.isPaused = true
        pool.background(until: deadline)
    }

    @objc func foreground() {
        guard isBackground else { return }
        isBackground = false
        Task {
            await pool.foreground()
            guard ready, !isBackground else { return }
            for page in pool.live.values { page.recovery.resume(visible: active === page) }
            await startProfile()
            wake()
        }
    }

    override func didReceiveMemoryWarning() {
        super.didReceiveMemoryWarning()
        pool.trimForPressure()
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || isMovingFromParent { close() }
    }

    func close() {
        closeInspector()
        link.invalidate()
        pool.close()
    }
}
