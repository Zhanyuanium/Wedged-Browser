/// Profile inputs for the generated wrapper. The binary and UniFFI sources
/// will be staged together when Apple slices are available.
public struct EngineConfiguration: Sendable {
    public let dbPath: String
    public let deviceNodeId: String?

    public init(dbPath: String, deviceNodeId: String? = nil) {
        self.dbPath = dbPath
        self.deviceNodeId = deviceNodeId
    }
}
