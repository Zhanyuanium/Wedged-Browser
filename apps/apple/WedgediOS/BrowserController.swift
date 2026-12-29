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

@MainActor
final class BrowserController: UIViewController {
    var store: BrowserStore { pool.store }
    let pool: SurfacePool
    let chrome = PanelState()
    let bar = BarContainer()
    let backgroundView = UIBackgroundExtensionView()
    let blur = UIVisualEffectView(effect: UIBlurEffect(style: .systemChromeMaterial))
    let gradient = CAGradientLayer()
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
    var keyboardTop: CGFloat?
    var project: LocalProject?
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
        return view.bounds.intersection(view.convert(window.safeAreaLayoutGuide.layoutFrame, from: window))
    }
    var active: Surface? { pool.current }
    var exposed: Bool { wide ? sidebar : drawer.progress > 0 }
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
        backgroundView.automaticallyPlacesContentView = false
        backgroundView.contentView = pool
        view.addSubview(backgroundView)
        blur.isUserInteractionEnabled = false
        gradient.colors = [UIColor.black.cgColor, UIColor.black.cgColor, UIColor.clear.cgColor]
        gradient.locations = [0, 0.45, 1]
        blur.layer.mask = gradient
        view.addSubview(blur)
        view.addSubview(bar)
        let current = UIHostingController(rootView: MobileChrome(state: chrome))
        mount(current, in: bar)
        current.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        bar.accepts = { [weak self] point in self?.chrome.hits(point) == true }
        banner.configuration = .prominentGlass()
        banner.isHidden = true
        banner.addAction(
            UIAction { [weak self] _ in
                if self?.workspace != nil { self?.exitWorkspace() } else { self?.pick(.folder) }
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
        project?.resume(in: self)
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
        backgroundView.frame = view.bounds
        blur.frame = CGRect(x: 0, y: 0, width: view.bounds.width, height: safe.minY + 20)
        gradient.frame = blur.bounds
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
        blur.isHidden = hidden
        chrome.focused = editingAddress
        chrome.wide = wide
        chrome.bounds = view.bounds
        chrome.safe = safe
        chrome.open = wide ? (sidebar ? 1 : 0) : drawer.progress
        chrome.keyboard = keyboardTop
        if let scene = view.window?.windowScene, let status = scene.statusBarManager?.statusBarFrame {
            chrome.status = view.convert(status, from: scene.effectiveGeometry.coordinateSpace)
        }
        let left = wide && sidebar && !hidden ? chrome.layout.panel.maxX + 8 : safe.minX
        let frame = CGRect(x: left, y: 0, width: max(1, safe.maxX - left), height: view.bounds.height)
        if pool.frame != frame { pool.frame = frame }
        clearance()
    }

    func clearance() {
        guard !drawer.tracking && !drawer.flying && !pool.tracking && !pool.keyboardAnimating else { return }
        let covered = workspace == nil && !(wide && sidebar)
        let mini = chrome.layout.minimized >= 0.5
        let top: CGFloat = covered && chrome.top ? (mini ? 38 : 60) : 0
        let hasBottom = !chrome.top || chrome.layout.sideStrip == nil
        let bottom: CGFloat = covered && hasBottom ? (mini ? (chrome.top ? 0 : 38) : 60) : 0
        let insets = UIEdgeInsets(
            top: safe.minY + top, left: 0, bottom: view.bounds.maxY - safe.maxY + bottom, right: 0)
        for surface in pool.live.values where surface.web.obscuredContentInsets != insets {
            // WebKit moves fixed/sticky content with obscuredContentInsets.
            // The scroll view uses .never, so also make both document edges
            // reachable without moving a reader who is already mid-page.
            let scroll = surface.web.scrollView
            let atTop = abs(scroll.contentOffset.y + scroll.adjustedContentInset.top) < 1
            surface.web.obscuredContentInsets = insets
            scroll.contentInset = insets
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
        project?.suspend()
        pool.background(until: deadline)
    }

    @objc func foreground() {
        guard isBackground else { return }
        isBackground = false
        Task {
            await pool.foreground()
            guard ready, !isBackground else { return }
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
        project?.suspend()
        pool.close()
    }
}
