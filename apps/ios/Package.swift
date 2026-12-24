// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "PatchworkCore",
    platforms: [.macOS(.v14), .iOS(.v17)],
    targets: [
        .target(name: "PatchworkCore", path: "Patchwork/Core"),
        .testTarget(name: "CoreTests", dependencies: ["PatchworkCore"], path: "Tests")
    ]
)
