import XCTest

final class ShellSmokeTests: XCTestCase {
    func testLaunchAndNavigation() {
        // Another test may have left a language chosen in the app.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        XCTAssertTrue(app.buttons["browse.about"].waitForExistence(timeout: 10))
        app.buttons["browse.about"].tap()
        XCTAssertTrue(environment(in: app).waitForExistence(timeout: 5))
        app.tabBars.buttons["Account"].tap()
        XCTAssertTrue(app.staticTexts["Signing in is not available in this version yet."].waitForExistence(timeout: 5))
        app.tabBars.buttons["Settings"].tap()
        app.buttons["settings.about"].tap()
        XCTAssertTrue(environment(in: app).waitForExistence(timeout: 5))
    }

    /// The About row reads as one element, with the environment in its label or value.
    private func environment(in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)
            .matching(NSPredicate(format: "label CONTAINS 'development' OR value CONTAINS 'development'"))
            .firstMatch
    }
}
