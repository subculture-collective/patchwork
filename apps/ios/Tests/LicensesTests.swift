import XCTest

private let app = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()

private func read(_ path: String) throws -> String {
    try String(contentsOf: app.appendingPathComponent(path).standardizedFileURL, encoding: .utf8)
}

/// The licenses the app has to show. These read the project's own files, so they need no simulator.
final class LicensesTests: XCTestCase {
    func testEveryPackageOfTheAppHasALicenseOnTheScreen() throws {
        // A new package gets an entry here and in LicensesView, after somebody has read its license.
        let licenses = [
            "MapLibre": (file: "maplibre-native", folder: "../../packages/mobile-map/assets/licenses"),
            "WebRTC": (file: "webrtc", folder: "Patchwork/Location"),
        ]
        let project = try read("Patchwork.xcodeproj/project.pbxproj")
        let packages = project.matches(of: #/XCSwiftPackageProductDependency;[^}]*productName = (\w+);/#).map { String($0.1) }
        XCTAssertEqual(packages.sorted(), licenses.keys.sorted())

        let screen = try read("Patchwork/Shell/LicensesView.swift")
        for license in licenses.values {
            XCTAssertTrue(screen.contains("\"\(license.file)\")"), "\(license.file) is not on the screen")
            XCTAssertFalse(try read("\(license.folder)/\(license.file).txt").isEmpty)
        }
    }

    /// A new WebRTC version can build in other code. The README says how to renew the notices.
    func testTheWebRtcNoticesAreForTheVersionThatIsBuilt() throws {
        let pinned = try read("WebRTC/Package.swift").firstMatch(of: #/releases/download/([0-9.]+)//#)
        let name = "WebRTC \(try XCTUnwrap(pinned).1)"
        XCTAssertEqual(try read("Patchwork/Location/webrtc.txt").prefix { $0 != "\n" }, name[...])

        let catalog = try JSONSerialization.jsonObject(with: Data(read("Patchwork/Localizable.xcstrings").utf8))
        let strings = (catalog as? [String: Any])?["strings"] as? [String: Any]
        let localizations = (strings?["licenses.webRtc"] as? [String: Any])?["localizations"] as? [String: Any]
        XCTAssertEqual(localizations?.count, 2)
        for case let localization as [String: Any] in (localizations ?? [:]).values {
            XCTAssertEqual((localization["stringUnit"] as? [String: Any])?["value"] as? String, name)
        }
    }
}
