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
public final class InspectorSession {
    public init() {}
    enum Section: String, CaseIterable { case DOM, Console, Network, Storage, Sources }
    var section = Section.DOM
    public private(set) var log: [String] = []
    public private(set) var document = ""
    var storage = ""
    var timing: [Timing] = []
    private weak var view: WKWebView?
    private var frame: WKFrameInfo?
    private(set) var frames: [WKFrameInfo] = []
    private(set) var discovering = false
    var selected = 0 {
        didSet {
            guard frames.indices.contains(selected) else { return }
            frame = frames[selected]
            if selected != 0 {
                do { try bridge.inspect(frames[selected]) } catch { append(error.localizedDescription) }
            }
            refresh()
        }
    }

    func discoverFrames() {
        discovering = true
        bridge.discoverFrames()
    }
    private var snapshot: Task<Void, Never>?
    private(set) var rows: [String] = []
    @ObservationIgnored private lazy var bridge = ChobitsuBridge { [weak self] frame, packet in
        self?.receive(frame, packet)
    }

    public func attach(_ web: WKWebView) throws {
        view = web
        try bridge.attach(web)
        refresh()
    }

    public func detach() {
        bridge.detach()
        frame = nil
        frames.removeAll()
        discovering = false
        view = nil
        snapshot?.cancel()
    }

    private func receive(_ source: WKFrameInfo, _ packet: String) {
        guard let view, source.webView === view, packet.utf8.count < 2_000_000,
            let data = try? JSONSerialization.jsonObject(with: Data(packet.utf8)) as? [String: Any]
        else { return }
        let params = data["params"] as? [String: Any] ?? [:]
        switch data["method"] as? String {
        case "Wedged.subframe":
            if !source.isMainFrame && frames.count < 32 { frames.append(source) }
        case "Wedged.frame":
            guard source.isMainFrame else { return }
            frames = [source]
            document = ""
            rows = []
            selected = 0
            storage = ""
            timing.removeAll()
            log.removeAll()
        case "Wedged.ready":
            refresh()
        case "Wedged.resourceTiming":
            guard let bytes = try? JSONSerialization.data(withJSONObject: params),
                let row = try? JSONDecoder().decode(Timing.self, from: bytes),
                row.startTime >= 0, row.duration >= 0, (row.duration + row.startTime).isFinite,
                row.phases.count <= 32
            else { return }
            if timing.count >= 250 { timing.removeFirst() }
            timing.append(row)
        case "Runtime.consoleAPICalled", "Console.messageAdded", "Runtime.exceptionThrown":
            append(String(describing: params["args"] ?? params))
        default: break
        }
    }

    private func append(_ line: String) {
        if log.count >= 200 { log.removeFirst() }
        log.append(String(line.prefix(4096)))
    }

    // Use the isolated DOM directly. Page CSP, console hooks, and blocked
    // storage must not prevent inspection of an already loaded document.
    private static let readTree = #"""
        const tree = [];
        const walk = document.createTreeWalker(document, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
        let depth = 0, node = walk.firstChild(), remaining = 500000;
        while (node && remaining > 0 && tree.length < 5000) {
            let line;
            if (node.nodeType === Node.ELEMENT_NODE) {
                const attrs = Array.from(node.attributes).slice(0, 24)
                    .map(a => ' ' + a.name + '="' + a.value.slice(0, 150) + '"').join('');
                line = '<' + node.localName + attrs + '>';
            } else {
                const text = node.data.slice(0, 512).trim().replace(/\s+/g, ' ');
                if (text) line = text;
            }
            if (line) {
                tree.push('  '.repeat(Math.min(depth, 32)) + line);
                remaining -= line.length;
            }
            if (walk.firstChild()) depth++;
            else {
                while (!walk.nextSibling()) {
                    if (!walk.parentNode() || walk.currentNode === document) return tree;
                    depth--;
                }
            }
            node = walk.currentNode;
        }
        if (node) tree.push('…');
        return tree;
        """#

    func refresh() {
        guard let view else { return }
        snapshot?.cancel()
        snapshot = Task { [weak self, frame, weak view] in
            guard let view else { return }
            do {
                let result = try await view.callAsyncJavaScript(
                    Self.readTree, arguments: [:], in: frame, contentWorld: .defaultClient)
                try Task.checkCancellation()
                let nodes = result as? [String] ?? []
                self?.rows = nodes.isEmpty ? [chromeText("common.loading")] : nodes
                self?.document = nodes.joined(separator: "\n")
                let storage = try await view.callAsyncJavaScript("""
                    const result = {};
                    for (const key of ['localStorage', 'sessionStorage', 'cookies']) {
                        try {
                            const value = key === 'cookies' ? document.cookie : window[key];
                            result[key] = JSON.parse(JSON.stringify(value));
                        } catch (e) { result[key] = e.message; }
                    }
                    return JSON.stringify(result, null, 2).slice(0, 120000);
                    """, arguments: [:], in: frame, contentWorld: .defaultClient)
                try Task.checkCancellation()
                self?.storage = storage as? String ?? "{}"
            } catch {
                guard !Task.isCancelled else { return }
                if self?.rows.isEmpty == true { self?.rows = [error.localizedDescription] }
                self?.append(error.localizedDescription)
            }
        }
    }

    public func evaluate(_ expression: String) {
        guard let view else { return }
        view.evaluateJavaScript(expression, in: frame, in: .page) { [weak self, weak view] result in
            guard let self, let view, self.view === view else { return }
            switch result {
            case .success(let value):
                append(String(describing: value))
            case .failure(let error):
                let info = (error as NSError).userInfo
                append(info["WKJavaScriptExceptionMessage"] as? String ?? error.localizedDescription)
            }
        }
    }
}

public struct InspectorPane: View {
    public init(session: InspectorSession, close: @escaping () -> Void) {
        self.session = session
        self.close = close
    }

    @Bindable var session: InspectorSession
    let close: () -> Void
    @State private var expression = ""
    public var body: some View {
        VStack {
            HStack {
                if session.discovering {
                    Picker(chromeText("devtools.frames"), selection: $session.selected) {
                        ForEach(session.frames.indices, id: \.self) { i in
                            Text(session.frames[i].securityOrigin.host).tag(i)
                        }
                    }
                } else {
                    Button(chromeText("devtools.reloadFrames"), action: session.discoverFrames)
                }
                Spacer()
                Button(chromeText("nav.reload"), systemImage: "arrow.clockwise", action: session.refresh).labelStyle(.iconOnly)
                Button(chromeText("common.close"), systemImage: "xmark", action: close).labelStyle(.iconOnly)
            }
            Picker(chromeText("devtools.inspect"), selection: $session.section) {
                ForEach(InspectorSession.Section.allCases, id: \.self) { Text(chromeText("devtools." + ($0 == .DOM ? "elements" : $0.rawValue.lowercased()))) }
            }.labelsHidden().pickerStyle(.segmented)
            ScrollView {
                switch session.section {
                case .DOM:
                    LazyVStack(alignment: .leading, spacing: 3) {
                        ForEach(session.rows.indices, id: \.self) { index in
                            Text(verbatim: session.rows[index])
                        }
                    }
                case .Storage: Text(session.storage)
                case .Sources: Text(chromeText("devtools.breakpoints"))
                case .Console: Text(session.log.joined(separator: "\n"))
                case .Network:
                    if session.timing.isEmpty { Text(chromeText("devtools.empty")) }
                    LazyVStack(alignment: .leading) { waterfall }
                }
            }.scrollEdges().font(.system(.caption, design: .monospaced)).textSelection(.enabled)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            if session.section == .Console {
                TextField("JavaScript", text: $expression).onSubmit {
                    session.evaluate(expression)
                    expression = ""
                }
            }
        }.padding(12).background(.background)
    }
    var waterfall: some View {
        let end = max(1, session.timing.map { $0.startTime + $0.duration }.max() ?? 1)
        return ForEach(session.timing.indices, id: \.self) { i in
            let item = session.timing[i]
            Text(item.name).lineLimit(2)
            HStack {
                GeometryReader { proxy in
                    let unit = proxy.size.width / end
                    Capsule().fill(.blue).frame(width: max(2, item.duration * unit))
                        .offset(x: item.startTime * unit)
                    ForEach(item.phases.indices, id: \.self) { j in
                        let range = item.phases[j]
                        if range.start >= 0 && range.end <= end / 1000 && range.end >= range.start {
                            Rectangle().fill(phaseColor(range.name))
                                .frame(width: (range.end - range.start) * 1000 * unit)
                                .offset(x: range.start * 1000 * unit)
                        }
                    }
                }.frame(height: 8)
                Text("\(item.duration, specifier: "%.1f") ms")
            }
            Text(
                item.phases.map { "\($0.name) \(String(format: "%.1f", ($0.end - $0.start) * 1000)) ms" }
                    .joined(separator: " · ")
            ).foregroundStyle(.secondary)
        }
    }

    private func phaseColor(_ name: String) -> Color {
        switch name {
        case "dns": .purple
        case "connecting": .orange
        case "ssl": .pink
        case "receiving": .teal
        case "waiting": .green
        default: .gray
        }
    }
}
