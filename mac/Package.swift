// swift-tools-version:6.0
import PackageDescription

let package = Package(
    name: "Pinco",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "PincoCore"),
        .executableTarget(name: "Pinco", dependencies: ["PincoCore"]),
        .testTarget(name: "PincoCoreTests", dependencies: ["PincoCore"]),
    ],
    swiftLanguageModes: [.v5]
)
