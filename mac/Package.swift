// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "ClipSync",
    platforms: [.macOS(.v13)],
    targets: [
        // Crypto and protocol helpers: no UI, unit-tested against protocol/vectors.json.
        .target(name: "ClipSyncCore"),
        .executableTarget(name: "ClipSync", dependencies: ["ClipSyncCore"]),
        .testTarget(name: "ClipSyncCoreTests", dependencies: ["ClipSyncCore"]),
    ]
)
