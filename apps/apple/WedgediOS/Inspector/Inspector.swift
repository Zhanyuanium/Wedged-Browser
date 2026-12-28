import SwiftUI
import WebKit
import WedgedCoreBridge

struct Timing: Decodable, Identifiable {
    struct Range: Decodable {
        let name: String
        let start: Double
        let end: Double
    }
    let name: String
    let startTime: Double
    let duration: Double
    let phases: [Range]
    var id: String { "\(startTime)-\(name)" }
}

@MainActor @Observable
final class Inspector {
    private(set) var console: [String] = []
    private(set) var requests: [Timing] = []
    private(set) var frames: [WKFrameInfo] = []
    var selected = 0
    var document = ""
    var storage = ""
    private var sequence = 0
    private var response: [Int: String] = [:]
    @ObservationIgnored private lazy var bridge = ChobitsuBridge { [weak self] frame, packet in
        self?.receive(frame, packet)
    }

    private static let instrumentation: String = {
        let source = ["chobitsu", "RequestTimeRanges"].compactMap { name -> String? in
            guard let file = Bundle.main.url(forResource: name, withExtension: "js") else { return nil }
            return try? String(contentsOf: file, encoding: .utf8)
        }.joined(separator: "\n;")
        return source + """
            ;(() => {
              const post = message => window.webkit.messageHandlers.wedgedInspector.postMessage(JSON.stringify(message));
              post({method:'Wedged.frame'});
              window.chobitsu.sendRawMessage(JSON.stringify({id:-1,method:'Runtime.enable',params:{}}));
              new PerformanceObserver(list => {
                for (const entry of list.getEntries()) {
                  post({method:'Wedged.waterfall',params:{name:entry.name.slice(0,2048),startTime:entry.startTime,
                    duration:entry.duration,phases:window.wedgedRanges(entry)}});
                }
              }).observe({type:'resource', buffered:true});
            })();
            """
    }()

    func install(on controller: WKUserContentController) {
        bridge.install(on: controller, bundledSource: Self.instrumentation)
    }

    func detach() {
        bridge.detach()
        frames.removeAll()
    }

    private func receive(_ frame: WKFrameInfo, _ packet: String) {
        guard packet.utf8.count < 1_048_576, !packet.hasPrefix("{\"method\":\"Wedged.resourceTiming\""),
            let json = try? JSONSerialization.jsonObject(with: Data(packet.utf8)) as? [String: Any]
        else { return }
        let params = json["params"] as? [String: Any] ?? [:]
        switch json["method"] as? String {
        case "Wedged.frame":
            if frame.isMainFrame {
                frames = [frame]
                selected = 0
                document = ""
                storage = ""
                console.removeAll()
                requests.removeAll()
                response.removeAll()
            } else if frames.count < 32 {
                frames.append(frame)
            }
        case "Runtime.consoleAPICalled", "Runtime.exceptionThrown":
            let args = params["args"] as? [[String: Any]] ?? []
            let text = args.map { String(describing: $0["value"] ?? $0["description"] ?? "undefined") }.joined(
                separator: " ")
            let value = text.isEmpty ? String(describing: params["exceptionDetails"] ?? "") : text
            console.append("[\(frame.securityOrigin.host)] " + String(value.prefix(2048)))
            if console.count > 250 { console.removeFirst() }
        case "Wedged.waterfall":
            if let data = try? JSONSerialization.data(withJSONObject: params),
                let row = try? JSONDecoder().decode(Timing.self, from: data), row.duration >= 0, row.startTime >= 0
            {
                requests.append(row)
                if requests.count > 250 { requests.removeFirst() }
            }
        default:
            guard let id = json["id"] as? Int, let method = response.removeValue(forKey: id),
                let result = json["result"] as? [String: Any]
            else { return }
            if method == "DOM" {
                document = ((result["result"] as? [String: Any])?["value"] as? String) ?? "No document"
            } else if let entries = result["entries"] as? [[String]] {
                storage +=
                    method + "\n" + entries.map { $0.joined(separator: " = ") }.joined(separator: "\n") + "\n\n"
            }
        }
    }

    func refresh() {
        guard frames.indices.contains(selected), let web = frames[selected].webView else { return }
        let frame = frames[selected]
        response.removeAll()
        storage = ""
        document = ""
        func request(_ label: String, _ method: String, _ params: [String: Any]) {
            sequence += 1
            let id = sequence
            response[id] = label
            let command: [String: Any] = ["method": method, "params": params, "id": id]
            guard let data = try? JSONSerialization.data(withJSONObject: command) else { return }
            Task { [weak self, weak web] in
                guard let self, let web else { return }
                do { try await bridge.send(String(decoding: data, as: UTF8.self), to: frame, in: web) } catch {
                    document = error.localizedDescription
                }
            }
        }
        request(
            "DOM", "Runtime.evaluate",
            [
                "expression": "document.documentElement.outerHTML.slice(0,120000)",
                "returnByValue": true,
            ])
        for local in [true, false] {
            request(
                local ? "Local Storage" : "Session Storage", "DOMStorage.getDOMStorageItems",
                ["storageId": ["isLocalStorage": local]])
        }
    }
}

struct InspectorPanel: View {
    @Bindable var model: Inspector
    var close: () -> Void
    @State private var panel = "DOM"
    private let names = ["DOM", "Console", "Network", "Storage", "Sources"]

    var body: some View {
        VStack {
            HStack {
                Picker("Frame", selection: $model.selected) {
                    ForEach(model.frames.indices, id: \.self) { i in
                        Text(model.frames[i].securityOrigin.host).tag(i)
                    }
                }.onChange(of: model.selected) { model.refresh() }
                Spacer()
                Button("Refresh", systemImage: "arrow.clockwise") { model.refresh() }
                Button("Done", systemImage: "xmark") { close() }
            }.labelStyle(.iconOnly)
            Picker("Inspect", selection: $panel) {
                ForEach(names, id: \.self) { Text($0) }
            }.pickerStyle(.segmented)
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    switch panel {
                    case "DOM": Text(model.document)
                    case "Console": Text(model.console.joined(separator: "\n"))
                    case "Network": waterfall
                    case "Storage": Text(model.storage)
                    default:
                        Text(
                            "JavaScript breakpoints require Safari on a Mac. Enable Web Inspector in Settings → Apps → Safari → Advanced. Pair and trust the Mac, then choose this page under Safari → Develop → your device."
                        )
                        .font(.body)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .font(.system(.caption, design: .monospaced))
                .textSelection(.enabled)
            }
        }
        .padding()
        .background(.background)
        .onAppear { model.refresh() }
        .onChange(of: panel) { model.refresh() }
    }

    var waterfall: some View {
        let end = max(1, model.requests.map { $0.startTime + $0.duration }.max() ?? 1)
        return ForEach(model.requests.indices, id: \.self) { i in
            let item = model.requests[i]
            Text(item.name).lineLimit(2)
            HStack {
                GeometryReader { proxy in
                    let unit = proxy.size.width / end
                    Capsule().fill(.blue).frame(width: max(2, item.duration * unit))
                        .offset(x: item.startTime * unit)
                    ForEach(item.phases.indices, id: \.self) { j in
                        let range = item.phases[j]
                        if range.start >= 0 && range.end <= end / 1000 && range.end >= range.start {
                            Rectangle().fill(range.name == "receiving" ? Color.teal : Color.orange)
                                .frame(width: (range.end - range.start) * 1000 * unit)
                                .offset(x: range.start * 1000 * unit)
                        }
                    }
                }.frame(height: 8)
                Text("\(item.duration, specifier: "%.1f") ms")
            }
        }
    }
}

final class InspectorController: UIHostingController<InspectorPanel> {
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
        if isBeingDismissed { owner?.inspectorPane = nil }
    }
}

extension BrowserController {
    func inspect() {
        guard let active, inspectorPane == nil else { return }
        let pane = InspectorController(
            rootView: InspectorPanel(model: active.inspector) { [weak self] in
                guard let self, let pane = self.inspectorPane else { return }
                if pane.parent != nil {
                    pane.willMove(toParent: nil)
                    pane.view.removeFromSuperview()
                    pane.removeFromParent()
                } else {
                    pane.dismiss(animated: true)
                }
                self.inspectorPane = nil
            })
        pane.owner = self
        inspectorPane = pane
        if wide {
            mount(pane, in: view)
            pane.layout()
        } else {
            pane.modalPresentationStyle = .pageSheet
            pane.sheetPresentationController?.detents = [.medium(), .large()]
            pane.sheetPresentationController?.prefersGrabberVisible = true
            pane.sheetPresentationController?.largestUndimmedDetentIdentifier = .medium
            present(pane, animated: true)
        }
    }
}
