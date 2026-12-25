import XCTest

/// An invitation, a link for a provider and a suspension, against a server inside the test.
final class AdminToolsJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var signedIn = false
    /// What was changed so far. Only used on the server's own queue.
    private var changed = false

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        guard signedIn else { return }
        server.stop()
    }

    private func start(role: String, language: String = "en", region: String = "en_US",
                       options: [String] = []) throws -> XCUIApplication {
        signedIn = true
        server.role = role
        server.feature = { [unowned self] method, path, _ in self.answer(method, path) }
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(language: language, region: region, options: [
            "-appLanguage", "system", "-PatchworkUnlock", "passes"] + options)
        // The links of this role are further down than the screen, where the list has no rows yet.
        app.signInAfresh()
        return app
    }

    private func sent(_ line: String) -> Int { server.requests.filter { $0.hasPrefix("POST \(line) ") }.count }

    func testAnInvitationIsShownOnceAndGoesWithTheScreen() throws {
        let app = try start(role: "admin")
        app.tap("invitations.open", toSee: "invitations.refresh")
        app.tap("invitations.create", toSee: "review.cancel")
        XCTAssertEqual(sent("/admin/signup-invitations"), 0)
        app.tap("review.confirm", toSee: "invitations.secret")
        XCTAssertTrue(app.reachAbove("invitations.secret").label.hasPrefix("https://patchwork.example/signup?invite="))
        XCTAssertTrue(app.reach("invitations.share").isEnabled)
        XCTAssertEqual(sent("/admin/signup-invitations"), 1)

        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.tap("invitations.open", toSee: "invitations.refresh")
        XCTAssertFalse(app.element("invitations.secret").exists)
        XCTAssertTrue(app.reach("invitations.item.0").label.contains("Works now"))
        XCTAssertEqual(server.violations, [])
    }

    func testDonationsAreSuspendedAfterTheGiftsWereShownInSpanishWithLargeText() throws {
        let app = try start(role: "moderator", language: "es", region: "es_US", options: [
            "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        // The help fills more than a screen.
        app.tap("donations.open", toSee: "donations.help")
        app.tap("donations.choose.1", toSee: "donations.back")
        XCTAssertFalse(app.reach("donations.continue").isEnabled)
        app.type("Motivo ficticio", into: "donations.reason")
        app.tap("donations.continue", toSee: "review.cancel")
        XCTAssertTrue(app.reach("donations.question.gifts").label.contains("2"))
        XCTAssertEqual(sent("/moderation/payment-recipients/suspend"), 0)
        app.tap("review.confirm", toSee: "donations.notice")
        XCTAssertEqual(app.reachAbove("donations.notice").label, "Se suspendieron las donaciones a Fictional Kitchen.")
        XCTAssertEqual(sent("/moderation/payment-recipients/suspend"), 1)
        XCTAssertEqual(server.violations, [])
    }

    func testAModeratorMakesALinkForAProviderOnTheListingsPage() throws {
        let app = try start(role: "moderator")
        // An administrator has the invitations in the next row.
        _ = app.reach("donations.open")
        XCTAssertFalse(app.element("invitations.open").exists)
        app.tabBars.buttons["Browse"].tap()
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        app.tap("discovery.card", toSee: "listing.title")
        XCTAssertFalse(server.requests.contains { $0.contains("/resource-corrections/links") })
        app.tap("provider.open", toSee: "provider.help")
        app.type("office@pantry.example", into: "provider.recipient")
        app.type("https://pantry.example/contact", into: "provider.page")
        app.tap("provider.create", toSee: "review.cancel")
        app.tap("review.confirm", toSee: "provider.secret")
        XCTAssertTrue(app.reachAbove("provider.secret").label.contains("/confirm-listing#token="))
        XCTAssertEqual(sent("/resource-corrections/links"), 1)
        XCTAssertEqual(server.violations, [])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/admin/signup-invitations"):
            return (200, changed ? FixtureServer.fixture("admin-tools-invitations") : ["invitations": [Any]()])
        case ("POST", "/admin/signup-invitations"):
            changed = true
            return (201, FixtureServer.fixture("admin-tools-invitation-created"))
        case ("GET", "/moderation/payment-recipients"):
            return (200, FixtureServer.fixture("admin-tools-payment-recipients"))
        case ("POST", "/moderation/payment-recipients/suspend"):
            var suspended = FixtureServer.fixture("admin-tools-decided")["suspended"] as? [String: Any] ?? [:]
            var recipient = suspended["recipient"] as? [String: Any] ?? [:]
            recipient["suspensionReason"] = "Motivo ficticio"
            suspended["recipient"] = recipient
            return (200, suspended)
        case ("GET", "/resource-corrections/links"):
            return (200, changed ? FixtureServer.fixture("admin-tools-provider-links") : ["links": [Any]()])
        case ("POST", "/resource-corrections/links"):
            changed = true
            return (200, FixtureServer.fixture("admin-tools-provider-link-created"))
        case ("GET", "/organizations/mine"): return (200, ["organizations": [Any]()])
        default: return nil
        }
    }
}
