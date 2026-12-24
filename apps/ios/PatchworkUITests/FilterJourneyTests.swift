import XCTest

/// Filtering and searching by area, against the shared API fixtures. The refusal of the position is
/// given at launch, so that no test depends on the system's permission dialog.
final class FilterJourneyTests: XCTestCase {
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
    }

    override func tearDown() {
        server.stop()
    }

    func testFiltersAreAppliedAndRemoved() {
        let app = launch()
        app.reach("discovery.moreFilters").tap()
        app.reach("discovery.urgency").tap()
        app.buttons["Urgency 4+"].tap()
        app.reach("discovery.apply").tap()

        let chip = app.reach("discovery.chip.urgency")
        XCTAssertEqual(chip.label, "Remove filter: Urgency 4+")
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(server.lastRequest.contains("minimumUrgency=high"), server.lastRequest)

        // One filter comes off and the others stay.
        find("discovery.chip.urgency", in: app).tap()
        gone(chip)
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertFalse(server.lastRequest.contains("minimumUrgency"), server.lastRequest)
        XCTAssertTrue(server.lastRequest.contains("status=open"), server.lastRequest)

        find("discovery.clearFilters", in: app).tap()
        gone(app.buttons["discovery.chip.status"])
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertFalse(server.lastRequest.contains("status="), server.lastRequest)
    }

    func testZIPSearchWorksAfterThePositionIsRefused() {
        let app = launch(options: ["-PatchworkLocationProblem", "denied"])
        app.reach("discovery.near").tap()
        XCTAssertTrue(app.reach("discovery.locationProblem").label.contains("did not allow"))
        XCTAssertTrue(app.reach("discovery.openSettings").exists)

        _ = find("discovery.zip", in: app)
        app.type("60601\n", into: "discovery.zip")
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(server.requested("postalCode=60601"))
        XCTAssertFalse(server.requested("latitude="))
        XCTAssertFalse(XCUIApplication(bundleIdentifier: "com.apple.springboard").alerts.firstMatch.exists)
    }

    func testFiltersAndLocationMessagesInSpanish() {
        let app = launch(language: "es", region: "es_US", options: ["-PatchworkLocationProblem", "off"])
        let near = app.reach("discovery.near")
        XCTAssertEqual(near.label, "Usar mi ubicación")
        near.tap()
        XCTAssertTrue(app.reach("discovery.locationProblem").label.hasPrefix("La ubicación está desactivada"))
        XCTAssertEqual(app.reach("discovery.chip.status").label, "Quitar filtro: Abierto")
        XCTAssertEqual(app.reach("discovery.clearFilters").label, "Borrar todos los filtros")
    }

    private func launch(language: String = "en", region: String = "en_US",
                        options: [String] = []) -> XCUIApplication {
        .launched(language: language, region: region,
                  options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", server.address] + options)
    }

    /// Like `reach`, for something that may be above what is on screen.
    private func find(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        let element = app.descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<4 where !(element.exists && element.isHittable) { app.swipeDown(velocity: .fast) }
        app.pull(identifier)
        return app.reach(identifier)
    }

    private func gone(_ element: XCUIElement) {
        wait(for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: element)],
             timeout: 10)
    }
}
