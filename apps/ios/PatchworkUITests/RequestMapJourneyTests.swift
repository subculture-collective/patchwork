import XCTest

/// The map of requests and offers against a local site: a small archive around Chicago, served in ranges, and
/// an invented rectangle as the outline of Illinois.
final class RequestMapJourneyTests: XCTestCase {
    private static let archivePath = "/tiles/us.\(String(repeating: "0", count: 64)).pmtiles"
    private static let states = "/geography/census2020/states.json"
    /// Covers the country, so that a tap in the middle of the map is on it.
    private static let illinois = """
        {"type":"FeatureCollection","features":[{"type":"Feature","properties":{"id":"17","name":"Illinois"},
        "geometry":{"type":"Polygon","coordinates":[[[-125,25],[-67,25],[-67,49],[-125,49],[-125,25]]]}}]}
        """
    private var server: DiscoveryServer!
    private var archive = Data()

    override func setUpWithError() throws {
        continueAfterFailure = false
        // Read from the checkout: the simulator shares this machine's files.
        archive = try Data(contentsOf: URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../android/app/src/androidTest/assets/map-test/chicago.pmtiles").standardizedFileURL)
        server = try DiscoveryServer()
        server.serve(Self.states, Self.illinois)
        server.serve(Self.archivePath, archive, ranges: true)
    }

    override func tearDown() {
        server.stop()
    }

    func testATapOnAStateThenACountyAndAZIPFilterTheList() {
        let app = launch()
        app.reach("discovery.map").tap()
        let map = find("map.view", in: app)
        waitFor("a drawn map with counts") { map.label.contains("Illinois: 17 requests") && !self.any("map.loading", in: app).exists }
        XCTAssertTrue(server.requested(Self.states))
        XCTAssertFalse(server.requested("-county.json"), "nothing smaller than the states is read before someone looks closer")
        XCTAssertTrue(find("map.credit", in: app).label.contains("OpenStreetMap"))

        // The outline appears a moment after the base map.
        let county = any("map.area.17031", in: app)
        for _ in 0..<5 where !map.label.contains("Cook County") {
            find("map.view", in: app, below: false).tap()
            _ = county.waitForExistence(timeout: 3)
        }
        waitFor("the outlines of Illinois's counties") { self.server.requested("/17-county.json") }
        XCTAssertEqual(find("map.area.17031", in: app).label, "Cook County, Illinois: 16 requests")
        county.tap()
        find("map.area.60647", in: app).tap()

        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(server.requested("/query/feed?"))
        XCTAssertTrue(server.lastRequest.contains("postalCode=60647"), server.lastRequest)

        // The map comes back where it was, with the list's ZIP.
        app.reachAbove("discovery.map").tap()
        waitFor("counts for the ZIP") { self.server.lastRequest.contains("postalCode=60647") && self.server.requested("/query/map?") }
        XCTAssertEqual(find("map.heading", in: app).label, "ZIP areas in Cook County, Illinois")
        XCTAssertFalse(server.requested("latitude="))
    }

    func testFailuresLeaveTheAreasAndTryAgainRecovers() {
        // A server that ignores ranges would send the whole archive.
        server.serve(Self.archivePath, archive, ranges: false)
        let app = launch()
        app.reach("discovery.map").tap()
        XCTAssertTrue(find("map.unavailable", in: app).label.hasPrefix("The map could not load"))
        find("map.area.17", in: app).tap()
        XCTAssertTrue(find("map.area.17031", in: app).exists)

        server.serve(Self.archivePath, archive, ranges: true)
        server.serve(Self.states, "", status: 404)
        find("map.retry", in: app, below: false).tap()
        XCTAssertTrue(find("map.boundariesFailed", in: app).exists)
        XCTAssertTrue(find("map.view", in: app, below: false).exists)

        server.serve(Self.states, Self.illinois)
        find("map.retry", in: app).tap()
        waitFor("no failure") { !self.any("map.retry", in: app).exists }
        XCTAssertTrue(find("map.view", in: app, below: false).exists)
    }

    func testSpanishMapAndItsLicenses() {
        let app = launch(language: "es", region: "es_US")
        app.reach("discovery.map").tap()
        let map = find("map.view", in: app)
        waitFor("the counts") { map.label.contains("Illinois: 17 solicitudes") }
        XCTAssertTrue(map.label.contains("Estados"), map.label)

        app.tap("browse.about", toSee: "about.licenses")
        app.tap("about.licenses", toSee: "license.maplibre-native")
        app.tap("license.maplibre-native", toSee: "license.text")
    }

    private func launch(language: String = "en", region: String = "en_US") -> XCUIApplication {
        .launched(language: language, region: region, options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", server.address,
                                                                "-PatchworkWebOrigin", server.address])
    }

    private func any(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    private func waitFor(_ what: String, _ condition: @escaping () -> Bool) {
        let met = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in condition() }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [met], timeout: 30), .completed, what)
    }

    /// Like `reach`, but never drags the map itself, which would move it and not the page.
    private func find(_ identifier: String, in app: XCUIApplication, below: Bool = true) -> XCUIElement {
        let (element, map) = (any(identifier, in: app), any("map.view", in: app))
        for _ in 0..<12 where !(element.waitForExistence(timeout: 1) && element.isHittable) {
            let onMap = { (y: Double) in map.exists && (map.frame.minY...map.frame.maxY).contains(app.frame.height * y) }
            let starts = below ? [0.85, 0.6, 0.35] : [0.25, 0.5, 0.75]
            let start = starts.first { !onMap($0) } ?? starts[0]
            let end = below ? max(0.12, start - 0.4) : min(0.88, start + 0.4)
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: start))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: end)))
        }
        XCTAssertTrue(element.exists && element.isHittable, "Cannot find \(identifier)")
        return element
    }
}
