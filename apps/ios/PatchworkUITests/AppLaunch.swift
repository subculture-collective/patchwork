import XCTest

extension XCUIApplication {
    /// Starts the app as on a phone set to `language` and `region`.
    static func launched(language: String = "en", region: String = "en_US", options: [String] = []) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-AppleLanguages", "(\(language))", "-AppleLocale", region] + options
        app.launch()
        return app
    }

    /// The element with this accessibility identifier, scrolled to where it can be tapped.
    func reach(_ identifier: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<12 where !(element.waitForExistence(timeout: 1) && element.isHittable) { swipeUp(velocity: .slow) }
        XCTAssertTrue(element.exists && element.isHittable, "Cannot reach \(identifier)", file: file, line: line)
        return element
    }

    /// Taps this row until the next screen shows. On a slow simulator a tap can be lost.
    func tap(_ identifier: String, toSee next: String, file: StaticString = #filePath, line: UInt = #line) {
        let screen = descendants(matching: .any)[next].firstMatch
        for _ in 0..<3 {
            reach(identifier, file: file, line: line).tap()
            if screen.waitForExistence(timeout: 10) { return }
        }
        XCTFail("Tapping \(identifier) does not open \(next)", file: file, line: line)
    }

    /// Like `reach`, for a row that may be above what is on screen.
    func reachAbove(_ identifier: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<6 where !(element.exists && element.isHittable) { swipeDown(velocity: .slow) }
        return reach(identifier, file: file, line: line)
    }

    func openAccount() {
        let account = tabBars.buttons.element(boundBy: 1)
        XCTAssertTrue(account.waitForExistence(timeout: 30))
        account.tap()
    }

    /// Signs in the stand-in server's account on the Account tab, then waits for a member's link.
    func signIn(toSee link: String) {
        openAccount()
        let handle = textFields["auth.handle"]
        XCTAssertTrue(handle.waitForExistence(timeout: 30), debugDescription)
        handle.tap()
        handle.typeText("member.example.test")
        // A tap can be lost while the keyboard is moving. The button is disabled, or gone, once sign-in starts.
        let start = descendants(matching: .any)["auth.start"].firstMatch
        var started = false
        for _ in 0..<3 where !started {
            reach("auth.start").tap()
            let deadline = Date().addingTimeInterval(5)
            while !started && Date() < deadline { started = (try? start.snapshot())?.isEnabled != true }
        }
        XCTAssertTrue(descendants(matching: .any)[link].firstMatch.waitForExistence(timeout: 60), debugDescription)
    }
}
