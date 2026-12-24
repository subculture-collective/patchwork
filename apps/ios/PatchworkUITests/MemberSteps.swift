import XCTest

/// Steps of the journeys that need the fixture server's fictional member.
extension XCUIApplication {
    func element(_ identifier: String) -> XCUIElement {
        descendants(matching: .any)[identifier].firstMatch
    }

    func openAccount() {
        XCTAssertTrue(tabBars.buttons["Account"].waitForExistence(timeout: 30))
        tabBars.buttons["Account"].tap()
    }

    /// Signs in from whatever the last test left. Signing out first removes that test's draft.
    func signInAfresh() {
        openAccount()
        // An earlier test that failed can leave a session in the Keychain.
        if !element("auth.start").waitForExistence(timeout: 10) { tap("auth.logout", toSee: "auth.start") }
        signIn()
    }

    func signIn() {
        type("member.example.test\n", into: "auth.handle")
        XCTAssertTrue(element("account.posting").waitForExistence(timeout: 60), debugDescription)
    }

    /// A tap can be lost, and typing without the keyboard focus fails.
    func type(_ text: String, into identifier: String) {
        let field = reach(identifier)
        for _ in 0..<3 {
            field.tap()
            let focused = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasKeyboardFocus == true"), object: field)
            if XCTWaiter().wait(for: [focused], timeout: 5) == .completed { break }
        }
        field.typeText(text)
    }
}
