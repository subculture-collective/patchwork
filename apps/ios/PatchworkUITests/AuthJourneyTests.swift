import XCTest

/// Signs in through the real sign-in sheet, Keychain and HTTP stack, against a server in the test.
final class AuthJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private let documents = ["terms-of-use", "privacy-notice", "community-guidelines", "synthetic-data-disclosure",
                             "location-sharing-consent"]

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = FixtureServer()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        if let testRun, testRun.totalFailureCount > 0 { _ = signedOutApp() }
        server.stop()
    }

    func testNamedAuthJourney() throws {
        let app = signedOutApp()
        signIn(app)
        assertAppears("consent.terms-of-use", in: app)
        // Checks Accept once, because scrolling back after every choice takes minutes.
        for name in documents { turnOn("consent.\(name)", in: app) }
        XCTAssertFalse(app.reach("auth.accept").isEnabled, "Accept is enabled without the age confirmation")
        app.swipeDown(velocity: .fast)
        turnOn("consent.adult", in: app)
        app.tap("auth.accept", toSee: "auth.ready")
        assertSignedIn(app)

        // The session comes back from the Keychain.
        app.terminate()
        app.launch()
        openAccount(app)
        assertSignedIn(app)

        // Without a connection the account is not shown, and the session is kept.
        app.terminate()
        server.stop()
        app.launch()
        openAccount(app)
        assertAppears("auth.unavailable", in: app)
        XCTAssertFalse(element("auth.ready", in: app).exists)
        try server.start()
        app.tap("auth.refresh", toSee: "auth.ready")
        assertSignedIn(app)

        app.tap("auth.logout", toSee: "auth.start")
        assertAppears("auth.start", in: app)
        XCTAssertFalse(element("auth.message", in: app).exists)
        XCTAssertFalse(server.hasSession)
        app.terminate()
        app.launch()
        openAccount(app)
        assertAppears("auth.start", in: app)

        // A session that ended elsewhere signs this phone out.
        signIn(app)
        assertSignedIn(app)
        server.revoke()
        app.tap("auth.refresh", toSee: "auth.message")
        assertAppears("auth.message", label: "Your session has ended. Sign in again.", in: app)
        XCTAssertFalse(element("auth.ready", in: app).exists)
        XCTAssertEqual(server.violations, [])
    }

    func testClosingTheProviderPageReturnsToSignIn() {
        server.providerApproves = false
        let app = signedOutApp()
        signIn(app)
        // The sheet is drawn by the system, and its button's name depends on the iOS version.
        let closes = NSPredicate(format: "label IN {'Cancel', 'Close', 'Done'}")
        let safari = XCUIApplication(bundleIdentifier: "com.apple.SafariViewService")
        let buttons = [app, safari].map { $0.buttons.matching(closes).firstMatch }
        // Either process may list the button, and Safari's copy can have a position that cannot be tapped.
        let deadline = Date().addingTimeInterval(60)
        var button: XCUIElement?
        while button == nil, Date() < deadline {
            button = buttons.first { $0.waitForExistence(timeout: 1) && $0.isHittable }
        }
        guard let button else {
            return XCTFail("No close button to tap: \(app.debugDescription) \(safari.debugDescription)")
        }
        // A tap on the element scrolls to it first, which fails for a button of another process. Its place can
        // also come divided by the screen's scale, and a button this size is 44 points wide.
        let frame = button.frame
        let scale = frame.width < 30 ? 44 / frame.width : 1
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: frame.midX * scale, dy: frame.midY * scale)).tap()
        assertAppears("auth.message", label: "Sign-in cancelled.", in: app)
        XCTAssertTrue(element("auth.start", in: app).exists)
        XCTAssertFalse(server.hasSession)
        XCTAssertEqual(server.violations, [])
    }

    private func openAccount(_ app: XCUIApplication) {
        XCTAssertTrue(app.tabBars.buttons["Account"].waitForExistence(timeout: 30))
        app.tabBars.buttons["Account"].tap()
    }

    /// An earlier test that failed can leave a session in the Keychain.
    private func signedOutApp() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        openAccount(app)
        if !element("auth.start", in: app).waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        assertAppears("auth.start", in: app)
        return app
    }

    private func signIn(_ app: XCUIApplication) {
        app.type("member.example.test", into: "auth.handle")
        // A tap can be lost while the keyboard is still moving. The button is disabled, or gone, once the
        // sign-in has started.
        let start = element("auth.start", in: app)
        for _ in 0..<3 {
            app.reach("auth.start").tap()
            let deadline = Date().addingTimeInterval(5)
            while Date() < deadline {
                guard let button = try? start.snapshot(), button.isEnabled else { return }
            }
        }
        XCTFail("Tapping Sign in does not start the sign-in")
    }

    private func assertSignedIn(_ app: XCUIApplication, line: UInt = #line) {
        assertAppears("auth.ready", label: "Signed in as member.example.test", in: app, line: line)
    }

    /// Finds a row whatever its element type is, because that depends on the iOS version.
    private func element(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    private func assertAppears(_ identifier: String, label: String? = nil, in app: XCUIApplication, line: UInt = #line) {
        let row = element(identifier, in: app)
        XCTAssertTrue(row.waitForExistence(timeout: 30), "No \(identifier): \(app.debugDescription)", line: line)
        if let label { XCTAssertEqual(row.label, label, line: line) }
    }

    /// A row's label is not part of the switch, so this taps the switch itself. A tap can be lost while
    /// the sign-in sheet is still closing, so it taps again when the switch stays off.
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
