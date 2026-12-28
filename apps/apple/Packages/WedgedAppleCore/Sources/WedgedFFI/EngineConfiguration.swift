public struct EngineConfiguration: Sendable {
    public let dbPath: String
    public let deviceNodeId: String?

    public init(dbPath: String, deviceNodeId: String? = nil) {
        self.dbPath = dbPath
        self.deviceNodeId = deviceNodeId
    }
}
