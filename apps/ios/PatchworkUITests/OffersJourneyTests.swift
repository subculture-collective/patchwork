import XCTest

/// Offers against the shared coordination fixtures served in place of the API.
final class OffersJourneyTests: XCTestCase {
    private var server: FixtureServer?
    private let coordination = CoordinationFixtures()

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    override func tearDown() {
        guard let server else { return }
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testBrowseAsksASignedOutPersonToSignInInSpanish() throws {
        let browse = try DiscoveryServer()
        defer { browse.stop() }
        browse.serve("/query/feed", browse.fixture("feed-global")
            .replacingOccurrences(of: "\"synthetic\"", with: "\"visitor-created\"")
            .replacingOccurrences(of: "\"offer\"", with: "\"request\""))
        let app = XCUIApplication.launched(language: "es", region: "es_US",
                                           options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", browse.address])
        app.tap("discovery.card", toSee: "discovery.detailTitle")
        app.tap("respond.open", toSee: "offers.signIn")
        let asked = app.element("offers.signIn").label
        XCTAssertTrue(asked.hasPrefix("Inicia sesión para responder"), asked)
        XCTAssertTrue(app.reach("auth.handle").exists)
    }

    func testAnOfferAsksForAProfileWaitsForTheServerAndIsWithdrawn() throws {
        coordination.answered()
        let app = try openOffers()
        app.tap("offers.sent", toSee: "offers.answer")
        app.type("I can bring fictional soup.", into: "offers.note")
        press("offers.respond", in: app, untilItSays: "Not sent. You need an active volunteer profile")
        XCTAssertTrue(app.reach("offers.profile").exists)
        press("offers.respond", in: app, untilItSays: "Patchwork did not confirm that change")
        press("offers.respond", in: app, untilItSays: "Your offer was sent.")
        press("offers.withdraw", in: app, untilItSays: "Withdrawn.")
        XCTAssertEqual(server?.violations, [])
    }

    func testTheOwnerSeesReasonsAcceptsAndHearsOfADecisionMadeElsewhere() throws {
        coordination.ownRequest()
        let app = try openOffers()
        app.tap("offers.own", toSee: "offers.post")
        let help = app.reach("offers.suggested.help").label
        XCTAssertTrue(help.contains("never assigns anyone automatically"), help)
        let asked = coordination.changes
        for _ in 0..<3 where coordination.changes == asked {
            app.reach("offers.suggest").tap()
            _ = app.element("offers.suggestion").waitForExistence(timeout: 10)
        }
        let suggestion = app.reach("offers.suggestion")
        XCTAssertTrue(suggestion.label.contains("Helps with: Food"), suggestion.label)

        let accept = "offers.accept.\(CoordinationFixtures.second)"
        let confirm = app.alerts.buttons["Accept"]
        for _ in 0..<3 where !confirm.exists {
            find(accept, in: app).tap()
            _ = confirm.waitForExistence(timeout: 5)
        }
        confirm.tap()
        XCTAssertTrue(says("Accepted. You can now see", in: app))
        XCTAssertTrue(app.reach("offers.full").exists)
        let other = app.element("offers.accept.\(CoordinationFixtures.third)")
        for _ in 0..<4 where !other.waitForExistence(timeout: 3) { app.swipeUp(velocity: .slow) }
        XCTAssertTrue(other.exists)
        XCTAssertFalse(other.isEnabled)

        let decline = "offers.decline.\(CoordinationFixtures.third)"
        press(decline, in: app, untilItSays: "Nothing was changed.")
        XCTAssertFalse(app.element(decline).exists)
        XCTAssertEqual(server?.violations, [])
    }

    private func openOffers() throws -> XCUIApplication {
        let server = FixtureServer()
        server.feature = { [coordination] in coordination.answer($0, $1, $2) }
        server.skipConsent()
        try server.start()
        self.server = server
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("offers.open", toSee: "offers.refresh")
        return app
    }

    private func says(_ start: String, in app: XCUIApplication) -> Bool {
        app.descendants(matching: .any).matching(identifier: "offers.notice")
            .matching(NSPredicate(format: "label BEGINSWITH %@", start)).firstMatch.waitForExistence(timeout: 20)
    }

    /// Taps a button that makes a change. A tap that was lost sent nothing, so it is safe to repeat.
    private func press(_ identifier: String, in app: XCUIApplication, untilItSays start: String,
                       file: StaticString = #filePath, line: UInt = #line) {
        let before = coordination.changes
        for _ in 0..<3 where coordination.changes == before {
            app.reach(identifier, file: file, line: line).tap()
            if says(start, in: app) { return }
        }
        XCTAssertTrue(says(start, in: app), "Nothing says \(start)", file: file, line: line)
    }

    /// Like `reach`, for something that may be above what is on screen.
    private func find(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        let element = app.element(identifier)
        for _ in 0..<6 where !(element.exists && element.isHittable) { app.swipeDown(velocity: .slow) }
        return app.reach(identifier)
    }
}

/// The fictional offers behind the server.
private final class CoordinationFixtures {
    static let second = "00000000-0000-4000-8000-000000000002"
    static let third = "00000000-0000-4000-8000-000000000003"

    /// The server answers on its own queue and the test reads on the main one.
    private let lock = NSLock()
    private var owner = "did:plc:fictionalowner"
    private var mine: [String: Any] = [:]
    private var count = 0

    /// The requests that asked for a change.
    var changes: Int { lock.withLock { count } }

    /// The member offered before, and the owner declined.
    func answered() {
        lock.withLock {
            mine = fixture("coordination-responder")
            change("offers", at: 0, ["status": "declined"])
        }
    }

    /// The member's own request with one place and two offers that wait.
    func ownRequest() {
        lock.withLock {
            owner = "did:plc:fixture"
            mine = fixture("coordination-owner")
            mine["offers"] = Array((mine["offers"] as? [[String: Any]] ?? []).dropFirst())
            mine["connections"] = [[String: Any]]()
            change("pickups", at: 0, ["helperCapacity": 1, "status": "open", "occupied": 0, "active": 0])
        }
    }

    func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        lock.withLock { () -> (Int, [String: Any])? in
            if method == "POST" { count += 1 }
            switch (method, path) {
            case ("GET", "/coordination/mine"):
                return (200, mine)
            case ("GET", "/query/aid-post"):
                return (200, fixture("coordination-post"))
            case ("POST", "/coordination/matches"):
                return (200, fixture("coordination-suggestions"))
            case ("POST", "/coordination/offers"):
                // The server first wants a profile, then its answer is lost, then it accepts the offer.
                if count == 1 { return (403, ["error": ["code": "ACTIVE_VOLUNTEER_PROFILE_REQUIRED", "message": "Fixture"]]) }
                if count == 2 { return (503, ["error": ["code": "UNAVAILABLE", "message": "Fixture"]]) }
                change("offers", at: 0, ["status": "pending"])
                return (201, fixture("coordination-offer-sent"))
            case ("POST", "/coordination/offer-decisions"):
                return decide(body["decision"] as? String)
            default:
                return nil
            }
        }
    }

    private func decide(_ decision: String?) -> (Int, [String: Any]) {
        var accepted = fixture("coordination-offer-accepted")
        var offer = accepted["offer"] as? [String: Any] ?? [:]
        switch decision {
        case "cancel":
            change("offers", at: 0, ["status": "cancelled"])
            offer["status"] = "cancelled"
            return (200, ["offer": offer])
        case "accept":
            change("offers", at: 0, ["status": "accepted"])
            change("pickups", at: 0, ["status": "assigned", "occupied": 1, "active": 1])
            var connection = accepted["connection"] as? [String: Any] ?? [:]
            connection["offerId"] = Self.second
            mine["connections"] = [connection]
            offer["id"] = Self.second
            accepted["offer"] = offer
            accepted["connection"] = connection
            return (200, accepted)
        default:
            // The other offer was settled on another device.
            change("offers", at: 1, ["status": "cancelled"])
            return (409, ["error": ["code": "OFFER_NOT_PENDING", "message": "Fixture"]])
        }
    }

    private func change(_ list: String, at index: Int, _ values: [String: Any]) {
        var rows = mine[list] as? [[String: Any]] ?? []
        guard rows.indices.contains(index) else { return }
        rows[index].merge(values) { $1 }
        mine[list] = rows
    }

    /// Read from the checkout: the simulator shares this machine's files. The server signs in another account.
    private func fixture(_ name: String) -> [String: Any] {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        let text = ((try? String(contentsOf: file, encoding: .utf8)) ?? "")
            .replacingOccurrences(of: "did:plc:fictionalowner", with: owner)
        return (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
    }
}
