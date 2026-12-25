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

// Two real WebRTC connections in one process. It downloads 46 MB, so only a person who asks for it runs it.
if Context.environment["PATCHWORK_WEBRTC"] != nil {
    package.dependencies.append(.package(path: "WebRTC"))
    package.targets += [
        .target(name: "PatchworkPeer", dependencies: ["PatchworkCore", .product(name: "WebRTC", package: "WebRTC")],
                path: "Patchwork/Location", exclude: ["LocationView.swift", "webrtc.txt"]),
        .testTarget(name: "PeerTests", dependencies: ["PatchworkCore", "PatchworkPeer"], path: "PeerTests")
    ]
}
