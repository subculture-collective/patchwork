import XCTest

/// Claiming a listing and keeping it confirmed, against the shared fixtures served in place of the API.
final class StewardshipJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var stewardship: StewardshipFixtures!

    private let claims = "55555555-5555-4555-8555-55555555555"
    private let stewardships = "66666666-6666-4666-8666-66666666666"

    override func setUpWithError() throws {
        continueAfterFailure = false
        stewardship = StewardshipFixtures()
        server = FixtureServer()
        server.feature = { [stewardship] method, path, _ in stewardship?.answer(method, path) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testAListingIsClaimedFromItsPageAndShownAsWaiting() {
        let app = signedIn()
        app.tabBars.buttons.element(boundBy: 0).tap()
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        app.tap("discovery.card", toSee: "listing.title")
        app.tap("claim.start", toSee: "claim.representative")
        app.type("Fictional staff page naming me as coordinator.", into: "claim.evidence")
        app.reach("claim.submit").tap()

        XCTAssertTrue(app.reachAbove("claim.notice").label.hasPrefix("Claim submitted for review."))
        XCTAssertTrue(app.reach("claim.row.\(claims)1").label.contains("Pending review"))
        XCTAssertEqual(server.violations, [])
    }

    func testARevokedStewardshipIsNotOfferedAgainAndAnotherIsReconfirmed() {
        let app = signedIn()
        app.tap("stewardship.open", toSee: "stewardship.refresh")
        XCTAssertTrue(app.reach("stewardship.standing.\(stewardships)1").label.hasPrefix("Reconfirmation is due."))

        // Revoked since the screen was read.
        reconfirm("\(stewardships)1", in: app)
        XCTAssertEqual(app.reachAbove("stewardship.notice").label, "That stewardship is no longer there.")
        let revoked = app.reachAbove("stewardship.standing.\(stewardships)1")
        wait(for: [expect(revoked, "label BEGINSWITH 'Revoked.'")], timeout: 30)
        XCTAssertFalse(app.element("stewardship.reconfirm.\(stewardships)1").exists)

        reconfirm("\(stewardships)2", in: app)
        XCTAssertEqual(app.reachAbove("stewardship.notice").label, "Resource reconfirmed for 90 days.")
        let confirmed = app.reachAbove("stewardship.standing.\(stewardships)2")
        wait(for: [expect(confirmed, "label BEGINSWITH 'Confirmed.'")], timeout: 30)

        XCTAssertTrue(app.reach("claim.row.\(claims)2").label
            .contains("Review reason: The fictional letter does not name this location."))
        XCTAssertEqual(server.violations, [])
    }

    private func signedIn() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "stewardship.open")
        return app
    }

    /// Asked a second time before anything is sent.
    private func reconfirm(_ id: String, in app: XCUIApplication) {
        app.reach("stewardship.reconfirm.\(id)").tap()
        let question = app.alerts["Reconfirm this resource?"]
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Reconfirm resource"].tap()
    }

    private func expect(_ element: XCUIElement, _ format: String) -> XCTNSPredicateExpectation {
        XCTNSPredicateExpectation(predicate: NSPredicate(format: format), object: element)
    }
}

/// The fictional claims and stewardships behind the server, for the owner of one organization. It is
/// only used on the server's own queue.
private final class StewardshipFixtures {
    private var claimed = false
    private lazy var stewardships = list("stewardship-list", "stewardships")

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/organizations/mine"):
            return (200, ["organizations": Array(list("organization-mine", "organizations").suffix(1))])
        case ("GET", "/organizations/members"):
            return (200, fixture("organization-members"))
        case ("GET", "/identity/handles"):
            return (200, fixture("identity-handles"))
        case ("GET", "/organizations/resource-claims"):
            // Nothing was claimed until this account claims.
            let all = list("resource-claim-list", "claims")
            return (200, ["claims": claimed ? all : Array(all.dropFirst()), "reviewer": false])
        case ("POST", "/organizations/resource-claims"):
            claimed = true
            return (200, fixture("resource-claim-submitted"))
        case ("GET", "/organizations/resources"):
            return (200, fixture("stewardship-resources"))
        case ("GET", "/organizations/stewardships"):
            return (200, ["stewardships": stewardships])
        case ("POST", "/organizations/stewardships/reconfirm"):
            // The first try finds it revoked; the next one is for another listing.
            if stewardships.first?["status"] as? String != "revoked" {
                stewardships[0]["status"] = "revoked"
                return (404, ["error": ["code": "STEWARDSHIP_NOT_FOUND", "message": "Fixture"]])
            }
            stewardships[1]["status"] = "active"
            stewardships[1]["reconfirmDueAt"] = "2099-01-01T12:00:00.000Z"
            return (200, ["stewardship": stewardships[1]])
        default:
            return nil
        }
    }

    private func list(_ name: String, _ key: String) -> [[String: Any]] {
        fixture(name)[key] as? [[String: Any]] ?? []
    }

    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture"])
    }
}
