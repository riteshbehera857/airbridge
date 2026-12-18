// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "AirBridge",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .library(name: "AirBridgeCore", targets: ["AirBridgeCore"])
    ],
    targets: [
        .target(
            name: "AirBridgeCore",
            path: "Sources/AirBridgeCore"
        ),
        .testTarget(
            name: "AirBridgeCoreTests",
            dependencies: ["AirBridgeCore"],
            path: "Tests/AirBridgeCoreTests"
        )
    ]
)
