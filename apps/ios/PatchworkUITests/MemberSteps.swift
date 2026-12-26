import XCTest

/// Steps of the journeys that need the fixture server's fictional member.
extension XCUIApplication {
    func element(_ identifier: String) -> XCUIElement {
        descendants(matching: .any)[identifier].firstMatch
    }

    /// By position, because the tab's name depends on the language.
    func openAccount() {
        let account = tabBars.buttons.element(boundBy: 2)
        XCTAssertTrue(account.waitForExistence(timeout: 30))
        account.tap()
    }

    /// Starts the app again with the server's member signed in, only in the app's memory. Signing in on the screen
    /// takes minutes on GitHub's Macs, and `AuthJourneyTests` covers it.
    func signInAfresh(toSee link: String = "account.posting") {
        launchArguments += ["-PatchworkSession", FixtureServer.memberSession,
                            "-PatchworkSessionEnd", String(Int(FixtureServer.memberSessionEnd))]
        launch()
        openAccount()
        XCTAssertTrue(element(link).waitForExistence(timeout: 60), debugDescription)
    }

    /// Opens the Account tab signed out. The Keychain outlives a test, so an earlier one can have left its session.
    func openAccountSignedOut() {
        openAccount()
        if !element("auth.start").waitForExistence(timeout: 10) { tap("auth.logout", toSee: "auth.start") }
    }

    /// Signs in on the screen, from whatever the last test left. Signing out first removes that test's draft.
    func signInOnScreen(toSee link: String = "account.posting") {
        openAccountSignedOut()
        signIn(toSee: link)
    }

    /// Signs in on the Account tab, then waits for a member's link.
    func signIn(toSee link: String = "account.posting") {
        type("member.example.test", into: "auth.handle")
        // A tap can be lost while the keyboard is moving. The button is disabled, or gone, once sign-in starts.
        let start = element("auth.start")
        var started = false
        for _ in 0..<3 where !started {
            reach("auth.start").tap()
            let deadline = Date().addingTimeInterval(5)
            while !started && Date() < deadline { started = (try? start.snapshot())?.isEnabled != true }
        }
        XCTAssertTrue(element(link).waitForExistence(timeout: 60), debugDescription)
    }

    /// Drags the page down until the keyboard goes away, as a person does. It covers the tabs.
    func closeKeyboard() {
        for _ in 0..<3 {
            if !keyboards.firstMatch.exists { return }
            coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3))
                .press(forDuration: 0.05, thenDragTo: coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.95)))
        }
        XCTAssertFalse(keyboards.firstMatch.exists, "The keyboard stays")
    }

    /// A tap can be lost, and typing without the keyboard focus fails. The field must then hold every letter: one that
    /// shows older text while it is typed into loses some. After a return the screen may have moved on.
    func type(_ text: String, into identifier: String, file: StaticString = #filePath, line: UInt = #line) {
        let field = reach(identifier)
        for _ in 0..<3 {
            field.tap()
            let focused = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hasKeyboardFocus == true"), object: field)
            if XCTWaiter().wait(for: [focused], timeout: 5) == .completed { break }
            pull(identifier)
        }
        field.typeText(text)
        if text.hasSuffix("\n") || text.contains(XCUIKeyboardKey.delete.rawValue) { return }
        // On a slow simulator the last letters arrive after typing ends.
        let deadline = Date().addingTimeInterval(10)
        var value = field.value as? String ?? ""
        while !value.contains(text) && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.5)
            value = field.value as? String ?? ""
        }
        XCTAssertTrue(value.contains(text), "\(identifier) holds: \(value)", file: file, line: line)
    }
}
