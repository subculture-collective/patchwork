// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "Spike251",
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [.library(name: "Spike251", targets: ["Spike251"])],
    targets: [
        .binaryTarget(
            name: "WebRTC",
            url: "https://github.com/stasel/WebRTC/releases/download/159.0.0/WebRTC-M159.xcframework.zip",
            checksum: "34c3be7fbb40818e1f56215d58998811771692c8324d4583a1237ecc6fbaffa7"
        ),
        .target(name: "Spike251", dependencies: ["WebRTC"]),
        .testTarget(name: "SpikeTests", dependencies: ["Spike251", "WebRTC"]),
    ]
)
