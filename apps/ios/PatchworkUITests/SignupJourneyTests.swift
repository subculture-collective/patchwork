import XCTest

/// Creates an account through the real form and HTTP stack, against a server in the test.
final class SignupJourneyTests: XCTestCase {
    private let handle = "maple-street.subcult.tv"
    private let password = "canary-password-7", email = "canary-email@example.test", invite = "canary-invite-abcde"
    private var server: FixtureServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = FixtureServer()
        try server.start()
    }

    override func tearDown() {
        // The other tests expect a signed-out phone without an unfinished account.
        if let testRun, testRun.totalFailureCount > 0 { _ = signedOutApp() }
        server.stop()
    }

    func testACreatedAccountSurvivesAFailedSignInAndARelaunch() throws {
        server.nativeSignIn = false
        let app = signedOutApp()
        app.tap("signup.open", toSee: "signup.handle")
        fill("signup.handle", "maple-street", in: app)
        fill("signup.email", email, in: app)
        fill("signup.password", password, in: app)
        fill("signup.repeat", password, in: app)
        XCTAssertFalse(app.debugDescription.contains(password), "The screen gives the password away")
        fill("signup.invite", invite, in: app)
        turnOn("signup.policies", in: app)
        turnOn("signup.adult", in: app)
        app.tap("signup.submit", toSee: "signup.account")

        // The account exists and signing in failed, so only signing in is offered.
        assertUnfinished(app)
        XCTAssertTrue(element("auth.message", in: app).exists)
        app.terminate()
        try assertNothingPrivateIsStored()
        app.launch()
        openAccount(app)
        assertUnfinished(app)
        app.tabBars.buttons["Browse"].tap()
        XCTAssertTrue(element("browse.about", in: app).waitForExistence(timeout: 10))
        openAccount(app)

        server.nativeSignIn = true
        signIn(tapping: "signup.continue", in: app)
        XCTAssertFalse(element("signup.account", in: app).exists)
        app.tap("auth.logout", toSee: "auth.start")
        _ = app.reach("signup.open")

        let requests = server.requests
        for canary in [password, email, invite] {
            let holding = requests.filter { $0.contains(canary) }
            XCTAssertEqual(holding.count, 1)
            XCTAssertTrue(holding.allSatisfy { $0.hasPrefix("POST /auth/signup ") })
        }
        let starts = requests.filter { $0.hasPrefix("POST /auth/native/start ") }
        XCTAssertGreaterThanOrEqual(starts.count, 2)
        XCTAssertTrue(starts.allSatisfy { $0.contains(handle) })
        XCTAssertEqual(server.violations, [])
    }

    func testALostAnswerClaimsNothingAndOffersSignIn() {
        server.losesSignupAnswer = true
        let app = signedOutApp()
        app.tap("signup.open", toSee: "signup.handle")
        fill("signup.handle", "maple-street", in: app)
        fill("signup.password", password, in: app)
        // Browsing stays possible, and leaving the form empties the password.
        app.tabBars.buttons["Browse"].tap()
        XCTAssertTrue(element("browse.about", in: app).waitForExistence(timeout: 10))
        openAccount(app)
        app.swipeDown(velocity: .fast)
        XCTAssertEqual(app.reach("signup.handle").value as? String, "maple-street")
        fill("signup.email", email, in: app)
        fill("signup.password", password, in: app)
        fill("signup.repeat", password, in: app)
        fill("signup.invite", invite, in: app)
        turnOn("signup.policies", in: app)
        turnOn("signup.adult", in: app)
        app.tap("signup.submit", toSee: "signup.problem")
        XCTAssertEqual(element("signup.problem", in: app).label,
                       "No clear answer arrived, so your account may or may not exist. Nothing was sent again.")
        XCTAssertEqual(app.reach("signup.uncertain").label, "We could not confirm whether the account \(handle) was created.")
        XCTAssertFalse(app.reach("signup.submit").isEnabled, "The password is still there")
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("POST /auth/signup ") }.count, 1)
        signIn(tapping: "signup.signIn", in: app)
        app.tap("auth.logout", toSee: "auth.start")
        XCTAssertEqual(server.violations, [])
    }

    func testSpanishWithTheLargestText() {
        let app = signedOutApp(language: "es", region: "es_MX", options: [
            "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"])
        // The first field is screens further down.
        app.tap("signup.open", toSee: "signup.ownership")
        for identifier in ["signup.handle", "signup.email", "signup.password", "signup.repeat", "signup.invite",
                           "signup.read.terms", "signup.policies", "signup.adult"] { _ = app.reach(identifier) }
        XCTAssertEqual(app.reach("signup.submit").label, "Crear cuenta")
    }

    private func assertUnfinished(_ app: XCUIApplication, line: UInt = #line) {
        let account = element("signup.account", in: app)
        XCTAssertTrue(account.waitForExistence(timeout: 30), line: line)
        XCTAssertEqual(account.label, "Account created for \(handle).", line: line)
        for identifier in ["signup.unfinished", "signup.continue"] {
            XCTAssertTrue(element(identifier, in: app).waitForExistence(timeout: 10), identifier, line: line)
        }
        for identifier in ["signup.open", "signup.again", "signup.submit"] {
            XCTAssertFalse(element(identifier, in: app).exists, identifier, line: line)
        }
        let shown = app.debugDescription
        for canary in [password, email, invite] { XCTAssertFalse(shown.contains(canary), line: line) }
    }

    /// Reads every file the app keeps. In a simulator the test runner's folder lies beside the app's.
    private func assertNothingPrivateIsStored() throws {
        let folders = try FileManager.default.contentsOfDirectory(
            at: URL(fileURLWithPath: NSHomeDirectory()).deletingLastPathComponent(), includingPropertiesForKeys: nil)
        let folder = try XCTUnwrap(folders.first {
            let metadata = NSDictionary(contentsOf: $0.appendingPathComponent(".com.apple.mobile_container_manager.metadata.plist"))
            return metadata?["MCMMetadataIdentifier"] as? String == "org.example.patchwork.shell.development"
        }, "Cannot find the app's files")
        func holds(_ text: String) -> [String] {
            let files = FileManager.default.enumerator(at: folder, includingPropertiesForKeys: nil)?.compactMap { $0 as? URL } ?? []
            return files.filter { file in
                guard let data = try? Data(contentsOf: file) else { return false }
                return [String.Encoding.utf8, .utf16LittleEndian].contains { data.range(of: text.data(using: $0)!) != nil }
            }.map(\.lastPathComponent)
        }
        // The handle is the one thing kept. Finding it shows that this looks in the right place.
        let deadline = Date().addingTimeInterval(30)
        while holds(handle).isEmpty, Date() < deadline { Thread.sleep(forTimeInterval: 1) }
        XCTAssertFalse(holds(handle).isEmpty, "The created account's handle is not stored")
        for canary in [password, email, invite] { XCTAssertEqual(holds(canary), []) }
    }

    // MARK: Steps

    private func openAccount(_ app: XCUIApplication) {
        let tab = app.tabBars.buttons.element(boundBy: 2)
        XCTAssertTrue(tab.waitForExistence(timeout: 30))
        tab.tap()
    }

    /// An earlier test that failed can leave a session or an unfinished account.
    private func signedOutApp(language: String = "en", region: String = "en_US", options: [String] = []) -> XCUIApplication {
        let app = XCUIApplication.launched(language: language, region: region, options: ["-appLanguage", "system"] + options)
        openAccount(app)
        if !element("auth.start", in: app).waitForExistence(timeout: 10) {
            let unfinished = element("signup.other", in: app).exists
            app.tap(unfinished ? "signup.other" : "auth.logout", toSee: "auth.start")
        }
        return app
    }

    private func element(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    /// The provider's sheet can take its time. The button goes away once the sign-in has started, so while it is still
    /// there after a long wait, the tap was lost.
    private func signIn(tapping identifier: String, in app: XCUIApplication, line: UInt = #line) {
        let button = element(identifier, in: app), consent = element("consent.terms-of-use", in: app)
        app.reach(identifier, line: line).tap()
        for _ in 0..<3 {
            if consent.waitForExistence(timeout: 30) { return }
            if button.exists && button.isHittable { button.tap() }
        }
        XCTAssertTrue(consent.waitForExistence(timeout: 30), app.debugDescription, line: line)
    }

    /// Types into a field and closes the keyboard, which would cover the next one. A tap can be lost.
    private func fill(_ identifier: String, _ text: String, in app: XCUIApplication, line: UInt = #line) {
        let field = app.reach(identifier, line: line)
        let focused = NSPredicate(format: "hasKeyboardFocus == true")
        // A secure field shows one dot for each character. A slow simulator is still typing at first.
        func took(_ text: String, within seconds: TimeInterval) -> Bool {
            let deadline = Date().addingTimeInterval(seconds)
            while Date() < deadline {
                if (field.value as? String)?.count == text.count { return true }
                Thread.sleep(forTimeInterval: 0.5)
            }
            return false
        }
        for _ in 0..<3 {
            for _ in 0..<3 {
                field.tap()
                let focus = XCTNSPredicateExpectation(predicate: focused, object: field)
                if XCTWaiter().wait(for: [focus], timeout: 5) == .completed { break }
            }
            guard field.elementType == .secureTextField else { field.typeText(text); break }
            // Where a new password is asked for, iOS can offer a strong one in place of the keyboard, which loses the typing.
            if app.buttons["GenerateStrongPasswordButton"].waitForExistence(timeout: 5) { app.buttons["xmark"].firstMatch.tap() }
            if let left = field.value as? String, !left.isEmpty, left != field.placeholderValue {
                field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: left.count))
            }
            field.typeText(text)
            if took(text, within: 5) { break }
        }
        XCTAssertTrue(took(text, within: 10), "\(identifier) did not take the text: \(app.debugDescription)", line: line)
        field.typeText("\n")
    }

    /// Taps the switch itself, because its label is not part of it.
    private func turnOn(_ identifier: String, in app: XCUIApplication) {
        let row = app.reach(identifier)
        let control = row.switches.firstMatch
        let isOn = NSPredicate(format: "value == '1'")
        for _ in 0..<3 {
            (control.exists ? control : row).tap()
            let turnedOn = XCTNSPredicateExpectation(predicate: isOn, object: app.switches[identifier].firstMatch)
            if XCTWaiter().wait(for: [turnedOn], timeout: 5) == .completed { return }
        }
        XCTFail("\(identifier) stays off")
    }
}
