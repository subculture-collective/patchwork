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
        openAccount(app)
        // An earlier test that failed can leave a session in the Keychain.
        if !element("auth.start", in: app).waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        signIn(app)
        app.tap("account.posting", toSee: "posting.zip")
        XCTAssertTrue(element("posting.notPublished", in: app).label.hasPrefix("Nothing here is published."))
        // This ZIP covers little land, so the county is offered.
        type("10111", into: "posting.zip", in: app)
        XCTAssertTrue(element("posting.smallZip", in: app).waitForExistence(timeout: 10))
        type(title, into: "posting.fieldTitle", in: app)
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(element("account.posting", in: app).waitForExistence(timeout: 10))

        // The same draft, at the largest text size.
        app.terminate()
        app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]
        app.launch()
        openAccount(app)
        app.tap("account.posting", toSee: "posting.notPublished")
        XCTAssertEqual(app.reach("posting.zip").value as? String, "10111")
        XCTAssertEqual(app.reach("posting.fieldTitle").value as? String, title)

        app.terminate()
        app.launchArguments.removeLast(2)
        app.launch()
        openAccount(app)
        app.tap("auth.logout", toSee: "auth.start")
        signIn(app)
        app.tap("account.posting", toSee: "posting.zip")
        XCTAssertFalse(element("posting.restored", in: app).exists)
        XCTAssertNotEqual(app.reach("posting.fieldTitle").value as? String, title)
        XCTAssertEqual(server.violations, [])
    }

    private func element(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    private func openAccount(_ app: XCUIApplication) {
        XCTAssertTrue(app.tabBars.buttons["Account"].waitForExistence(timeout: 30))
        app.tabBars.buttons["Account"].tap()
    }

    private func signIn(_ app: XCUIApplication) {
        type("member.example.test\n", into: "auth.handle", in: app)
        XCTAssertTrue(element("account.posting", in: app).waitForExistence(timeout: 60), app.debugDescription)
    }

    /// A tap can be lost, and typing without the keyboard focus fails.
    private func type(_ text: String, into identifier: String, in app: XCUIApplication) {
        let field = app.reach(identifier)
        for _ in 0..<3 {
            field.tap()
            let focused = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasKeyboardFocus == true"), object: field)
            if XCTWaiter().wait(for: [focused], timeout: 5) == .completed { break }
        }
        field.typeText(text)
    }
}
