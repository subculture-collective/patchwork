import XCTest

/// The time window of a connection against a server inside the test, from the shared wire fixtures.
final class SchedulingJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var app: XCUIApplication!
    /// The fixture that is the connection's window, or nil for none.
    private var window: String? = "scheduling-proposed"
    private var conflict = true
    private var changes: [[String: Any]] = []

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [unowned self] method, path, body in answer(method, path, body) }
        server.skipConsent()
        try server.start()
        app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.inbox", toSee: "inbox.refresh")
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testAcceptsAfterAConflictAndAsksBeforeCancelling() {
        app.tap("inbox.connection", toSee: "inbox.summary")
        XCTAssertEqual(app.reach("scheduling.status").label, "Proposed")
        app.reach("scheduling.accept").tap()
        expectNotice("overlaps")
        app.reach("scheduling.accept").tap()
        expectNotice("The window is confirmed.")
        app.reach("scheduling.cancel").tap()
        let question = app.alerts.firstMatch
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        question.buttons["Go back"].tap()
        XCTAssertEqual(changes.count, 2)
        app.reach("scheduling.cancel").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        question.buttons["Cancel confirmed window"].tap()
        expectNotice("The confirmed window is cancelled.")
        XCTAssertFalse(app.element("scheduling.propose").exists)
        XCTAssertEqual(changes.compactMap { $0["action"] as? String }, ["accept", "accept", "cancel"])
        XCTAssertEqual(server.violations, [])
    }

    func testProposesAWindowWithThePhonesZone() {
        window = nil
        app.tap("inbox.connection", toSee: "inbox.summary")
        // The times offered first are the next full hour and the one after it.
        app.reach("scheduling.start").tap()
        XCTAssertTrue(app.reach("scheduling.start.offset").exists)
        app.reach("scheduling.end").tap()
        XCTAssertTrue(app.reach("scheduling.end.offset").exists)
        app.reach("scheduling.propose").tap()
        expectNotice("Proposal sent.")
        XCTAssertEqual(changes.count, 1)
        XCTAssertFalse((changes.first?["timezone"] as? String ?? "").isEmpty)
        XCTAssertNotNil((changes.first?["startAt"] as? String)?.wholeMatch(of: #/.{19}[+-][0-9]{2}:[0-9]{2}/#))
        XCTAssertEqual(server.violations, [])
    }

    /// The words about the last change, once they say `text`.
    private func expectNotice(_ text: String, file: StaticString = #filePath, line: UInt = #line) {
        let notice = app.reachAbove("scheduling.notice", file: file, line: line)
        let said = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label CONTAINS %@", text), object: notice)
        XCTAssertEqual(XCTWaiter().wait(for: [said], timeout: 10), .completed, notice.label, file: file, line: line)
    }

    private func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/coordination/windows"):
            return (200, ["windows": window.map { [fixture($0)["window"] ?? [:]] } ?? []])
        case ("POST", "/coordination/windows"):
            changes.append(body)
            window = "scheduling-proposed"
            return (201, fixture("scheduling-proposed"))
        case ("POST", "/coordination/window-decisions"):
            changes.append(body)
            if body["action"] as? String == "accept", conflict {
                conflict = false
                let refusal = fixture("scheduling-refusals")["conflict"] as? [String: Any] ?? [:]
                return (refusal["status"] as? Int ?? 500, ["error": ["code": refusal["code"], "message": "fictional"]])
            }
            let next = body["action"] as? String == "accept" ? "scheduling-confirmed" : "scheduling-cancelled"
            window = next
            return (200, fixture(next))
        case ("GET", "/coordination/mine"): return (200, fixture("inbox-mine"))
        case ("GET", "/inbox"): return (200, fixture("inbox"))
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"): return (200, fixture("coordination-post"))
        default: return nil
        }
    }

    /// The server's own answer, with the member signed in here as the one who asked.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture"])
    }
}
