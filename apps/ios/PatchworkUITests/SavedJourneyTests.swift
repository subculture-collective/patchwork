import XCTest

/// Saved items, against the shared saved fixtures served in place of the API.
final class SavedJourneyTests: XCTestCase {
    private let id = "5a0c1f7e-9b1d-4f0a-8a11-00000000000"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testAVisitorIsToldWhySavingNeedsAnAccountThenSavesAListing() throws {
        var saves: [[String: Any]] = []
        let saved = FixtureServer.fixture("saved-discovery-changes")["saved"] as? [String: Any] ?? [:]
        let server = try serve { method, path, body in
            guard (method, path) == ("PUT", "/account/saved-discovery") else { return nil }
            saves.append(body)
            return (200, saved)
        }
        defer { end(server) }

        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        // An earlier test that failed can leave a session in the Keychain.
        app.openAccount()
        if !app.element("auth.start").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        app.tabBars.buttons["Browse"].tap()
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        app.tap("discovery.card", toSee: "listing.title")

        app.tap("saved.save.resource", toSee: "saved.signIn")
        app.signIn(toSee: "saved.sheet.save")
        app.tap("saved.sheet.save", toSee: "saved.sheet.message")
        XCTAssertEqual(app.element("saved.sheet.message").label,
                       "Saved. To return to it, open the Account tab, then Saved items.")
        XCTAssertEqual(saves.map { $0["kind"] as? String }, ["resource"])
        app.reach("saved.sheetClose").tap()
        XCTAssertEqual(server.violations, [])
    }

    /// In Spanish.
    func testAMemberTurnsOnAnAlertRemovesWhatIsGoneAndOpensASearchSavedOnTheWeb() throws {
        var items = FixtureServer.fixture("saved-discovery")["items"] as? [[String: Any]] ?? []
        var changes: [[String: Any]] = []
        let server = try serve { method, path, body in
            let index = items.firstIndex { $0["id"] as? String == body["id"] as? String }
            switch (method, path) {
            case ("GET", "/account/saved-discovery"):
                return (200, ["items": items])
            case ("PUT", "/account/saved-discovery/alerts"):
                changes.append(body)
                if let index { items[index]["alertsEnabled"] = body["enabled"] }
                return (200, ["updated": true])
            case ("DELETE", "/account/saved-discovery"):
                changes.append(body)
                if let index { items.remove(at: index) }
                return (200, ["removed": true])
            default:
                return nil
            }
        }
        defer { end(server) }

        let app = XCUIApplication.launched(language: "es")
        app.signInAfresh(toSee: "saved.mine.open")
        app.tap("saved.mine.open", toSee: "saved.alertHelp")

        // The second resource is no longer listed: it has no name, but can still be changed and removed.
        XCTAssertEqual(app.reach("saved.item.\(id)2").label, "El recurso ya no está publicado")
        let alert = app.reach("saved.item.alerts.\(id)2")
        XCTAssertEqual(alert.value as? String, "0")
        let knob = alert.switches.firstMatch
        for _ in 0..<3 where alert.value as? String != "1" {
            (knob.exists ? knob : alert).tap()
            _ = XCTWaiter().wait(for: [expect(alert, "value == %@", "1")], timeout: 5)
        }
        XCTAssertEqual(alert.value as? String, "1")
        XCTAssertFalse(app.element("saved.item.open.\(id)2").exists)
        app.reach("saved.item.remove.\(id)2").tap()
        wait(for: [expect(app.element("saved.item.\(id)2"), "exists == %@", NSNumber(value: false))], timeout: 20)
        XCTAssertEqual(changes.last?["id"] as? String, "\(id)2")

        app.tap("saved.item.open.\(id)4", toSee: "saved.rounded")
        XCTAssertTrue(app.reach("discovery.savedArea").exists)
        _ = app.reach("discovery.card")
        XCTAssertEqual(server.violations, [])
    }

    private func serve(_ feature: @escaping (String, String, [String: Any]) -> (Int, [String: Any])?) throws
        -> FixtureServer {
        let server = FixtureServer()
        server.feature = feature
        server.skipConsent()
        try server.start()
        return server
    }

    /// The Keychain outlives the app, and the other tests expect a signed-out phone.
    private func end(_ server: FixtureServer) {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    private func expect(_ element: XCUIElement, _ format: String, _ value: Any) -> XCTNSPredicateExpectation {
        XCTNSPredicateExpectation(predicate: NSPredicate(format: format, argumentArray: [value]), object: element)
    }
}
