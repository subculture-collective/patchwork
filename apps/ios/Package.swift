// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "PatchworkTransport",
    targets: [
        .target(name: "PatchworkTransport", path: "Patchwork/Transport"),
        .testTarget(name: "TransportTests", dependencies: ["PatchworkTransport"], path: "Tests")
    ]
)
