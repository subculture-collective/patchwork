import XCTest

/// The first screen against the shared API fixtures, served on this machine in place of the API.
final class HomeJourneyTests: XCTestCase {
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
    }

    override func tearDown() {
        server.stop()
    }

    func testAZIPShowsWhatIsNearbyAndLeadsIntoTheDirectory() {
        list("discovery-resources-nearby", "feed-area")
        let app = launch()
        _ = app.reach("home.checked")
        XCTAssertTrue(app.reachAbove("home.near").label.localizedCaseInsensitiveContains("Downtown Chicago"))

        app.type("00000\n", into: "home.zip")
        XCTAssertTrue(app.reach("home.zipError").label.hasPrefix("Enter a valid"))
        XCTAssertTrue(app.reach("home.checked").exists)
        XCTAssertFalse(server.requested("postalCode=00000"))

        let delete = String(repeating: XCUIKeyboardKey.delete.rawValue, count: 5)
        _ = app.reachAbove("home.zip")
        app.type(delete + "60601\n", into: "home.zip")
        let request = app.reach("home.request")
        XCTAssertTrue(request.label.contains("Share spare groceries"), request.label)
        XCTAssertTrue(server.requested("postalCode=60601"))
        XCTAssertTrue(app.reachAbove("home.near").label.localizedCaseInsensitiveContains("60601"))
        let place = app.reach("home.place")
        XCTAssertTrue(place.label.contains("Fictional Community Kitchen"), place.label)
        XCTAssertTrue(place.label.contains("Source last checked"), place.label)

        app.tap("home.place", toSee: "listing.title")
        openHome(app)
        _ = app.reachAbove("home.request")
        app.tap("home.request", toSee: "discovery.detailTitle")
        XCTAssertEqual(app.reach("discovery.detailTitle").label, "Share spare groceries")
        openHome(app)
        app.tap("home.directory", toSee: "discovery.kind")
        XCTAssertTrue(app.reach("discovery.card").label.contains("Fictional Community Kitchen"))
        // The directory carries the crisis lines too.
        XCTAssertTrue(app.reach("crisis.211").exists)

        // Without an answer, a searched area shows its saved copy and says so.
        server.mode = .failing
        openHome(app)
        XCTAssertTrue(app.reachAbove("home.stale").label.contains("Could not refresh"))
        // An area that was never searched has no copy, and is not called empty.
        _ = app.reachAbove("home.zip")
        app.type(delete + "01001\n", into: "home.zip")
        XCTAssertTrue(app.reach("home.error").label.contains("could not be loaded"))
        XCTAssertFalse(app.element("home.empty").exists)

        server.mode = .answering
        list("feed-empty", "feed-empty")
        app.tap("home.retry", toSee: "home.empty")
        XCTAssertEqual(app.element("home.empty").label, "Nothing is listed in this area yet.")
    }

    func testCrisisLinesAndPolicyLinksAreThereWhileNothingAnswers() {
        server.mode = .silent
        let app = launch()
        for number in ["911", "988", "211"] {
            let line = app.reach("crisis.\(number)")
            XCTAssertTrue(line.label.hasPrefix("Call \(number)") && line.isEnabled, line.label)
        }
        for link in ["home.terms", "home.privacy", "home.guidelines", "home.support"] {
            XCTAssertTrue(app.reach(link).isEnabled, link)
        }
        XCTAssertFalse(XCUIApplication(bundleIdentifier: "com.apple.springboard").alerts.firstMatch.exists)
    }

    func testTheWaysInAskForASignInOnlyWhereOneIsNeeded() {
        list("discovery-resources-nearby", "feed-area")
        let app = launch()
        for way in ["home.ask", "home.offer", "home.service"] {
            app.tap(way, toSee: "home.signIn")
            openHome(app)
        }
        // Browsing needs no account.
        _ = app.reachAbove("home.seeNearby")
        app.tap("home.seeNearby", toSee: "discovery.kind")
        XCTAssertTrue(app.reach("discovery.card").exists)
    }

    func testTheFirstScreenReadsInSpanishAtTheLargestTextSize() {
        server.mode = .silent
        let app = launch(language: "es", region: "es_US",
                         options: ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        XCTAssertEqual(app.tabBars.buttons.element(boundBy: 0).label, "Inicio")
        for number in ["911", "988", "211"] {
            let line = app.reach("crisis.\(number)")
            XCTAssertTrue(line.label.hasPrefix("Llamar al \(number)"), line.label)
        }
        XCTAssertEqual(app.reach("home.ask").label, "Pedir ayuda")
    }

    /// Lists these fixtures as the places and the requests.
    private func list(_ places: String, _ requests: String) {
        server.serve("/query/directory", server.fixture(places))
        server.serve("/query/feed", server.fixture(requests))
    }

    private func launch(language: String = "en", region: String = "en_US", options: [String] = []) -> XCUIApplication {
        .launched(language: language, region: region,
                  options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", server.address] + options, tab: nil)
    }

    private func openHome(_ app: XCUIApplication) {
        let home = app.tabBars.buttons.element(boundBy: 0)
        XCTAssertTrue(home.waitForExistence(timeout: 30))
        home.tap()
    }
}
