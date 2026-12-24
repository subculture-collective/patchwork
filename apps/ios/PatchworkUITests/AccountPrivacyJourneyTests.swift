import XCTest

/// Exporting the data and closing the account of a fictional member, against the shared account fixtures.
final class AccountPrivacyJourneyTests: XCTestCase {
    private var server: FixtureServer!
    /// Set before the app sends a closure. The server reads it on its own queue afterwards.
    private var losesAnswer = false

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = FixtureServer()
        server.feature = { [unowned self] method, path, body in
            switch (method, path) {
            case ("GET", "/account/export"):
                return (200, FixtureServer.fixture("account-export", replacing: ["did:plc:fictional-export": "did:plc:fixture"]))
            case ("POST", "/account/deactivate") where self.losesAnswer:
                return (502, [:])
            case ("POST", "/account/delete") where body["confirmDeletion"] as? Bool == true:
                return (200, FixtureServer.fixture("account-closed"))
            default:
                return nil
            }
        }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testTheExportOpensTheShareSheetAndEndsWithIt() {
        let app = openPrivacy()
        app.reach("privacy.export").tap()
        let sheet = app.element("ActivityListView")
        XCTAssertTrue(sheet.waitForExistence(timeout: 60), app.debugDescription)
        // The sheet has a Close button on some iOS versions. Dragging it down works on all.
        let message = app.element("privacy.exportMessage")
        for _ in 0..<4 where !message.exists {
            let close = app.buttons["Close"].firstMatch
            if close.exists && close.isHittable { close.tap() } else {
                let middle = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                middle.press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.98)))
            }
            _ = message.waitForExistence(timeout: 5)
        }
        XCTAssertEqual(app.reach("privacy.exportMessage").label, "Sharing has ended. This app kept no copy of your data export.")
        XCTAssertEqual(server.violations, [])
    }

    func testDeletingNeedsASecondStepAndSignsOut() {
        let app = openPrivacy()
        app.tap("privacy.delete", toSee: "privacy.question")
        XCTAssertEqual(app.reach("privacy.question").label, "Delete your Patchwork account?")
        XCTAssertFalse(app.reach("privacy.confirm").isEnabled)
        let understood = app.reachAbove("privacy.understood")
        let on = NSPredicate(format: "value == '1'")
        for _ in 0..<3 {
            let control = understood.switches.firstMatch
            (control.exists ? control : understood).tap()
            let turnedOn = XCTNSPredicateExpectation(predicate: on, object: app.switches["privacy.understood"].firstMatch)
            if XCTWaiter().wait(for: [turnedOn], timeout: 5) == .completed { break }
        }
        app.tap("privacy.confirm", toSee: "auth.start")
        let words = "Your Patchwork account deletion was accepted. You have been signed out."
        XCTAssertTrue(app.staticTexts[words].waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(app.element("privacy.open").exists)
        XCTAssertEqual(server.violations, [])
    }

    func testALostAnswerIsNotCalledSuccessOrFailure() {
        losesAnswer = true
        let app = openPrivacy()
        app.tap("privacy.deactivate", toSee: "privacy.question")
        app.tap("privacy.confirm", toSee: "privacy.check")
        XCTAssertTrue(app.reachAbove("privacy.outcome").label.hasPrefix("Patchwork did not answer."))
        XCTAssertFalse(app.element("privacy.keep").exists)
        app.reach("privacy.check").tap()
        let open = NSPredicate(format: "label == %@", "Your account is still open. You can try again or keep it.")
        wait(for: [XCTNSPredicateExpectation(predicate: open, object: app.element("privacy.outcome"))], timeout: 30)
        XCTAssertEqual(server.violations, [])
    }

    private func openPrivacy() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "privacy.open")
        app.tap("privacy.open", toSee: "privacy.export")
        return app
    }
}
