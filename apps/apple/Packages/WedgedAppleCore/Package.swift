// swift-tools-version: 6.4
import PackageDescription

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
        .binaryTarget(name: "WedgedFFI_C", path: "Artifacts/WedgedFFI.xcframework"),
        .target(name: "WedgedFFI", dependencies: ["WedgedFFI_C"]),
        .target(name: "WedgedCoreBridge", dependencies: ["WedgedFFI"], resources: [.process("Resources")]),
        .target(name: "WedgedMotion"),
        .target(name: "WedgedDesignSystem", dependencies: ["WedgedMotion", "WedgedCoreBridge"]),
        .target(name: "WedgedLocalServer"),
        .target(name: "WedgedContentBlocking", dependencies: ["WedgedCoreBridge"]),
        .testTarget(name: "WedgedAppleCoreTests", dependencies: [
            "WedgedCoreBridge", "WedgedMotion", "WedgedDesignSystem", "WedgedLocalServer", "WedgedContentBlocking"
        ]),
    ],
    swiftLanguageModes: [.v6]
)
