// swift-tools-version: 5.9
import PackageDescription

// The WebRTC build that ADR-0007 chose: stasel/WebRTC 159.0.0. Swift Package Manager refuses any other bytes.
let package = Package(
    name: "WebRTC",
    platforms: [.macOS(.v14), .iOS(.v17)],
    products: [.library(name: "WebRTC", targets: ["WebRTC"])],
    targets: [
        .binaryTarget(
            name: "WebRTC",
            url: "https://github.com/stasel/WebRTC/releases/download/159.0.0/WebRTC-M159.xcframework.zip",
            checksum: "34c3be7fbb40818e1f56215d58998811771692c8324d4583a1237ecc6fbaffa7")
    ]
)
