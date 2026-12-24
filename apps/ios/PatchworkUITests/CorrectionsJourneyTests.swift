import XCTest

/// Reports about a listing, against the shared correction fixtures served in place of the API.
final class CorrectionsJourneyTests: XCTestCase {
    private let waiting = "corrections.status.22222222-2222-4222-8222-222222222222"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testAVisitorRetriesAReportAndFollowsItWithItsReceipt() throws {
        let server = try DiscoveryServer()
        defer { server.stop() }
        server.serve("/query/directory", server.fixture("listing-detail"))
        server.serve("/query/directory-resource", server.fixture("listing-detail"))
        server.serve("/resource-corrections", server.fixture("error-internal"), status: 500)
        server.serve("/resource-corrections/status", server.fixture("correction-status"))
        let app = XCUIApplication.launched(options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", server.address])
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        app.tap("discovery.card", toSee: "listing.title")

        // A second tap would close the form again, so it is tapped only while it is closed.
        let open = app.reach("corrections.report.open")
        for _ in 0..<3 where open.value as? String != "Shown" {
            open.tap()
            _ = XCTWaiter().wait(for: [expect(open, "value == %@", "Shown")], timeout: 5)
        }
        app.type("The fictional kitchen now opens on Saturdays.", into: "corrections.explanation")

        // No usable answer: the receipt shows, and sending again repeats it.
        app.tap("corrections.submit", toSee: "corrections.unanswered")
        let receipt = app.reach("corrections.code").label
        XCTAssertEqual(receipt.count, 64)
        server.serve("/resource-corrections", server.fixture("correction-submitted"))
        _ = app.reachAbove("corrections.submit")
        app.tap("corrections.submit", toSee: "corrections.sent")
        XCTAssertEqual(app.reach("corrections.code").label, receipt)
        app.reach("corrections.copy").tap()
        wait(for: [expect(app.element("corrections.copy"), "label == %@", "Copied")], timeout: 10)

        app.reach("corrections.check").tap()
        XCTAssertEqual(app.reach(waiting).label, "More information requested")
        app.type("Saturdays from ten until two.", into: "corrections.followup.explanation")
        server.serve("/resource-corrections/respond", server.fixture("correction-responded"))
        server.serve("/resource-corrections/status", server.fixture("correction-status")
            .replacingOccurrences(of: "needs-information", with: "applied"))
        app.reach("corrections.followup.send").tap()
        XCTAssertEqual(app.reach("corrections.followup.message").label, "Your additional information was sent.")
        wait(for: [expect(app.reachAbove(waiting), "label == %@", "Correction applied")], timeout: 10)

        // A receipt the server no longer knows shows no report.
        server.serve("/resource-corrections/status",
                     #"{"error":{"code":"RECEIPT_NOT_FOUND","message":"Fixture"}}"#, status: 404)
        _ = app.reachAbove("corrections.check")
        app.tap("corrections.check", toSee: "corrections.lookup.message")
        XCTAssertEqual(app.reach("corrections.lookup.message").label, "This receipt is unavailable or expired.")
        XCTAssertFalse(app.element(waiting).exists)
    }

    /// In Spanish: a member needs no receipt.
    func testAMemberFindsTheirReportsAndAnswersTheReviewer() throws {
        let server = FixtureServer()
        let mine = FixtureServer.fixture("correction-mine")
        let responded = FixtureServer.fixture("correction-responded")
        var answers: [[String: Any]] = []
        server.feature = { method, path, body in
            switch (method, path) {
            case ("GET", "/resource-corrections"): return (200, mine)
            case ("POST", "/resource-corrections/respond"):
                answers.append(body)
                return (200, responded)
            default: return nil
            }
        }
        server.skipConsent()
        try server.start()
        defer {
            // The Keychain outlives the app, and the other tests expect a signed-out phone.
            let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
            app.openAccount()
            if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
            server.stop()
        }

        let app = XCUIApplication.launched(options: ["-appLanguage", "es"])
        app.signInAfresh(toSee: "corrections.mine.open")
        app.tap("corrections.mine.open", toSee: "corrections.mine.refresh")
        XCTAssertEqual(app.reach("corrections.status.33333333-3333-4333-8333-333333333333").label,
                       "Corrección aplicada")
        XCTAssertEqual(app.reach(waiting).label, "Se solicita más información")
        app.type("Saturdays from ten until two.", into: "corrections.followup.explanation")
        app.reach("corrections.followup.send").tap()
        XCTAssertEqual(app.reach("corrections.followup.message").label, "Tu información adicional se envió.")
        XCTAssertEqual(answers.first?["id"] as? String, "22222222-2222-4222-8222-222222222222")
        XCTAssertNil(answers.first?["receipt"])
        XCTAssertEqual(server.violations, [])
    }

    private func expect(_ element: XCUIElement, _ format: String, _ value: String) -> XCTNSPredicateExpectation {
        XCTNSPredicateExpectation(predicate: NSPredicate(format: format, value), object: element)
    }
}
