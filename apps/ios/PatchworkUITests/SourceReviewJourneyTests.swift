import XCTest

/// One change from a public source, compared and applied, against a server inside the test.
final class SourceReviewJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var signedIn = false

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        guard signedIn else { return }
        server.stop()
    }

    func testAModeratorComparesAndAppliesOneContactChange() throws {
        signedIn = true
        server.role = "moderator"
        server.feature = { [unowned self] method, path, _ in self.answer(method, path) }
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(options: ["-appLanguage", "system", "-PatchworkUnlock", "passes"])
        app.signInAfresh()
        app.tap("listingReview.open", toSee: "listingReview.sources")
        app.tap("listingReview.sources", toSee: "listingReview.item.0")
        app.tap("listingReview.item.0", toSee: "listingReview.name")
        let phone = app.reach("listingReview.compare.phone").label
        XCTAssertTrue(phone.contains("202-555-0100") && phone.contains("202-555-0199"), phone)

        app.reach("listingReview.choice").tap()
        let apply = app.buttons["Apply verified contact update"].firstMatch
        XCTAssertTrue(apply.waitForExistence(timeout: 10), app.debugDescription)
        apply.tap()
        app.tap("listingReview.save", toSee: "review.confirm")
        XCTAssertTrue(app.reach("listingReview.effect").label.hasPrefix("This changes the public listing at once"))
        XCTAssertTrue(app.reach("listingReview.change.phone").label.contains("202-555-0199"))
        XCTAssertFalse(server.requests.contains { $0.hasPrefix("POST \(changes)/") })
        app.tap("review.confirm", toSee: "moderation.notice")
        XCTAssertEqual(app.reachAbove("moderation.notice").label, "Your decision was recorded.")
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("POST \(changes)/apply-contact ") }.count, 1)
        XCTAssertEqual(server.violations, [])
    }

    private let changes = "/admin/source-refresh/candidates"

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", changes): return (200, FixtureServer.fixture("source-review-pending"))
        case ("POST", changes + "/apply-contact"):
            return (200, FixtureServer.fixture("source-review-decided")["applied"] as? [String: Any] ?? [:])
        default: return nil
        }
    }
}
