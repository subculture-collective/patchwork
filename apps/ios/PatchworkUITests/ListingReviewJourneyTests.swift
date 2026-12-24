import XCTest

/// A decision about one copied service detail and one refused claim, against a server inside the test.
final class ListingReviewJourneyTests: XCTestCase {
    private let server = FixtureServer()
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
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(language: language, region: region,
                                           options: ["-appLanguage", "system", "-PatchworkUnlock", "passes"])
        app.signInAfresh()
        app.tap("listingReview.open", toSee: "listingReview.corrections")
        return app
    }

    func testAModeratorAcceptsOneServiceDetailAfterReadingWhatItDoes() throws {
        let app = try openReview()
        app.tap("listingReview.services", toSee: "listingReview.service.0")
        app.tap("listingReview.service.0", toSee: "listingReview.item.0")
        app.tap("listingReview.item.0", toSee: "listingReview.name")
        decide(app, "Accept as reviewed", because: "Fictional reason")
        XCTAssertTrue(app.reach("listingReview.effect").label.hasPrefix("This detail appears on the public listing"))
        XCTAssertFalse(server.requests.contains { $0.hasPrefix("POST \(evidence)/decisions ") })
        app.tap("review.confirm", toSee: "moderation.notice")
        XCTAssertEqual(app.reachAbove("moderation.notice").label, "Your decision was recorded.")
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("POST \(evidence)/decisions ") }.count, 1)
        XCTAssertEqual(server.violations, [])
    }

    func testAClaimThatNeedsAnotherReviewerSaysSoInSpanish() throws {
        let app = try openReview(language: "es", region: "es_US")
        app.tap("listingReview.claims", toSee: "listingReview.item.0")
        let words = NSPredicate(format: "label CONTAINS 'Fictional staff page'")
        XCTAssertFalse(app.descendants(matching: .any).matching(words).firstMatch.exists, "Private evidence is in the list")
        app.tap("listingReview.item.0", toSee: "listingReview.evidence")
        XCTAssertTrue(app.reach("listingReview.evidence").label.contains("Fictional staff page"))
        decide(app, "Aprobar la propiedad", because: "Motivo ficticio")
        XCTAssertTrue(app.reach("listingReview.effect").label.hasPrefix("Esto le da a la organización el control"))
        app.tap("review.confirm", toSee: "review.refusal")
        XCTAssertEqual(app.reachAbove("review.refusal").label,
                       "Debe decidir una persona revisora ajena a la organización que presentó la solicitud.")
        XCTAssertEqual(app.reachAbove("moderation.notice").label, "No se cambió nada. Patchwork lo rechazó.")
        XCTAssertEqual(server.violations, [])
    }

    private func decide(_ app: XCUIApplication, _ choice: String, because reason: String) {
        app.reach("listingReview.choice").tap()
        let option = app.buttons[choice].firstMatch
        XCTAssertTrue(option.waitForExistence(timeout: 10), app.debugDescription)
        option.tap()
        app.type(reason, into: "listingReview.reason")
        app.tap("listingReview.save", toSee: "review.confirm")
    }

    private let evidence = "/admin/source-refresh/directory-evidence"

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", evidence + "/services"): return (200, FixtureServer.fixture("listing-review-services"))
        case ("POST", evidence): return (200, FixtureServer.fixture("listing-review-evidence"))
        case ("POST", evidence + "/decisions"):
            return (200, FixtureServer.fixture("listing-review-decided")["fact"] as? [String: Any] ?? [:])
        case ("GET", "/organizations/resource-claims"): return (200, FixtureServer.fixture("listing-review-claims"))
        case ("PUT", "/organizations/resource-claims/decision"):
            return (403, ["error": ["code": "INDEPENDENT_REVIEW_REQUIRED", "message": "Fixture"]])
        default: return nil
        }
    }
}
