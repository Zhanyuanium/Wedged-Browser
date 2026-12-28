import SwiftUI
import WedgedDesignSystem

final class InspectorController: UIHostingController<InspectorPane>, UIAdaptivePresentationControllerDelegate {
    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        owner?.closeInspector()
    }
    var session: InspectorSession?
    weak var owner: BrowserController?
    func layout() {
        guard let owner, parent === owner else { return }
        let safe = owner.safe
        let width = owner.wide ? min(safe.width * 0.48, 560) : safe.width
        let height = owner.wide ? safe.height : safe.height / 2
        view.frame = CGRect(x: safe.maxX - width, y: safe.maxY - height, width: width, height: height)
    }
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if isBeingDismissed { owner?.closeInspector() }
    }
}

extension BrowserController {
    func closeInspector() {
        guard let pane = inspectorPane else { return }
        inspectorPane = nil
        pane.session?.detach()
        if pane.parent != nil {
            pane.willMove(toParent: nil)
            pane.view.removeFromSuperview()
            pane.removeFromParent()
        } else if !pane.isBeingDismissed {
            pane.dismiss(animated: true)
        }
    }

    func inspect() {
        guard let active, inspectorPane == nil else { return }
        let session = InspectorSession()
        do { try session.attach(active.web) } catch {
            report(error)
            return
        }
        let pane = InspectorController(
            rootView: InspectorPane(session: session) { [weak self] in
                self?.closeInspector()
            })
        pane.session = session
        pane.owner = self
        inspectorPane = pane
        if wide {
            mount(pane, in: view)
            pane.layout()
        } else {
            pane.modalPresentationStyle = .pageSheet
            pane.presentationController?.delegate = pane
            pane.sheetPresentationController?.detents = [.medium(), .large()]
            pane.sheetPresentationController?.prefersGrabberVisible = true
            pane.sheetPresentationController?.largestUndimmedDetentIdentifier = .medium
            present(pane, animated: true)
        }
    }
}
