import XCTest

/// A block from a connection and a paused service, against servers inside the test.
final class SafetyJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var signedIn = false
    private var blocks = 0

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        guard signedIn else { return }
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testALostBlockIsNotShownAsDoneAndTheSecondTryClearsTheConnection() throws {
        signedIn = true
        server.feature = { [unowned self] method, path, _ in self.answer(method, path) }
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.inbox", toSee: "inbox.connection")
        app.tap("inbox.connection", toSee: "inbox.summary")
        app.tap("safety.block", toSee: "safety.block.name")
        XCTAssertEqual(app.element("safety.block.name").label, "@helper.example.test")
        XCTAssertTrue(app.reach("safety.block.lasting").label.contains("You cannot see your blocks or undo one"))
        app.tap("safety.block.confirm", toSee: "safety.block.message")
        XCTAssertTrue(app.element("safety.block.message").label.contains("may or may not be in place"))

        app.reach("safety.block.confirm").tap()
        let blocked = NSPredicate(format: "label BEGINSWITH 'Person blocked.'")
        XCTAssertTrue(app.staticTexts.matching(blocked).firstMatch.waitForExistence(timeout: 10), app.debugDescription)
        app.tap("safety.close", toSee: "account.inbox")
        app.tap("account.inbox", toSee: "inbox.connections.none")
        let keys = server.requests.filter { $0.hasPrefix("POST /blocks ") }.compactMap {
            $0.components(separatedBy: "\r\n").first { $0.lowercased().hasPrefix("idempotency-key:") }
        }
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(Set(keys).count, 1)
        XCTAssertEqual(server.violations, [])
    }

    func testAPauseIsShownAndAVisitorIsToldToSignInInSpanish() throws {
        let browse = try DiscoveryServer()
        defer { browse.stop() }
        browse.serve("/status", browse.fixture("service-status-paused"))
        let app = XCUIApplication.launched(language: "es", region: "es_US",
                                           options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", browse.address])
        XCTAssertTrue(app.element("restriction.service").waitForExistence(timeout: 30), app.debugDescription)
        app.tap("discovery.card", toSee: "discovery.detailTitle")
        XCTAssertEqual(app.reach("safety.signIn").label,
                       "Inicia sesión para reportar esta publicación o bloquear a quien la publicó.")
        XCTAssertFalse(app.element("safety.report").exists)
        app.openAccount()
        app.tap("safety.open", toSee: "safety.listUnavailable")
        XCTAssertEqual(app.reach("service.state").label, "Patchwork está temporalmente en modo de solo lectura.")
        XCTAssertTrue(app.reach("service.message").label.hasPrefix("Fictional pause"))
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/coordination/mine"):
            var mine = fixture("inbox-mine")
            if blocks > 1 { mine["connections"] = [[String: Any]]() }
            return (200, mine)
        case ("GET", "/inbox"):
            return (200, fixture("inbox"))
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"):
            return (200, fixture("coordination-post"))
        case ("POST", "/blocks"):
            // The first answer is lost.
            blocks += 1
            if blocks == 1 { return (500, ["error": ["code": "REQUEST_FAILED", "message": "fictional"]]) }
            return (201, fixture("safety-answers")["blocked"] as? [String: Any] ?? [:])
        default:
            return nil
        }
    }

    /// The server's own answer, with the member signed in here as the one who asked.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture"])
    }
}
