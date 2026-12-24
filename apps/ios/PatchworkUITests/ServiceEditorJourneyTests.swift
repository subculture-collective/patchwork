import XCTest

/// Editing the services of a claimed listing, against the shared fixtures served in place of the API.
final class ServiceEditorJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var saves: ListingSaves!

    override func setUpWithError() throws {
        continueAfterFailure = false
        saves = ListingSaves()
        server = FixtureServer()
        server.feature = { [saves] method, path, _ in saves?.answer(method, path) }
        server.listingFixture = "listing-detail-full-services"
        server.skipConsent()
        try server.start()
    }

    override func tearDown() {
        server.stop()
    }

    func testAProblemLeadsToItsEntryAndTheSaveCarriesTheServices() {
        saves.answers = [(200, FixtureServer.fixture("listing-edit-saved"))]
        let app = openEditor()
        // A service without a name cannot be saved, and the list of problems leads back to it.
        app.tap("serviceEditor.addService", toSee: "serviceEditor.name")
        back(in: app)
        XCTAssertFalse(app.reach("listingEditor.save").isEnabled)
        app.tap("serviceEditor.problem.name", toSee: "serviceEditor.name")
        app.type("Fictional delivery", into: "serviceEditor.name")
        back(in: app)
        app.reach("listingEditor.save").tap()
        _ = app.reach("listingEditor.notice")

        let sent = server.requests.last { $0.hasPrefix("PUT ") } ?? ""
        for part in ["Fictional delivery", "hot-meals", "\"openHours\""] {
            XCTAssertTrue(sent.contains(part), "The save lacks \(part)")
        }
        XCTAssertEqual(server.violations, [])
    }

    func testRemovingHoursNamesThemAndAsksFirst() {
        let app = openEditor()
        app.tap("serviceEditor.service.pantry", toSee: "serviceEditor.name")
        let remove = app.reach("serviceEditor.weekly.0.remove")
        XCTAssertTrue(remove.label.contains("Monday, row 1"), remove.label)

        let question = app.alerts.firstMatch
        remove.tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(question.label.contains("Monday, row 1"), question.label)
        question.buttons["Keep editing"].tap()
        XCTAssertTrue(app.reach("serviceEditor.weekly.0.remove").label.contains("Monday"))

        app.reach("serviceEditor.weekly.0.remove").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Remove"].tap()
        // The next entry takes its place, under its own name.
        XCTAssertTrue(app.reach("serviceEditor.weekly.0.remove").label.contains("Thursday, row 1"))
    }

    private func openEditor() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "stewardship.open")
        app.tap("stewardship.open", toSee: "stewardship.refresh")
        app.tap("claim.edit.55555555-5555-4555-8555-555555555553", toSee: "listingEditor.name")
        return app
    }

    private func back(in app: XCUIApplication) {
        app.navigationBars.buttons.element(boundBy: 0).tap()
    }
}
