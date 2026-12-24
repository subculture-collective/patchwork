import XCTest

/// Planning a trip from a listing against the shared API fixtures. A stand-in gives the phone's position,
/// so no permission dialog is involved.
final class TravelJourneyTests: XCTestCase {
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
        server.serve("/query/directory", server.fixture("listing-detail"))
        server.serve("/query/directory-resource", server.fixture("listing-detail"))
    }

    override func tearDown() {
        server.stop()
    }

    func testAListingPlansATripAndSaysWhenItCannot() {
        server.serve("/travel/plan", server.fixture("travel-plan"))
        let app = openListing(language: "system", resources: "Public resources",
                              options: ["-PatchworkPosition", "41.87811,-87.62977"])
        XCTAssertFalse(server.requested("/travel/plan"))
        app.tap("travel.plan", toSee: "travel.options")
        XCTAssertTrue(app.reach("travel.trip.0").label.contains("25 min"))
        XCTAssertTrue(app.reach("travel.leg.0.1").label.contains("Bus 22"))

        server.serve("/travel/plan", "{\"error\":{\"code\":\"ROUTING_UNAVAILABLE\"}}", status: 503)
        _ = app.reachAbove("travel.plan")
        app.tap("travel.plan", toSee: "travel.problem")
        XCTAssertTrue(app.reach("travel.problem").label.contains("temporarily unavailable"))
        XCTAssertTrue(app.reach("travel.directions").exists)
    }

    /// The language chosen in the app, on an English phone.
    func testARefusedPositionSendsNothingAndStillOffersDirections() {
        let app = openListing(language: "es", resources: "Recursos públicos",
                              options: ["-PatchworkLocationProblem", "denied"])
        app.tap("travel.plan", toSee: "travel.problem")
        XCTAssertTrue(app.reach("travel.problem").label.hasPrefix("No permitiste"))
        XCTAssertTrue(app.reach("travel.openSettings").exists)
        XCTAssertTrue(app.reach("travel.directions").exists)
        XCTAssertFalse(server.requested("/travel/plan"))
    }

    private func openListing(language: String, resources: String, options: [String]) -> XCUIApplication {
        let app = XCUIApplication.launched(
            options: ["-appLanguage", language, "-PatchworkAPIBaseURL", server.address] + options)
        app.reach("discovery.kind").tap()
        app.buttons[resources].tap()
        app.tap("discovery.card", toSee: "listing.title")
        return app
    }
}
