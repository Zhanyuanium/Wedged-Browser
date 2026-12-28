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
            do { try bridge.inspect(frames[selected]) } catch { append(error.localizedDescription) }
            refresh()
        }
    }

    func discoverFrames() {
        discovering = true
        bridge.discoverFrames()
    }
    private var sequence = 0
    private var requests: [Int: Section] = [:]
    @ObservationIgnored private lazy var bridge = ChobitsuBridge { [weak self] frame, packet in
        self?.receive(frame, packet)
    }

    public func attach(_ web: WKWebView) throws {
        view = web
        try bridge.attach(web)
    }

    public func detach() {
        bridge.detach()
        frame = nil
        frames.removeAll()
        discovering = false
        view = nil
        requests.removeAll()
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
            selected = 0
            requests.removeAll()
            document = ""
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
        default:
            guard let id = data["id"] as? Int,
                let section = requests.removeValue(forKey: id)
            else { return }
            let result = data["result"] as? [String: Any]
            let remote = result?["result"] as? [String: Any]
            let text = String(
                describing: remote?["value"] ?? remote?["description"] ?? data["error"] ?? "undefined")
            switch section {
            case .DOM: document = text
            case .Storage: storage = text
            default: append(text)
            }
        }
    }
    private func append(_ line: String) {
        if log.count >= 200 { log.removeFirst() }
        log.append(String(line.prefix(4096)))
    }

    func refresh() {
        evaluate("document.documentElement.outerHTML.slice(0,120000)", target: .DOM)
        evaluate(
            "JSON.stringify({localStorage,sessionStorage,cookies:document.cookie},null,2)",
            target: .Storage)
    }

    public func evaluate(_ expression: String) { evaluate(expression, target: .Console) }

    private func evaluate(_ expression: String, target: Section) {
        send(
            "Runtime.evaluate", params: ["expression": expression, "returnByValue": true], target: target)
    }

    private func send(_ method: String, params: [String: Any] = [:], target: Section? = nil) {
        guard let frame, let view else { return }
        sequence += 1
        let id = sequence
        requests[id] = target
        guard
            let data = try? JSONSerialization.data(withJSONObject: [
                "id": id, "method": method, "params": params,
            ])
        else { return }
        Task {
            do { try await bridge.send(String(decoding: data, as: UTF8.self), to: frame, in: view) } catch {
                append(error.localizedDescription)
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
                    Picker("Frame", selection: $session.selected) {
                        ForEach(session.frames.indices, id: \.self) { i in
                            Text(session.frames[i].securityOrigin.host).tag(i)
                        }
                    }
                } else {
                    Button("Reload to list frames", action: session.discoverFrames)
                }
                Spacer()
                Button("Refresh", systemImage: "arrow.clockwise", action: session.refresh).labelStyle(.iconOnly)
                Button("Close", systemImage: "xmark", action: close).labelStyle(.iconOnly)
            }
            Picker("Inspect", selection: $session.section) {
                ForEach(InspectorSession.Section.allCases, id: \.self) { Text($0.rawValue) }
            }.labelsHidden().pickerStyle(.segmented)
            ScrollView {
                switch session.section {
                case .DOM: Text(session.document)
                case .Storage: Text(session.storage)
                case .Sources: Text("For breakpoints, select this page from Safari’s Develop menu.")
                case .Console: Text(session.log.joined(separator: "\n"))
                case .Network:
                    LazyVStack(alignment: .leading) { waterfall }
                }
            }.font(.system(.caption, design: .monospaced)).textSelection(.enabled)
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
