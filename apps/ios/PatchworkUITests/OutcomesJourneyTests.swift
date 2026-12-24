import XCTest

/// The outcome of a completed connection against a server inside the test.
final class OutcomesJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var app: XCUIApplication!
    private var tries = 0
    private var recorded = false

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [unowned self] method, path, _ in answer(method, path) }
        server.skipConsent()
        try server.start()
        app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.inbox", toSee: "inbox.refresh")
        app.tap("inbox.connection", toSee: "inbox.summary")
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testRecordsAnOutcomeAfterALostAnswer() {
        XCTAssertTrue(app.reach("outcomes.readers").label.contains("only to you"))
        choose("outcomes.outcome", "Partly successful")
        choose("outcomes.rating", "3 of 5")
        app.type("Half of the fictional groceries arrived.", into: "outcomes.comment")
        app.reach("outcomes.send").tap()
        XCTAssertTrue(app.reach("outcomes.notice").label.contains("did not confirm"))
        app.reachAbove("outcomes.send").tap()
        XCTAssertTrue(app.reachAbove("outcomes.recordedComment").label.contains("fictional groceries"))
        XCTAssertFalse(app.element("outcomes.send").exists)
        XCTAssertEqual(server.violations, [])
    }

    func testShowsWhatWasRecordedAndClearsItWhenTheSessionEnds() {
        recorded = true
        app.reachAbove("inbox.refresh").tap()
        XCTAssertTrue(app.reach("outcomes.recordedComment").label.contains("fictional groceries"))
        XCTAssertTrue(app.reach("crisis.988").exists)
        server.revoke()
        app.reachAbove("inbox.refresh").tap()
        XCTAssertTrue(app.element("auth.start").waitForExistence(timeout: 30))
        XCTAssertFalse(app.element("outcomes.recordedComment").exists)
        XCTAssertEqual(server.violations, [])
    }

    /// Opens a menu on the form and takes one of its answers.
    private func choose(_ identifier: String, _ answer: String) {
        app.reach(identifier).tap()
        let choice = app.buttons[answer]
        XCTAssertTrue(choice.waitForExistence(timeout: 10))
        choice.tap()
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/coordination/mine"):
            var mine = fixture("inbox-mine")
            if var connection = (mine["connections"] as? [[String: Any]])?.first {
                connection["status"] = "completed"
                mine["connections"] = [connection]
            }
            return (200, mine)
        case ("GET", "/inbox"): return (200, fixture("inbox"))
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"): return (200, fixture("coordination-post"))
        case ("GET", "/outcomes/mine"): return (200, recorded ? fixture("outcomes-mine") : ["feedback": [Any]()])
        case ("POST", "/outcomes"):
            tries += 1
            // The first answer is lost on the way.
            if tries == 1 { return (500, ["error": ["code": "INTERNAL_ERROR", "message": "fictional"]]) }
            recorded = true
            return (201, fixture("outcome-recorded"))
        default:
            return nil
        }
    }

    /// The server's own answer, with the member signed in here as the one who asked.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture"])
    }
}
