import Foundation
import Testing
import WedgedLocalServer

private func fetch(_ url: URL, range: String? = nil, method: String = "GET") async throws -> (
    HTTPURLResponse, Data
) {
    var request = URLRequest(url: url, timeoutInterval: 5)
    request.httpMethod = method
    request.setValue(range, forHTTPHeaderField: "Range")
    let (data, response) = try await URLSession.shared.data(for: request)
    return (try #require(response as? HTTPURLResponse), data)
}

@Test func loopbackHTTP() async throws {
    let manager = FileManager.default
    let folder = manager.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
    try manager.createDirectory(at: folder, withIntermediateDirectories: true)
    defer { try? manager.removeItem(at: folder) }
    let bytes = Data("0123456789".utf8)
    for path in ["index.html", "test #1.mjs", "code.wasm"] {
        try bytes.write(to: folder.appending(path: path))
    }
    try manager.createSymbolicLink(
        at: folder.appending(path: "escape"), withDestinationURL: folder.deletingLastPathComponent())
    let server = ProjectServer(projectID: "one", folder: folder)
    let other = ProjectServer(projectID: "two", folder: folder)
    let base = try await server.start()
    let second = try await other.start()
    #expect(base.host == "127.0.0.1")
    #expect(base.port != second.port)
    let (full, body) = try await fetch(base)
    #expect(full.statusCode == 200 && body == bytes)
    let module = try await server.url(relativePath: "test #1.mjs")
    let (partial, slice) = try await fetch(module, range: "bytes=2-5")
    #expect(partial.statusCode == 206)
    #expect(partial.mimeType == "text/javascript")
    #expect(partial.value(forHTTPHeaderField: "Content-Range") == "bytes 2-5/10")
    #expect(slice == bytes[2...5])
    let wasm = try await server.url(relativePath: "code.wasm")
    let (suffix, last) = try await fetch(wasm, range: "bytes=-3")
    #expect(suffix.mimeType == "application/wasm" && last == bytes.suffix(3))
    let (_, openEnded) = try await fetch(wasm, range: "bytes=8-")
    #expect(openEnded == bytes.suffix(2))
    let (invalid, _) = try await fetch(wasm, range: "bytes=10-12")
    #expect(invalid.statusCode == 416)
    let (head, empty) = try await fetch(wasm, method: "HEAD")
    #expect(head.expectedContentLength == 10 && empty.isEmpty)
    for path in ["%2e%2e%2Fsecret", "a%2f..%2fcode.wasm", "escape/index.html", "%00", "%2Fetc"] {
        let url = try #require(URL(string: base.absoluteString + path))
        let (rejected, _) = try await fetch(url)
        #expect(rejected.statusCode == 403)
    }
    let (wrongToken, _) = try await fetch(
        second.deletingLastPathComponent().appending(path: base.lastPathComponent + "/index.html"))
    #expect(wrongToken.statusCode == 403)
    await server.stop()
    let resumed = try await server.start()
    #expect(resumed.lastPathComponent != base.lastPathComponent)
    await server.stop()
    await other.stop()
}
