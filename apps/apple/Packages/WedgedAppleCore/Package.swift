// swift-tools-version: 6.4
import Foundation
import PackageDescription

// SwiftPM resolves binary targets before Xcode selects its build configuration.
// Resolve the archive, generated Swift wrapper and compile conditions together.
// Prefer Store when both exist. WEDGED_DISTRIBUTION=direct selects the other pair.
let storeRoot = "Artifacts/Store"
let store: Bool
switch Context.environment["WEDGED_DISTRIBUTION"] {
case "store": store = true
case "direct": store = false
case nil:
    let root = URL(filePath: #filePath).deletingLastPathComponent()
    store = FileManager.default.fileExists(atPath: root.appending(path: "\(storeRoot)/WedgedFFI.xcframework").path)
default: fatalError("WEDGED_DISTRIBUTION must be direct or store")
}
let artifacts = store ? storeRoot : "Artifacts"
let bindings = store ? "\(storeRoot)/Generated" : "Sources/WedgedFFI/Generated"
let distribution: [SwiftSetting] = [.define(store ? "STORE_COMPLIANT" : "DIRECT_DIST")]

let package = Package(
    name: "WedgedAppleCore",
    platforms: [.macOS(.v27), .iOS(.v27)],
    products: [
        .library(name: "WedgedCoreBridge", targets: ["WedgedCoreBridge"]),
        .library(name: "WedgedMotion", targets: ["WedgedMotion"]),
        .library(name: "WedgedDesignSystem", targets: ["WedgedDesignSystem"]),
        .library(name: "WedgedLocalServer", targets: ["WedgedLocalServer"]),
        .library(name: "WedgedContentBlocking", targets: ["WedgedContentBlocking"]),
    ],
    targets: [
        .binaryTarget(name: "WedgedFFI_C", path: "\(artifacts)/WedgedFFI.xcframework"),
        .target(name: "WedgedFFI", dependencies: ["WedgedFFI_C"], path: bindings),
        .target(name: "WedgedCoreBridge", dependencies: ["WedgedFFI"], resources: [.process("Resources")],
                swiftSettings: distribution),
        .target(name: "WedgedMotion"),
        .target(name: "WedgedDesignSystem", dependencies: ["WedgedMotion", "WedgedCoreBridge"]),
        .target(name: "WedgedLocalServer"),
        .target(name: "WedgedContentBlocking", dependencies: ["WedgedCoreBridge"]),
        .testTarget(name: "WedgedAppleCoreTests", dependencies: [
            "WedgedCoreBridge", "WedgedMotion", "WedgedDesignSystem", "WedgedLocalServer", "WedgedContentBlocking"
        ], swiftSettings: distribution),
    ],
    swiftLanguageModes: [.v6]
)
