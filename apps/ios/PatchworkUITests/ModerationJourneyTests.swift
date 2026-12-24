import XCTest

/// A decision about a report and a pause, against a server inside the test.
final class ModerationJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var signedIn = false
    private var decided = false

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        guard signedIn else { return }
        server.stop()
    }

    private func openModeration(language: String = "en", region: String = "en_US") throws -> XCUIApplication {
        signedIn = true
        server.role = "moderator"
        server.feature = { [unowned self] method, path, _ in self.answer(method, path) }
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(language: language, region: region,
                                           options: ["-appLanguage", "system", "-PatchworkUnlock", "passes"])
        app.signInAfresh()
        app.tap("moderation.open", toSee: "moderation.pause")
        return app
    }

    func testAModeratorDecidesAReportWithAReasonAndSeesItInTheAuditTrail() throws {
        let app = try openModeration()
        app.tap("moderation.case.0", toSee: "moderation.name")
        XCTAssertFalse(app.reach("moderation.action.delist").isEnabled)
        app.type("Fictional reason", into: "moderation.reason")
        app.tap("moderation.action.delist", toSee: "review.confirm")
        XCTAssertTrue(app.reach("moderation.effect").label.hasPrefix("People no longer see this in lists"))
        app.tap("review.confirm", toSee: "moderation.notice")
        XCTAssertEqual(app.reachAbove("moderation.notice").label, "Your decision was recorded.")
        XCTAssertTrue(app.reach("moderation.entry").label.contains("it asks for payment first"))
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("POST /moderation/policy/apply ") }.count, 1)
        XCTAssertEqual(server.violations, [])
    }

    func testAPauseAsksFirstAndThenShowsOnEveryScreenInSpanish() throws {
        let app = try openModeration(language: "es", region: "es_US")
        app.tap("moderation.pause", toSee: "pause.state")
        let running = NSPredicate(format: "label == 'Patchwork está funcionando. No está en pausa.'")
        XCTAssertTrue(app.staticTexts.matching(running).firstMatch.waitForExistence(timeout: 10), app.debugDescription)
        let reason = app.reach("pause.reason.integrity")
        let control = reason.switches.firstMatch
        (control.exists ? control : reason).tap()
        app.tap("pause.ask", toSee: "review.confirm")
        XCTAssertFalse(server.requests.contains { $0.hasPrefix("POST /maintenance/") })
        app.tap("review.confirm", toSee: "pause.notice")
        XCTAssertEqual(app.reachAbove("pause.state").label,
                       "Patchwork está en pausa: es de solo lectura para todas las personas.")
        XCTAssertTrue(app.element("restriction.service").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertEqual(server.violations, [])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/moderation/queue"): return (200, FixtureServer.fixture("moderation-queue"))
        case ("POST", "/moderation/state"):
            if decided { return (200, FixtureServer.fixture("moderation-decided")) }
            let cases = FixtureServer.fixture("moderation-queue")["results"] as? [[String: Any]]
            return (200, ["item": cases?.first ?? [:]])
        case ("POST", "/moderation/audit"):
            return (200, decided ? FixtureServer.fixture("moderation-audit") : ["total": 0, "results": [String]()])
        case ("POST", "/moderation/policy/apply"):
            decided = true
            return (200, FixtureServer.fixture("moderation-decided"))
        case ("GET", "/maintenance"): return (200, FixtureServer.fixture(server.serviceStatus))
        case ("POST", "/maintenance/declare"):
            server.serviceStatus = "service-status-paused"
            return (200, FixtureServer.fixture(server.serviceStatus))
        default: return nil
        }
    }
}
