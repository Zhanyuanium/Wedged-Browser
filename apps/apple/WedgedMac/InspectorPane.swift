import SwiftUI
import WebKit
import WedgedCoreBridge

@MainActor @Observable
final class InspectorSession {
  enum Section: String, CaseIterable { case DOM, Console, Network, Storage, Sources }
  var section = Section.DOM
  var log: [String] = []
  var document = ""
  var storage = ""
  struct Timing: Identifiable {
    let id = UUID()
    let name: String
    let start: Double
    let duration: Double
  }
  var timing: [Timing] = []
  private weak var view: WKWebView?
  private var frame: WKFrameInfo?
  private var sequence = 0
  private var requests: [Int: Section] = [:]
  @ObservationIgnored private lazy var bridge = ChobitsuBridge { [weak self] frame, packet in
    self?.receive(frame, packet)
  }

  func attach(_ web: WKWebView) throws {
    guard let file = Bundle.main.url(forResource: "chobitsu", withExtension: "js") else {
      throw CocoaError(.fileNoSuchFile)
    }
    let script = try String(contentsOf: file, encoding: .utf8)
    view = web
    bridge.install(
      on: web.configuration.userContentController,
      bundledSource: script + """

        ;addEventListener("DOMContentLoaded", () => {
          window.webkit.messageHandlers.wedgedInspector.postMessage('{"method":"Wedged.ready"}');
        }, {once:true});
        """)
    web.reload()
  }

  func close() {
    bridge.detach()
    frame = nil
    view = nil
    requests.removeAll()
  }

  private func receive(_ source: WKFrameInfo, _ packet: String) {
    guard let view, source.webView === view, packet.utf8.count < 2_000_000,
      let data = try? JSONSerialization.jsonObject(with: Data(packet.utf8)) as? [String: Any]
    else { return }
    let params = data["params"] as? [String: Any] ?? [:]
    switch data["method"] as? String {
    case "Wedged.ready":
      guard source.isMainFrame else { return }
      frame = source
      timing.removeAll()
      log.removeAll()
      send("Runtime.enable")
      refresh()
    case "Wedged.resourceTiming":
      guard let name = params["name"] as? String, let start = params["startTime"] as? Double,
        let duration = params["duration"] as? Double, duration >= 0, start >= 0
      else { return }
      if timing.count >= 500 { timing.removeFirst() }
      timing.append(Timing(name: String(name.prefix(256)), start: start, duration: duration))
    case "Runtime.consoleAPICalled", "Console.messageAdded", "Runtime.exceptionThrown":
      append(String(describing: params["args"] ?? params))
    default:
      guard source.isMainFrame, let id = data["id"] as? Int,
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
    evaluate("document.documentElement.outerHTML", target: .DOM)
    evaluate(
      "JSON.stringify({localStorage,sessionStorage,cookies:document.cookie},null,2)",
      target: .Storage)
  }

  func evaluate(_ expression: String, target: Section = .Console) {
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
      do { try await bridge.send(String(decoding: data, as: UTF8.self), to: frame, in: view) } catch
      { append(error.localizedDescription) }
    }
  }
}

struct InspectorPane: View {
  @Bindable var session: InspectorSession
  let close: () -> Void
  @State private var expression = ""
  var body: some View {
    VStack {
      HStack {
        Picker("Inspect", selection: $session.section) {
          ForEach(InspectorSession.Section.allCases, id: \.self) { Text($0.rawValue) }
        }.labelsHidden()
        Spacer()
        Button("Refresh", systemImage: "arrow.clockwise", action: session.refresh)
        Button("Close", systemImage: "xmark", action: close)
      }.labelStyle(.iconOnly)
      ScrollView {
        switch session.section {
        case .DOM: Text(session.document)
        case .Storage: Text(session.storage)
        case .Sources: Text("For breakpoints, select this page from Safari’s Develop menu.")
        case .Console: Text(session.log.joined(separator: "\n"))
        case .Network:
          let end = max(1, session.timing.map { $0.start + $0.duration }.max() ?? 1)
          LazyVStack(alignment: .leading) {
            ForEach(session.timing) { row in
              Text(row.name).lineLimit(1).truncationMode(.middle)
              GeometryReader { proxy in
                Rectangle().fill(.teal).frame(
                  width: max(1, proxy.size.width * (row.duration / end))
                )
                .offset(x: proxy.size.width * (row.start / end))
              }.frame(height: 5)
              Text("\(row.duration, specifier: "%.1f") ms").foregroundStyle(.secondary)
            }
          }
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
}
