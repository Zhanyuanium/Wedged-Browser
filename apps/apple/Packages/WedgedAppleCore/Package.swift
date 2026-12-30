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
let track = store ? "STORE_COMPLIANT" : "DIRECT_DIST"
let distribution: [SwiftSetting] = [.define(track)]
// Swift Build stages both XCFramework headers at the same path. Give the
// Clang importer a distinct module cache key for each generated C interface.
let ffiSettings: [CSetting] = [.define("WEDGED_FFI_" + track)]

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
        .target(name: "WedgedFFI", dependencies: ["WedgedFFI_C"], path: bindings, cSettings: ffiSettings),
        .target(name: "WedgedCoreBridge", dependencies: ["WedgedFFI"], resources: [.process("Resources")],
                cSettings: ffiSettings, swiftSettings: distribution),
        .target(name: "WedgedMotion"),
        .target(name: "WedgedDesignSystem", dependencies: ["WedgedMotion", "WedgedCoreBridge"],
                cSettings: ffiSettings),
        .target(name: "WedgedLocalServer"),
        .target(name: "WedgedContentBlocking", dependencies: ["WedgedCoreBridge"], cSettings: ffiSettings),
        .testTarget(name: "WedgedAppleCoreTests", dependencies: [
            "WedgedCoreBridge", "WedgedMotion", "WedgedDesignSystem", "WedgedLocalServer", "WedgedContentBlocking"
        ], cSettings: ffiSettings, swiftSettings: distribution),
    ],
    swiftLanguageModes: [.v6]
)
