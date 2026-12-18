// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "AirBridge",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .library(name: "AirBridgeCore", targets: ["AirBridgeCore"]),
        .executable(name: "AirBridgeApp", targets: ["AirBridgeApp"])
    ],
    targets: [
        .target(
            name: "AirBridgeCore",
            path: "Sources/AirBridgeCore"
        ),
        .executableTarget(
            name: "AirBridgeApp",
            dependencies: ["AirBridgeCore"],
            path: "Sources/AirBridgeApp",
            // SwiftPM passes the platform developer library/framework search paths to
            // every macOS link; the Command Line Tools installation does not contain
            // them, so ld emits two "search path not found" warnings. ld has no
            // per-warning switch, so the app product is linked quietly.
            linkerSettings: [.unsafeFlags(["-Xlinker", "-w"])]
        ),
        .testTarget(
            name: "AirBridgeCoreTests",
            dependencies: ["AirBridgeCore"],
            path: "Tests/AirBridgeCoreTests",
            // Same Command Line Tools search-path gap as the app product.
            linkerSettings: [.unsafeFlags(["-Xlinker", "-w"])]
        )
    ]
)
