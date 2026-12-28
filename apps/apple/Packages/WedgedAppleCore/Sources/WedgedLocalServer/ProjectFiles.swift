import Darwin
import Foundation
import UniformTypeIdentifiers

struct HTTPResponse {
    let status: String
    var file: FileHandle?
    var range: Range<Int64> = 0..<0
    var contentType = "text/plain"
    var contentRange: String?
    var head = false

    var header: Data {
        var lines = [
            "HTTP/1.1 \(status)", "Content-Type: \(contentType)", "Content-Length: \(range.count)",
            "Accept-Ranges: bytes", "Connection: close", "Cache-Control: no-store",
            "Referrer-Policy: no-referrer", "X-Content-Type-Options: nosniff",
            "Cross-Origin-Resource-Policy: same-origin",
        ]
        if let contentRange { lines.append("Content-Range: \(contentRange)") }
        if status.hasPrefix("405") { lines.append("Allow: GET, HEAD") }
        return Data((lines.joined(separator: "\r\n") + "\r\n\r\n").utf8)
    }
}

struct ProjectFiles: Sendable {
    let directory: FileHandle
    let token = UUID().uuidString
    static let forbidden = HTTPResponse(status: "403 Forbidden")
    static let badRequest = HTTPResponse(status: "400 Bad Request")

    init(folder: URL) throws {
        guard folder.isFileURL else { throw CocoaError(.fileReadUnsupportedScheme) }
        let fd = open(folder.path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW)
        guard fd >= 0 else { throw CocoaError(.fileReadNoPermission) }
        directory = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    }

    static func valid(_ path: String) -> Bool {
        // Match the filesystem's byte separators even next to combining characters.
        let bytes = path.utf8
        let slash = UInt8(ascii: "/")
        guard bytes.first != slash, !bytes.contains(UInt8(ascii: "\\")), !bytes.contains(0) else { return false }
        return bytes.split(separator: slash).allSatisfy {
            !$0.elementsEqual(".".utf8) && !$0.elementsEqual("..".utf8)
        }
    }

    func response(request: String, port: UInt16) -> HTTPResponse {
        let lines = request.components(separatedBy: "\r\n")
        let parts = lines[0].split(separator: " ")
        guard parts.count == 3, parts[2] == "HTTP/1.1" || parts[2] == "HTTP/1.0" else {
            return Self.badRequest
        }
        guard parts[0] == "GET" || parts[0] == "HEAD" else { return .init(status: "405 Method Not Allowed") }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() where !line.isEmpty {
            guard let colon = line.firstIndex(of: ":") else { return Self.badRequest }
            let name = line[..<colon].lowercased()
            if headers[name] != nil && (name == "host" || name == "range") { return Self.badRequest }
            headers[name] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        let prefix = "/\(token)/"
        let raw = parts[1].prefix { $0 != "?" }
        guard headers["host"] == "127.0.0.1:\(port)", raw.hasPrefix(prefix),
            var path = raw.dropFirst(prefix.count).removingPercentEncoding, Self.valid(path)
        else { return Self.forbidden }
        if path.isEmpty || path.hasSuffix("/") { path += "index.html" }

        // Resolve and open in one syscall relative to the granted directory.
        // Reject symlinks in every component, including links swapped during lookup.
        let fd = openat(directory.fileDescriptor, path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW_ANY | O_NONBLOCK)
        guard fd >= 0 else { return errno == ENOENT ? .init(status: "404 Not Found") : Self.forbidden }
        let file = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        var info = stat()
        guard fstat(fd, &info) == 0, info.st_mode & S_IFMT == S_IFREG else { return Self.forbidden }
        let size = info.st_size
        var range = 0..<size
        let requested = headers["range"]
        if let requested {
            guard let slice = Self.byteRange(requested, size: size) else {
                return .init(status: "416 Range Not Satisfiable", contentRange: "bytes */\(size)")
            }
            range = slice
        }
        return HTTPResponse(
            status: requested == nil ? "200 OK" : "206 Partial Content", file: file, range: range,
            contentType: Self.mime(path),
            contentRange: requested == nil ? nil : "bytes \(range.lowerBound)-\(range.upperBound - 1)/\(size)",
            head: parts[0] == "HEAD"
        )
    }

    static func byteRange(_ value: String, size: Int64) -> Range<Int64>? {
        guard value.lowercased().hasPrefix("bytes="), size > 0 else { return nil }
        let pair = value.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
        guard pair.count == 2, pair.allSatisfy({ $0.utf8.allSatisfy { (48...57).contains($0) } })
        else { return nil }
        if pair[0].isEmpty {
            guard let length = Int64(pair[1]), length > 0 else { return nil }
            return max(0, size - length)..<size
        }
        guard let start = Int64(pair[0]), start < size else { return nil }
        if pair[1].isEmpty { return start..<size }
        guard let end = Int64(pair[1]), end >= start else { return nil }
        return start..<(min(size - 1, end) + 1)
    }

    private static func mime(_ path: String) -> String {
        let ext = (path as NSString).pathExtension.lowercased()
        switch ext {
        case "mjs", "js": return "text/javascript"
        case "wasm": return "application/wasm"
        case "html", "htm": return "text/html; charset=utf-8"
        case "css": return "text/css"
        case "json": return "application/json"
        default: return UTType(filenameExtension: ext)?.preferredMIMEType ?? "application/octet-stream"
        }
    }
}
