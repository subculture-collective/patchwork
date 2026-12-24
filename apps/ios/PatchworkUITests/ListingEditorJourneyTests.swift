import XCTest

/// Editing a claimed listing, against the shared fixtures served in place of the API.
final class ListingEditorJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var saves: ListingSaves!
    private let claim = "claim.edit.55555555-5555-4555-8555-555555555553"

    override func setUpWithError() throws {
        continueAfterFailure = false
        saves = ListingSaves()
        server = FixtureServer()
        server.feature = { [saves] method, path, _ in saves?.answer(method, path) }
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

    func testALostAnswerIsNotSuccessAndSavingAgainShowsWhatIsPublished() {
        // No answer that can be used, then an accepted one.
        saves.answers = [(503, [:]), (200, FixtureServer.fixture("listing-edit-saved"))]
        let app = openEditor()
        app.type(" Zz", into: "listingEditor.name")
        app.reach("listingEditor.save").tap()
        XCTAssertTrue(app.reach("listingEditor.notice").label.hasPrefix("The server did not confirm the change."))
        XCTAssertTrue(typed(in: app).contains("Zz"))

        app.reach("listingEditor.save").tap()
        // The stand-in still publishes the old name, and that is what the form then shows.
        let published = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "value == 'Fictional Community Kitchen'"),
            object: app.reachAbove("listingEditor.name"))
        wait(for: [published], timeout: 30)
        XCTAssertTrue(app.reach("listingEditor.notice").label.hasPrefix("Your change was accepted"))

        let keys = server.requests.filter { $0.hasPrefix("PUT ") }.map { request in
            request.components(separatedBy: "\r\n").first { $0.lowercased().hasPrefix("idempotency-key:") } ?? ""
        }
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(Set(keys).count, 1)
        XCTAssertEqual(server.violations, [])
    }

    func testAChangedListingKeepsTheTextAndLeavingAsksFirst() {
        saves.answers = [(409, ["error": ["code": "RESOURCE_REVISION_CONFLICT", "message": "Fixture"]])]
        let app = openEditor()
        app.type(" Zz", into: "listingEditor.name")
        app.reach("listingEditor.save").tap()
        _ = app.reachAbove("listingEditor.conflict")
        XCTAssertTrue(app.reach("listingEditor.differs.name").label.contains("On this form:"))
        _ = app.reachAbove("listingEditor.name")
        XCTAssertTrue(typed(in: app).contains("Zz"))
        // No tab leads away from the text.
        XCTAssertFalse(app.tabBars.buttons.allElementsBoundByIndex.contains { $0.isHittable })

        let question = app.alerts["Discard your changes?"]
        app.element("listingEditor.close").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Keep editing"].tap()
        XCTAssertTrue(typed(in: app).contains("Zz"))
        app.element("listingEditor.close").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Discard changes"].tap()
        XCTAssertTrue(app.element(claim).waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertEqual(server.violations, [])
    }

    private func openEditor() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "stewardship.open")
        app.tap("stewardship.open", toSee: "stewardship.refresh")
        app.tap(claim, toSee: "listingEditor.name")
        return app
    }

    private func typed(in app: XCUIApplication) -> String {
        app.element("listingEditor.name").value as? String ?? ""
    }
}

/// One approved claim on the listing that the fixture server publishes, and the answers to saves of it. After
/// the app starts, it is only used on the server's own queue.
private final class ListingSaves {
    var answers: [(Int, [String: Any])] = []

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/organizations/mine"):
            return (200, ["organizations": [Any]()])
        case ("GET", "/organizations/resource-claims"):
            return (200, FixtureServer.fixture("resource-claim-list", replacing: [
                "did:plc:fictionalowner": "did:plc:fixture", "fictional-clinic": "fictional-community-kitchen"]))
        case ("PUT", "/organizations/public-resource"):
            return answers.isEmpty ? nil : answers.removeFirst()
        default:
            return nil
        }
    }
}
