import XCTest

/// The inbox and one connection against a server inside the test, up to the handoff being completed.
final class InboxJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var app: XCUIApplication!
    private var completed = false
    private var read = false
    private var locationRequests: [String] = []

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [unowned self] method, path, _ in answer(method, path) }
        server.skipConsent()
        try server.start()
        app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.inbox", toSee: "inbox.refresh")
    }

    override func tearDown() { server.stop() }

    func testCompletesAConnectionAfterAsking() {
        XCTAssertTrue(app.reach("inbox.connection").label.contains("@helper.example.test"))
        app.tap("inbox.connection", toSee: "inbox.summary")
        app.reach("inbox.complete").tap()
        let question = app.alerts.firstMatch
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        question.buttons["Go back"].tap()
        XCTAssertFalse(completed)
        app.reach("inbox.complete").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        question.buttons["Complete handoff"].tap()
        XCTAssertEqual(app.reach("inbox.notice").label, "The handoff is completed.")
        XCTAssertTrue(completed)
        XCTAssertFalse(app.element("inbox.complete").exists)
        XCTAssertEqual(server.violations, [])
    }

    func testMarksAnEntryReadAndClearsTheScreenWhenTheSessionEnds() {
        app.reach("inbox.entry.read").tap()
        XCTAssertEqual(app.reach("inbox.notice").label, "Marked as read.")
        let refresh = app.reachAbove("inbox.refresh")
        server.revoke()
        refresh.tap()
        XCTAssertTrue(app.element("auth.start").waitForExistence(timeout: 30))
        XCTAssertFalse(app.element("inbox.entry").exists)
        XCTAssertEqual(server.violations, [])
    }

    /// No server has a relay today, so this is all that anyone can see of it.
    func testSaysThatSharingAnExactLocationIsNotAvailable() {
        app.tap("inbox.connection", toSee: "inbox.summary")
        app.tap("location.open", toSee: "location.with")
        XCTAssertTrue(app.element("location.with").label.contains("@helper.example.test"))
        app.tap("location.start", toSee: "location.status")
        let status = app.element("location.status")
        let unavailable = NSPredicate(format: "label BEGINSWITH %@", "Sharing an exact location is not available")
        wait(for: [expectation(for: unavailable, evaluatedWith: status)], timeout: 10)
        XCTAssertFalse(app.element("location.start").exists)
        XCTAssertEqual(locationRequests, ["POST /location/consent"])
        XCTAssertEqual(server.violations, [])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        if path.hasPrefix("/location/") { locationRequests.append("\(method) \(path)") }
        switch (method, path) {
        case ("GET", "/coordination/mine"):
            var mine = fixture("inbox-mine")
            if completed, var connection = (mine["connections"] as? [[String: Any]])?.first {
                connection["status"] = "completed"
                mine["connections"] = [connection]
            }
            return (200, mine)
        case ("GET", "/inbox"):
            var inbox = fixture("inbox")
            if read, var items = inbox["items"] as? [[String: Any]] {
                items[0]["readAt"] = "2026-12-01T12:00:00.000Z"
                inbox["items"] = items
                inbox["unread"] = 1
            }
            return (200, inbox)
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"):
            return (200, fixture("coordination-post"))
        case ("POST", "/location/consent"):
            return (503, ["error": ["code": "LOCATION_RELAY_UNAVAILABLE", "message": "Fictional"]])
        case ("POST", "/inbox/read"):
            read = true
            return (200, fixture("inbox-read"))
        case ("POST", "/coordination/connections"):
            completed = true
            return (200, fixture("inbox-connection-completed"))
        default:
            return nil
        }
    }

    /// The server's own answer, with the member signed in here as the one who asked.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture"])
    }
}
