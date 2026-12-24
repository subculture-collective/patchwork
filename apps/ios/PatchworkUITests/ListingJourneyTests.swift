import XCTest

/// One public resource's page against the shared API fixtures: what it shows, what it leaves out
/// and the system sheets it opens.
final class ListingJourneyTests: XCTestCase {
    private let detail = "/query/directory-resource"
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
        server.serve("/query/directory", server.fixture("listing-detail"))
        server.serve(detail, server.fixture("listing-detail"))
    }

    override func tearDown() {
        server.stop()
    }

    func testTheListingFollowsEachAnswerAndShares() {
        let app = openResources(language: "system", named: "Public resources")
        app.tap("discovery.card", toSee: "listing.title")
        XCTAssertTrue(app.reach("listing.address").label.contains("100 Example Street"))
        XCTAssertTrue(app.reach("listing.hours").label.contains("Tuesdays"))
        XCTAssertTrue(app.reach("listing.confirmed").label.hasPrefix("The provider confirmed"))
        XCTAssertTrue(app.reach("listing.website").exists)
        XCTAssertEqual(app.reach("listing.call").label, "Call +1-202-555-0100")
        XCTAssertTrue(app.reach("listing.directions").exists)
        XCTAssertTrue(app.reach("listing.source").label.contains("Fictional source"))
        XCTAssertTrue(server.requested(detail + "?uri="))

        // The next answer withholds the address: nothing of the last one stays.
        server.serve(detail, server.fixture("listing-detail-no-address"))
        reopen(app)
        XCTAssertFalse(element("listing.address", in: app).exists)
        XCTAssertTrue(app.reach("listing.approximate").exists)
        XCTAssertFalse(element("listing.directions", in: app).exists)

        server.serve(detail, server.fixture("listing-detail")
            .replacingOccurrences(of: "https://resources.example.test/info", with: "javascript:alert(1)")
            .replacingOccurrences(of: "+1-202-555-0100", with: "988;ext=1"))
        reopen(app)
        XCTAssertTrue(app.reach("listing.noContact").exists)
        XCTAssertFalse(element("listing.website", in: app).exists)
        XCTAssertFalse(element("listing.call", in: app).exists)

        server.serve(detail, server.fixture("error-internal"), status: 404)
        reopen(app, toSee: "listing.error")
        XCTAssertTrue(element("listing.error", in: app).label.hasPrefix("This listing is not available"))
        XCTAssertFalse(element("listing.saved", in: app).exists)

        // Without an answer, the list's summary shows, and it has no address.
        server.serve(detail, server.fixture("error-internal"), status: 500)
        reopen(app, toSee: "listing.saved")
        XCTAssertFalse(element("listing.address", in: app).exists)
        server.serve(detail, server.fixture("listing-detail-expired"))
        app.tap("listing.retry", toSee: "listing.lastChecked")
        XCTAssertTrue(app.reach("listing.lastChecked").label.hasPrefix("Address last checked"))

        app.reach("listing.share").tap()
        assertSheetCovers("listing.share", in: app)
    }

    /// The language chosen in the app, on an English phone.
    func testTheListingReadsInTheChosenLanguageAndPrints() {
        let app = openResources(language: "es", named: "Recursos públicos")
        app.tap("discovery.card", toSee: "listing.title")
        XCTAssertEqual(app.reach("listing.call").label, "Llamar al +1-202-555-0100")
        app.reach("listing.print").tap()
        assertSheetCovers("listing.print", in: app)
    }

    private func openResources(language: String, named resources: String) -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", language, "-PatchworkAPIBaseURL", server.address])
        app.reach("discovery.kind").tap()
        app.buttons[resources].tap()
        return app
    }

    private func element(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    /// Goes back to the list and opens the listing again.
    private func reopen(_ app: XCUIApplication, toSee next: String = "listing.title") {
        for _ in 0..<3 {
            app.navigationBars.buttons.element(boundBy: 0).tap()
            if element("discovery.card", in: app).waitForExistence(timeout: 10) { break }
        }
        app.tap("discovery.card", toSee: next)
    }

    /// The system's share and print sheets cover the listing. What they hold differs between iOS versions.
    private func assertSheetCovers(_ identifier: String, in app: XCUIApplication) {
        let button = element(identifier, in: app)
        let covered = XCTNSPredicateExpectation(predicate: NSPredicate { _, _ in
            app.otherElements["ActivityListView"].exists || !(button.exists && button.isHittable)
        }, object: nil)
        wait(for: [covered], timeout: 30)
    }
}
