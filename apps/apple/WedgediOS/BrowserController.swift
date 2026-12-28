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
    let chrome = Chrome()
    let bar = BarContainer()
    private let focusTarget = UIButton()
    private var previousWidthClass: Bool?
    let panels = UIView()
    let trigger = UIButton(type: .system)
    let dismissOverlay = UIButton()
    let banner = UIButton(type: .system)
    let driver = FrameDriver()
    let link: CADisplayLink
    let neighbors = [-1, 1].map { _ in UIHostingController(rootView: Neighbor(text: "")) }
    var spaceViews: [UIHostingController<SpacePanel>] = []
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
    var pickerPurpose = PickerPurpose.folder
    var pendingFile: URL?
    var workspace: URL?
    var ready = false
    var incoming: URL?
    var inspectorPane: InspectorController?
    var isBackground = false
    var wide: Bool { view.bounds.width >= 740 }
    var isPrivate: Bool { pool.profile.isPrivate }
    var safe: CGRect { view.safeAreaLayoutGuide.layoutFrame }
    var active: Surface? { pool.current }
    var exposed: Bool { wide ? sidebar : drawer.progress > 0 }
    var busy: Bool { pool.tracking || spacePager?.flying == true || spacePager?.input != nil }
    var panelFrame: CGRect {
        if wide {
            return CGRect(x: safe.minX + 12, y: safe.minY + 8, width: 336, height: max(160, safe.height - 16))
        }
        let height = min(580, safe.height * 0.82)
        return CGRect(x: safe.minX + 24, y: safe.maxY - height - 8, width: max(1, safe.width - 48), height: height)
    }
    var barFrame: CGRect {
        let width = min(520, safe.width - 52)
        return CGRect(x: safe.midX - width / 2, y: safe.maxY - 66, width: max(1, width), height: 54)
    }
    var rowFrame: CGRect {
        CGRect(x: panelFrame.minX + 12, y: panelFrame.minY + 58, width: panelFrame.width - 24, height: 48)
    }
    var travel: CGFloat { max(1, barFrame.midY - rowFrame.midY) }

    init(profile: Profile = .standard) {
        pool = SurfacePool(profile: profile)
        link = CADisplayLink(target: driver, selector: #selector(FrameDriver.step))
        super.init(nibName: nil, bundle: nil)
        driver.owner = self
        pool.host = self
        pool.extensions.owner = self
        chrome.owner = self
    }

    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        view.addSubview(pool)
        view.addSubview(dismissOverlay)
        dismissOverlay.addAction(UIAction { [weak self] _ in self?.dismissChrome() }, for: .touchUpInside)
        panels.clipsToBounds = true
        view.addSubview(panels)
        view.addSubview(bar)
        let current = UIHostingController(rootView: CurrentBar(model: chrome))
        mount(current, in: bar)
        current.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        // Intercept contact before UITextField starts its long-press selection.
        focusTarget.isAccessibilityElement = false
        focusTarget.addAction(UIAction { [weak self] _ in self?.handle(.focus) }, for: .touchUpInside)
        bar.addSubview(focusTarget)
        bar.accepts = { [weak self] point in self?.acceptsBar(point) == true }
        for neighbor in neighbors {
            mount(neighbor, in: view)
            neighbor.view.isHidden = true
            neighbor.view.isUserInteractionEnabled = false
        }
        trigger.configuration = .glass()
        trigger.setImage(UIImage(systemName: "sidebar.left"), for: .normal)
        trigger.accessibilityLabel = "Show sidebar"
        trigger.addAction(UIAction { [weak self] _ in self?.togglePanel() }, for: .touchUpInside)
        view.addSubview(trigger)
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
            self, selector: #selector(foreground), name: UIApplication.willEnterForegroundNotification, object: nil)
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
            #if DEBUG && targetEnvironment(simulator)
                await PersistenceSmoke.runIfRequested(self)
            #endif
            LaunchRequests.shared.deliver(to: self)
            if let incoming {
                self.incoming = nil
                route(incoming)
            }
        }
    }

    private func startProfile() async {
        do { try await pool.reloadRules() } catch { report(error) }
        guard !isBackground else { return }
        await send(.refresh)
        project?.resume(in: self)
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if previousWidthClass != wide {
            previousWidthClass = wide
            bindSpaces()
        }
        pool.frame = view.bounds
        dismissOverlay.frame = view.bounds
        bar.bounds = view.bounds
        bar.center = CGPoint(x: view.bounds.midX, y: view.bounds.midY)
        trigger.frame = CGRect(x: safe.minX + 24, y: safe.minY + 8, width: 48, height: 44)
        banner.frame = CGRect(x: safe.minX + 28, y: safe.minY + 8, width: safe.width - 56, height: 50)
        positionChrome()
        positionPages()
        inspectorPane?.layout()
    }

    func positionChrome() {
        guard safe.width > 80, safe.height > 120 else { return }
        let focused = editingAddress
        let hidden = workspace != nil
        bar.isHidden = hidden || (wide && !sidebar && !focused)
        trigger.isHidden = hidden || !wide || sidebar || focused
        panels.isHidden = hidden || !exposed
        dismissOverlay.isHidden = hidden || !(focused || (!wide && exposed))
        panels.frame = panelFrame
        let open = wide ? 1.0 : drawer.progress
        panels.alpha = open
        for (index, panel) in spaceViews.enumerated() {
            panel.view.bounds = panels.bounds
            panel.view.center = CGPoint(x: panels.bounds.midX, y: panels.bounds.midY)
            panel.view.transform = spaceTransform(index)
        }
        chrome.state = .init(wide: wide, focused: focused)
        let top = min(keyboardTop ?? safe.maxY, safe.maxY)
        if focused {
            let width = min(760, safe.width - 48)
            chrome.anchor = CGRect(
                x: safe.midX - width / 2, y: wide ? safe.minY + 16 : top - 62,
                width: width, height: 52)
        } else {
            chrome.anchor = wide ? rowFrame : barFrame
        }
        chrome.panelHeight = min(248, max(52, top - safe.minY - 92))
        if !wide && !focused && (drawer.tracking || drawer.flying || open > 0) {
            let pill = CapsulePose(frame: barFrame, radius: 27, elevation: 6)
            chrome.pose = pill.interpolated(to: .init(frame: rowFrame, radius: 13, elevation: 1), progress: open)
        } else {
            chrome.pose = nil
        }
        positionFocusTarget()
    }

    func positionFocusTarget() {
        focusTarget.isHidden = editingAddress
        let shape = pill(at: chrome.pose?.frame ?? chrome.anchor)
        let simplified = !wide && chrome.follower.progress > 0.5
        focusTarget.frame = shape.frame.inset(
            by: UIEdgeInsets(
                top: 0, left: simplified ? 0 : 44,
                bottom: 0, right: simplified ? 0 : 108))
    }

    func acceptsBar(_ point: CGPoint) -> Bool {
        let rect = chrome.pose?.frame ?? chrome.anchor
        if editingAddress && !chrome.suggestions.isEmpty {
            let panel = CGRect(
                x: rect.minX, y: wide ? rect.maxY + 8 : rect.minY - chrome.panelHeight - 8,
                width: rect.width, height: chrome.panelHeight)
            if panel.contains(point) { return true }
        }
        return pill(at: rect).acceptsStart(point, in: safe, viewport: view.bounds)
    }

    func pill(at rect: CGRect) -> CapsulePose {
        let shrink = chrome.state == .narrowCapsule ? 0.075 * chrome.follower.progress : 0
        let bounds = rect.insetBy(dx: rect.width * shrink, dy: rect.height * shrink)
        return .init(frame: bounds, radius: chrome.pose?.radius ?? bounds.height / 2, elevation: 0)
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
    @objc func keyboardDone() { pool.keyboardAnimating = false }

    @objc func background() {
        guard !isBackground else { return }
        let deadline = ContinuousClock.now.advanced(by: .milliseconds(500))
        if pool.tracking {
            pool.finishTracking()
            bar.transform = .identity
            for neighbor in neighbors { neighbor.view.isHidden = true }
            if let model = store.model, let id = model.activeTabId {
                tabPager = Pager(scope: .tabs, ids: model.selectedSpace?.tabs.map(\.id) ?? [], selected: id)
            }
            refreshChrome()
        }
        isBackground = true
        link.isPaused = true
        project?.suspend()
        pool.background(until: deadline)
        #if DIRECT_DIST
            delivery.stop()
        #endif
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
        pool.trim(pressure: true)
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed || isMovingFromParent { close() }
    }

    func close() {
        link.invalidate()
        project?.suspend()
        pool.close()
        #if DIRECT_DIST
            delivery.stop()
        #endif
    }

    #if DIRECT_DIST
        let delivery = ProfileDelivery()
    #endif
}
