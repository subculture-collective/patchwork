import XCTest

/// The volunteer profile and preferences as a signed-in member, against the shared fixtures served in place of
/// the API.
final class ProfileJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var account: ProfileFixtures!

    override func setUpWithError() throws {
        continueAfterFailure = false
        account = ProfileFixtures()
        server = FixtureServer()
        server.feature = { [account] method, path, body in account?.answer(method, path, body) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        // The stored language and the Keychain outlive the app, and the other tests expect neither.
        let app = XCUIApplication.launched()
        openTab(2, app)
        app.reach("language.system").tap()
        openTab(1, app)
        if app.descendants(matching: .any)["auth.logout"].firstMatch.waitForExistence(timeout: 10) {
            app.tap("auth.logout", toSee: "auth.start")
        }
        server.stop()
    }

    func testAVolunteerProfileIsSavedThroughAConflict() {
        let app = signedIn(options: ["-appLanguage", "system"])
        app.tap("profile.open", toSee: "profile.name")
        let name = app.reach("profile.name")
        name.tap()
        name.typeText(" Jr\n")

        // Another device changed the bio first.
        app.tap("profile.save", toSee: "profile.conflict")
        let changed = find("profile.conflict.bio", in: app)
        XCTAssertTrue(changed.label.contains("Changed on another device."), changed.label)
        let save = app.descendants(matching: .any)["profile.save"].firstMatch
        app.reach("profile.conflict.keep").tap()
        let enabled = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: save)
        XCTAssertEqual(XCTWaiter().wait(for: [enabled], timeout: 10), .completed)
        app.tap("profile.save", toSee: "profile.notice")
        XCTAssertEqual(app.reach("profile.notice").label, "Volunteer profile updated.")

        let sent = account.saved
        XCTAssertEqual(sent?["expectedCid"] as? String, "bafy-fictional-profile-2")
        let record = sent?["profile"] as? [String: Any]
        XCTAssertEqual(record?["bio"] as? String, "Changed on another device.")
        XCTAssertTrue((record?["displayName"] as? String)?.contains("Jr") == true)
        XCTAssertEqual(server.violations, [])
    }

    func testChoosingSpanishChangesTheScreen() {
        // Without the launch argument, so that the app uses the language it stored.
        let app = signedIn(options: [])
        app.tap("preferences.open", toSee: "preferences.language.es")
        app.reach("preferences.language.es").tap()
        XCTAssertTrue(app.navigationBars["Preferencias"].waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertEqual(app.reach("preferences.saved").label, "Preferencias guardadas.")
        XCTAssertEqual(account.language, "es")
        XCTAssertEqual(server.violations, [])
    }

    /// Like `reach`, for a row that may be above what is on screen.
    private func find(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        let element = app.descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<6 where !(element.exists && element.isHittable) { app.swipeDown(velocity: .slow) }
        return app.reach(identifier)
    }

    private func openTab(_ index: Int, _ app: XCUIApplication) {
        let tab = app.tabBars.buttons.element(boundBy: index)
        XCTAssertTrue(tab.waitForExistence(timeout: 30))
        tab.tap()
    }

    private func signedIn(options: [String]) -> XCUIApplication {
        let app = XCUIApplication.launched(options: options)
        openTab(1, app)
        let handle = app.textFields["auth.handle"]
        XCTAssertTrue(handle.waitForExistence(timeout: 30), app.debugDescription)
        handle.tap()
        handle.typeText("member.example.test")
        // A tap can be lost while the keyboard is moving. The button is disabled, or gone, once sign-in starts.
        let start = app.descendants(matching: .any)["auth.start"].firstMatch
        var started = false
        for _ in 0..<3 where !started {
            app.reach("auth.start").tap()
            let deadline = Date().addingTimeInterval(5)
            while !started && Date() < deadline { started = (try? start.snapshot())?.isEnabled != true }
        }
        XCTAssertTrue(app.descendants(matching: .any)["profile.open"].firstMatch.waitForExistence(timeout: 60),
                      app.debugDescription)
        return app
    }
}

/// One fictional person's profile and preferences behind the server.
private final class ProfileFixtures {
    /// The server answers on its own queue and the test reads on the main one.
    private let lock = NSLock()
    private var profile = ProfileFixtures.fixture("volunteer-profile")
    private var preferences = ProfileFixtures.fixture("account-preferences-en")
    private var changedElsewhere = false
    private var update: [String: Any]?

    /// The update that was accepted.
    var saved: [String: Any]? { lock.withLock { update } }
    var language: String? { lock.withLock { (preferences["preferences"] as? [String: Any])?["language"] as? String } }

    func answer(_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])? {
        lock.withLock { () -> (Int, [String: Any])? in
            switch (method, path) {
            case ("GET", "/query/volunteers"):
                let own: [String: Any] = ["uri": profile["uri"] ?? "", "authorDid": "did:plc:fixture"]
                return (200, ["results": [own], "hasNextPage": false])
            case ("GET", "/at/volunteer-profile"):
                return (200, profile)
            case ("PUT", "/at/volunteer-profile"):
                var record = profile["record"] as? [String: Any] ?? [:]
                if !changedElsewhere {
                    changedElsewhere = true
                    record["bio"] = "Changed on another device."
                    profile["record"] = record
                    profile["cid"] = "bafy-fictional-profile-2"
                    return (400, Self.fixture("volunteer-profile-conflict"))
                }
                update = body
                profile["record"] = body["profile"]
                profile["privateProfile"] = body["privateProfile"]
                profile["cid"] = "bafy-fictional-profile-3"
                return (200, profile)
            case ("GET", "/account/preferences"):
                return (200, preferences)
            case ("PUT", "/account/preferences"):
                preferences = body
                return (200, preferences)
            default:
                return nil
            }
        }
    }

    /// Read from the checkout: the simulator shares this machine's files. The server signs in another account.
    private static func fixture(_ name: String) -> [String: Any] {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        let text = ((try? String(contentsOf: file, encoding: .utf8)) ?? "")
            .replacingOccurrences(of: "did:example:mobile-fixture", with: "did:plc:fixture")
        return (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
    }
}
