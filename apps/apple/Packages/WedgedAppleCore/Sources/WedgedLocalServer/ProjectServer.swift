import Foundation
import Network

/// A fresh origin and capability per start. Keep a separate WebKit data store
/// per project ID across restarts since the OS may recycle ephemeral ports.
public actor ProjectServer {
    public nonisolated let projectID: String
    public private(set) var baseURL: URL?
    private let folder: URL
    private let grant: ProjectGrant?
    private let queue = DispatchQueue(label: "app.doubao.wedged.loopback", qos: .userInitiated)
    private var listener: NWListener?
    private var starting: CheckedContinuation<URL, Error>?
    private var connections: [ObjectIdentifier: NWConnection] = [:]

    public init(projectID: String, grant: ProjectGrant) {
        self.projectID = projectID
        folder = grant.folder
        self.grant = grant
    }

    /// For an already accessible directory, e.g. in the app container.
    public init(projectID: String, folder: URL) {
        self.projectID = projectID
        self.folder = folder
        grant = nil
    }

    deinit {
        listener?.cancel()
        for connection in connections.values { connection.cancel() }
    }

    public func url(relativePath: String) throws -> URL {
        guard let baseURL, ProjectFiles.valid(relativePath) else { throw URLError(.badURL) }
        if relativePath.isEmpty { return baseURL }
        return baseURL.appending(path: relativePath, directoryHint: .inferFromPath)
    }

    @discardableResult
    public func start() async throws -> URL {
        if let baseURL { return baseURL }
        guard listener == nil else { throw URLError(.resourceUnavailable) }
        let files = try ProjectFiles(folder: folder)
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        parameters.requiredInterfaceType = .loopback
        let server = try NWListener(using: parameters)
        listener = server
        server.stateUpdateHandler = { [weak self, weak server] state in
            guard let server else { return }
            Task { await self?.changed(state, server: server, token: files.token) }
        }
        server.newConnectionHandler = { [weak self, weak server] connection in
            Task {
                guard let self, let server else {
                    connection.cancel()
                    return
                }
                await self.accept(connection, from: server, files: files)
            }
        }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                starting = continuation
                server.start(queue: queue)
            }
        } onCancel: {
            Task { await self.cancelStart(server) }
        }
    }

    private func cancelStart(_ server: NWListener) {
        if listener === server && starting != nil { stop() }
    }

    private func changed(_ state: NWListener.State, server: NWListener, token: String) {
        guard server === listener else { return }
        switch state {
        case .ready:
            guard let port = server.port,
                let url = URL(string: "http://127.0.0.1:\(port.rawValue)/\(token)/")
            else {
                stop()
                return
            }
            baseURL = url
            starting?.resume(returning: url)
            starting = nil
        case .failed(let error), .waiting(let error):
            starting?.resume(throwing: error)
            starting = nil
            stop()
        case .cancelled: stop()
        default: break
        }
    }

    /// Call on backgrounding. Start again on foreground and remap relative paths.
    public func stop() {
        starting?.resume(throwing: CancellationError())
        starting = nil
        listener?.cancel()
        listener = nil
        baseURL = nil
        for connection in connections.values { connection.cancel() }
        connections.removeAll()
    }

    private func accept(_ connection: NWConnection, from server: NWListener, files: ProjectFiles) {
        guard server === listener, let port = server.port, connections.count < 64 else {
            connection.cancel()
            return
        }
        let id = ObjectIdentifier(connection)
        connections[id] = connection
        connection.start(queue: queue)
        Task.detached { [weak self, grant] in
            defer { withExtendedLifetime(grant) { connection.cancel() } }
            try? await Self.serve(connection, files: files, port: port.rawValue)
            await self?.finished(id)
        }
    }

    private func finished(_ id: ObjectIdentifier) { connections[id] = nil }

    private static func serve(_ connection: NWConnection, files: ProjectFiles, port: UInt16) async throws {
        let timeout = Task {
            try await Task.sleep(for: .seconds(10))
            connection.cancel()
        }
        defer { timeout.cancel() }
        var input = Data()
        let delimiter = Data("\r\n\r\n".utf8)
        while input.count < 16384 {
            let chunk: Data = try await withCheckedThrowingContinuation { continuation in
                connection.receive(minimumIncompleteLength: 1, maximumLength: 4096) { data, _, _, error in
                    if let data, !data.isEmpty {
                        continuation.resume(returning: data)
                    } else {
                        continuation.resume(throwing: error ?? NWError.posix(.ECONNRESET))
                    }
                }
            }
            input.append(chunk)
            guard let end = input.range(of: delimiter) else { continue }
            timeout.cancel()
            let request = String(decoding: input[..<end.lowerBound], as: UTF8.self)
            let response = files.response(request: request, port: port)
            try await send(response.header, on: connection)
            guard !response.head, let file = response.file else { return }
            try file.seek(toOffset: UInt64(response.range.lowerBound))
            var remaining = response.range.count
            while remaining > 0 {
                guard let bytes = try file.read(upToCount: min(65536, remaining)), !bytes.isEmpty else { return }
                try await send(bytes, on: connection)
                remaining -= bytes.count
            }
            return
        }
        try await send(ProjectFiles.badRequest.header, on: connection)
    }

    private static func send(_ bytes: Data, on connection: NWConnection) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(
                content: bytes,
                completion: .contentProcessed { error in
                    if let error { continuation.resume(throwing: error) } else { continuation.resume() }
                })
        }
    }
}
