import XCTest

/// A listing's service details and the eligibility check, against the shared API fixtures.
final class ServiceDetailsJourneyTests: XCTestCase {
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
    }

    override func tearDown() {
        server.stop()
    }

    func testTheCheckAnswersEachRequirementAndForgetsTheAnswers() {
        // The fixture's dates pass. These keep every detail and rule current.
        let app = openListing(server.fixture("listing-detail-services")
            .replacingOccurrences(of: "2026-12-10", with: "2099-12-10")
            .replacingOccurrences(of: "2026-06-01", with: "2099-06-01"), language: "system", named: "Public resources")
        showCheck(app)
        app.reach("services.question.ageYears").tap()
        app.typeText("40")
        // Scrolling puts the number keypad away.
        app.swipeDown(velocity: .slow)
        app.reach("services.question.state").tap()
        app.typeText("il\n")
        let yes = app.reach("services.question.veteran.true")
        // VoiceOver reads the question with the choice.
        XCTAssertEqual(yes.label, "Are you a veteran? Yes")
        yes.tap()
        XCTAssertTrue(app.reach("services.pantry.match").label.hasPrefix("Potential match"))
        XCTAssertTrue(app.reach("services.pantry.rule.0").label.contains("Matches your answer"))

        // Leaving the screen forgets the answers.
        for _ in 0..<3 where !app.descendants(matching: .any)["discovery.card"].firstMatch.waitForExistence(timeout: 2) {
            app.navigationBars.buttons.element(boundBy: 0).tap()
        }
        app.tap("discovery.card", toSee: "listing.title")
        showCheck(app)
        let age = app.reach("services.question.ageYears").value as? String ?? ""
        XCTAssertFalse(age.contains("40"), age)
        XCTAssertFalse(app.reach("services.question.veteran.true").isSelected)
    }

    /// The fixture as it is: its dates have passed, and the language is chosen in the app.
    func testExpiredDetailsReadInSpanishAndAreNeverShownAsCurrent() {
        let app = openListing(server.fixture("listing-detail-services"), language: "es", named: "Recursos públicos")
        XCTAssertEqual(app.reach("services.pantry.schedule").label, "Horario actual del servicio desconocido")
        XCTAssertFalse(app.buttons["services.check"].exists)
        XCTAssertTrue(app.reach("services.pantry.part.0").label.contains("Necesita confirmación"))
        XCTAssertTrue(app.reach("services.pantry.part.6").label.contains("Necesita confirmación"))
        XCTAssertFalse(app.buttons["services.pantry.apply"].exists)
    }

    private func openListing(_ answer: String, language: String, named resources: String) -> XCUIApplication {
        server.serve("/query/directory", answer)
        server.serve("/query/directory-resource", answer)
        let app = XCUIApplication.launched(options: ["-appLanguage", language, "-PatchworkAPIBaseURL", server.address])
        app.reach("discovery.kind").tap()
        app.buttons[resources].tap()
        app.tap("discovery.card", toSee: "listing.title")
        return app
    }

    /// Opens the questions. A slow simulator can lose a tap, and a second one would close them again.
    private func showCheck(_ app: XCUIApplication) {
        let check = app.reach("services.check")
        for _ in 0..<3 {
            check.tap()
            let shown = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value == 'Shown'"), object: check)
            if XCTWaiter.wait(for: [shown], timeout: 10) == .completed { return }
        }
        XCTFail("The questions do not open")
    }
}
