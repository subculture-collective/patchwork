import XCTest

/// Writes a draft in the real app and protected storage. The server is a stand-in inside the test.
final class PostingJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private let title = "Fictional canary soup"

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = FixtureServer()
        server.hasConsent = true
        try server.start()
    }

    override func tearDown() { server.stop() }

    func testDraftSurvivesARestartAndGoesWithTheSignOut() {
        let phone = ["-appLanguage", "system"]
        let app = XCUIApplication.launched(options: phone)
        app.signInAfresh()
        app.tap("account.posting", toSee: "posting.zip")
        // This ZIP covers little land, so the county is offered.
        app.type("10111", into: "posting.zip")
        XCTAssertTrue(app.element("posting.smallZip").waitForExistence(timeout: 10))
        app.type(title, into: "posting.fieldTitle")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(app.element("account.posting").waitForExistence(timeout: 10))

        // The same draft, at the largest text size.
        app.terminate()
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]
        app.launch()
        app.openAccount()
        app.tap("account.posting", toSee: "posting.kept")
        XCTAssertEqual(app.reach("posting.zip").value as? String, "10111")
        XCTAssertEqual(app.reach("posting.fieldTitle").value as? String, title)

        app.terminate()
        app.launchArguments.removeLast(2)
        app.launch()
        app.openAccount()
        app.tap("auth.logout", toSee: "auth.start")
        app.signIn()
        app.tap("account.posting", toSee: "posting.zip")
        XCTAssertFalse(app.element("posting.restored").exists)
        XCTAssertNotEqual(app.reach("posting.fieldTitle").value as? String, title)
        XCTAssertEqual(server.violations, [])
    }
}
