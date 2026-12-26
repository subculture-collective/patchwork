import XCTest

/// Giving against the shared fixtures served in place of the API: the link on Home and a member's own gifts.
final class GivingJourneyTests: XCTestCase {
    private var server: FixtureServer?
    private var gifts = "account-support"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    override func tearDown() { server?.stop() }

    func testHomeLinksToGivingAndAMemberSeesTheirGifts() throws {
        let server = FixtureServer()
        server.feature = { [unowned self] method, path, _ in
            method == "GET" && path == "/account/support" ? (200, FixtureServer.fixture(self.gifts)) : nil
        }
        server.skipConsent()
        try server.start()
        self.server = server
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"], tab: nil)
        XCTAssertEqual(app.reach("home.give").label, "Give to Patchwork")

        app.signInAfresh()
        app.tap("gifts.open", toSee: "gifts.monthly")
        let monthly = app.reach("gifts.monthly").label
        XCTAssertTrue(monthly.contains("$3.00 a month") && monthly.contains("Active") && monthly.contains("Renews"),
                      monthly)
        let past = app.reach("gifts.gift").label
        XCTAssertTrue(past.contains("$25.00") && past.contains("Received"), past)
        XCTAssertTrue(app.reach("gifts.manage").isEnabled)

        // Both screens read again when the person comes back to them.
        server.supportTiers = "support-tiers-off"
        gifts = "account-support-empty"
        app.tabBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(app.reach("home.give.off").exists)
        XCTAssertFalse(app.element("home.give").exists)
        app.openAccount()
        XCTAssertTrue(app.reach("gifts.empty").exists)
        XCTAssertFalse(app.element("gifts.manage").exists)
        XCTAssertEqual(server.violations, [])
    }
}
