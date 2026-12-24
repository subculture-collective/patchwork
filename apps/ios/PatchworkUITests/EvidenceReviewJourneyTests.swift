import XCTest

/// Reviewing an exact address and a piece of evidence, against a server inside the test.
final class EvidenceReviewJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private let file = "00000006-1111-4111-8111-111111111111"
    private var signedIn = false

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        guard signedIn else { return }
        server.stop()
    }

    private func openReview(language: String = "en", region: String = "en_US") throws -> XCUIApplication {
        signedIn = true
        server.role = "moderator"
        server.feature = { [unowned self] method, path, _ in self.answer(method, path) }
        server.download = { [unowned self] path in
            path == "/attachments/content/\(file)" ? "%PDF-1.4\ntrailer<<>>\n%%EOF" : nil
        }
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(language: language, region: region,
                                           options: ["-appLanguage", "system", "-PatchworkUnlock", "passes"])
        app.signInAfresh()
        app.tap("moderation.open", toSee: "moderation.pause")
        app.tap("evidence.open", toSee: "evidence.refresh")
        return app
    }

    func testAnAddressShowsOnlyInItsRequestAndAHeldApprovalIsSaidToBeHeld() throws {
        let app = try openReview()
        let street = app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Fictional Way'")).firstMatch
        _ = app.reach("evidence.address.0")
        XCTAssertFalse(street.exists, app.debugDescription)
        app.tap("evidence.address.0", toSee: "evidence.look")
        XCTAssertTrue(app.reach("evidence.street").label.contains("6 Fictional Way"))
        app.type("Fictional reason", into: "evidence.reason")
        app.tap("evidence.choice.approveAddress", toSee: "review.confirm")
        XCTAssertTrue(app.reach("evidence.effect").label.hasPrefix("Anyone can then see this address"))
        app.tap("review.confirm", toSee: "evidence.notice")
        XCTAssertTrue(app.reachAbove("evidence.notice").label.hasPrefix("The address was not approved."))
        XCTAssertEqual(server.violations, [])
    }

    func testAFileOpensAndACaseThatChangedIsRefusedInSpanishAndKeepsTheReason() throws {
        let app = try openReview(language: "es", region: "es_US")
        app.tap("evidence.application.1", toSee: "evidence.look")
        app.type("Motivo ficticio", into: "evidence.reason")
        app.tap("evidence.open.0", toSee: "attachments.close")
        app.tap("attachments.close", toSee: "evidence.open.0")
        app.tap("evidence.choice.deny", toSee: "review.confirm")
        app.tap("review.confirm", toSee: "evidence.notice")
        XCTAssertTrue(app.reachAbove("evidence.notice").label.hasPrefix("Tu decisión no quedó registrada"))
        XCTAssertEqual(app.reach("evidence.reason").value as? String, "Motivo ficticio")
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("POST /verification/decisions ") }.count, 1)
        XCTAssertEqual(server.violations, [])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        let decided = FixtureServer.fixture("evidence-review-decided")
        switch (method, path) {
        case ("GET", "/moderation/queue"): return (200, FixtureServer.fixture("moderation-queue"))
        case ("GET", "/verification/review"): return (200, FixtureServer.fixture("evidence-review-queue"))
        case ("GET", "/verification/exact-address/review"):
            return (200, FixtureServer.fixture("evidence-review-addresses"))
        case ("POST", "/verification/exact-address/decisions"):
            return (200, decided["addressHeld"] as? [String: Any] ?? [:])
        case ("POST", "/verification/decisions"):
            return (409, ["error": ["code": "VERIFICATION_APPLICATION_CHANGED", "message": "Fictional"]])
        case ("POST", "/attachments/access"):
            return (200, [
                "attachment": ["id": file, "purpose": "verification-evidence", "filename": "fictional.pdf",
                               "byteSize": 32, "status": "clean", "uploadExpiresAt": "2026-12-01T12:00:00.000Z"],
                "access": ["url": "https://files.example.test/attachments/content/\(file)?expires=1&signature=fictional"],
            ])
        default: return nil
        }
    }
}
