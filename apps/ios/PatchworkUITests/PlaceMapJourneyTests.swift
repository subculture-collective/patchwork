import XCTest

/// The map of public places against a local site with the small archive around Chicago and invented places.
final class PlaceMapJourneyTests: XCTestCase {
    private static let archivePath = "/tiles/us.\(String(repeating: "0", count: 64)).pmtiles"
    private static let places = "/query/resource-map"
    private static let detail = "/query/directory-resource"
    private static let catalog = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource"
    private static let kitchen = "\(catalog)/fictional-community-kitchen"
    private static let clinic = "\(catalog)/fictional-clinic"
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
        // Read from the checkout: the simulator shares this machine's files.
        let archive = try Data(contentsOf: URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../android/app/src/androidTest/assets/map-test/chicago.pmtiles").standardizedFileURL)
        server.serve(Self.archivePath, archive, ranges: true)
        server.serve("/query/directory", server.fixture("discovery-resources-nearby"))
        server.serve(Self.places, server.fixture("resource-map"))
        server.serve(Self.detail, server.fixture("listing-detail"))
    }

    override func tearDown() {
        server.stop()
    }

    func testAPinOpensItsPlaceUntilItsApprovalEnds() {
        // The searched ZIP's own point, so that the pin is in the middle of the map.
        server.serve(Self.places, """
            {"total":2,"mapped":1,"cells":[{"latitude":41.84962,"longitude":-87.67019,"count":1,"west":-87.67019,"east":-87.67019,
            "south":41.84962,"north":41.84962,"members":[{"uri":"\(Self.kitchen)","name":"Fictional Community Kitchen"}]}]}
            """)
        let app = openMap(zip: "60608")
        let map = app.reachPastMap("map.view")
        waitFor("a drawn map with one place") { map.label.contains("1 place in this view") && !app.element("map.loading").exists }
        XCTAssertTrue(app.reachPastMap("places.others").label.hasPrefix("1 more match"))
        XCTAssertEqual(app.reachPastMap("places.at.\(Self.kitchen)").label, "Fictional Community Kitchen")
        let title = app.element("listing.title")
        // The pin is in the middle of the whole map, of which the bar can hide the upper half.
        let middle = app.reachPastMap("map.view", below: false).coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        for _ in 0..<5 where middle.screenPoint.y < app.navigationBars.firstMatch.frame.maxY {
            app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7)))
        }
        // The pin appears a moment after the base map.
        for _ in 0..<5 where !title.exists {
            middle.tap()
            _ = title.waitForExistence(timeout: 3)
        }
        XCTAssertEqual(title.label, "Fictional Community Kitchen")

        server.serve(Self.places, #"{"total":2,"mapped":0,"cells":[]}"#)
        app.navigationBars.buttons.element(boundBy: 0).tap()
        waitFor("no place") { map.exists && map.label.contains("0 places in this view") }
        XCTAssertFalse(app.element("places.at.\(Self.kitchen)").exists)
    }

    func testPlacesAtOneAddressAndTheAreaOnTheMap() {
        server.serve(Self.detail, server.fixture("listing-detail").replacingOccurrences(of: Self.kitchen, with: Self.clinic))
        let app = openMap(zip: "60608")
        app.reachPastMap("places.at.-88.4,42.4,-88.4,42.4").tap()
        let clinic = app.reachPastMap("places.member.\(Self.clinic)")
        waitFor("the source of the clinic") { clinic.label.contains("Source: Fictional source") }
        XCTAssertTrue(clinic.label.contains("The provider confirmed"), clinic.label)

        app.reachPastMap("places.searchArea", below: false).tap()
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(app.reachAbove("places.areaActive").exists)
    }

    func testWithoutTilesTheSpanishListWorksAndTriesAgain() {
        // Not a byte range, so the app takes it for a failure.
        server.serve(Self.archivePath, Data(), ranges: false)
        server.serve(Self.places, server.fixture("error-internal"), status: 500)
        let app = openMap(language: "es", region: "es_US")
        XCTAssertTrue(app.reachPastMap("map.unavailable").exists)
        XCTAssertTrue(app.reachPastMap("places.failed").label.hasPrefix("No se pudieron cargar los lugares"))
        server.serve(Self.places, server.fixture("resource-map"))
        // The map itself fails again, and the places do not need it.
        app.reachPastMap("map.retry").tap()
        XCTAssertEqual(app.reachPastMap("places.mapped").label, "6 lugares en esta vista.")
        let search = app.reachPastMap("places.searchArea", below: false)
        XCTAssertEqual(search.label, "Buscar en esta zona")
        XCTAssertFalse(search.isEnabled, "the whole country is wider than one search")
        app.reachPastMap("places.at.\(Self.kitchen)").tap()
        XCTAssertTrue(app.element("listing.title").waitForExistence(timeout: 30))
    }

    /// From Home, as a person gets there.
    private func openMap(zip: String = "", language: String = "en", region: String = "en_US") -> XCUIApplication {
        let app = XCUIApplication.launched(language: language, region: region, options: [
            "-appLanguage", "system", "-PatchworkAPIBaseURL", server.address, "-PatchworkWebOrigin", server.address,
        ], tab: nil)
        if !zip.isEmpty {
            app.type(zip + "\n", into: "home.zip")
            waitFor("the ZIP's area") { app.element("home.near").label.contains(zip) }
        }
        app.tap("home.map", toSee: "discovery.kind")
        return app
    }

    private func waitFor(_ what: String, _ condition: @escaping () -> Bool) {
        let met = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in condition() }, object: nil)
        XCTAssertEqual(XCTWaiter.wait(for: [met], timeout: 30), .completed, what)
    }
}
