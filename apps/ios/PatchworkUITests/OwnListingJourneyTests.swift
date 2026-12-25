import XCTest

/// A member's own directory listing, against the shared fixtures served in place of the API.
final class OwnListingJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private var listings: OwnListingAnswers!

    override func setUpWithError() throws {
        continueAfterFailure = false
        listings = OwnListingAnswers()
        server = FixtureServer()
        // The public listing is one that the signed-in account published.
        server.listingReplacing = ["did:plc:patchwork-public-catalog": "did:plc:fixture"]
        server.feature = { [listings] method, path, _ in listings?.answer(method, path) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() { server.stop() }

    func testPublishingAgainAfterALostAnswerUsesTheSameAddress() {
        listings.publications = [
            (503, ["error": ["code": "PDS_UNAVAILABLE", "message": "Fixture"]]),
            (201, OwnListingAnswers.fixture("own-listing-published")),
        ]
        let app = openResources()
        app.type("60608", into: "discovery.zip")
        app.closeKeyboard()
        app.reach("discovery.apply").tap()
        app.tap("ownListing.add", toSee: "ownListing.public")
        app.type("Fictional Test Pantry", into: "ownListing.name")
        app.type("Fictional North Side", into: "ownListing.area")
        app.type("3125550100", into: "ownListing.phone")
        // The position starts from the ZIP that was searched.
        XCTAssertTrue(app.reach("ownListing.fromSearch").exists)

        app.reach("ownListing.submit").tap()
        XCTAssertEqual(app.reach("ownListing.notice").label,
                       "The server that holds your account is not answering. Try again later.")
        XCTAssertTrue(app.reach("ownListing.unconfirmed").exists)
        app.reach("ownListing.submit").tap()
        XCTAssertTrue(app.element("ownListing.done").waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertTrue(app.element("ownListing.done").label.hasPrefix("Listing published."))

        let posts = server.requests.filter { $0.hasPrefix("POST /at/directory-resources ") }
        let keys = posts.map { request in
            request.components(separatedBy: "\r\n").first { $0.lowercased().hasPrefix("idempotency-key:") } ?? ""
        }
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(Set(keys).count, 1)
        app.element("ownListing.close").tap()
        XCTAssertTrue(app.element("ownListing.add").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertEqual(server.violations, [])
    }

    func testAChangeAsksBeforeItIsThrownAwayAndSavesOverWhatWasRead() {
        let app = openResources()
        app.tap("discovery.card", toSee: "listing.title")
        app.tap("ownListing.edit", toSee: "ownListing.name")
        app.type(" Zz", into: "ownListing.name")

        let question = app.alerts["Discard your changes?"]
        app.element("ownListing.close").tap()
        XCTAssertTrue(question.waitForExistence(timeout: 10), app.debugDescription)
        question.buttons["Keep editing"].tap()
        XCTAssertTrue((app.reachAbove("ownListing.name").value as? String ?? "").contains("Zz"))

        app.reach("ownListing.submit").tap()
        XCTAssertTrue(app.element("ownListing.done").waitForExistence(timeout: 30), app.debugDescription)
        let saves = server.requests.filter { $0.hasPrefix("PUT /at/directory-resources ") }
        XCTAssertEqual(saves.count, 1)
        XCTAssertTrue(saves[0].contains("bafy-listing") && saves[0].contains("community-verified"), saves[0])
        XCTAssertEqual(server.violations, [])
    }

    func testDeletingAsksFirst() {
        let app = openResources()
        app.tap("discovery.card", toSee: "listing.title")
        app.tap("ownListing.delete", toSee: "ownListing.confirmDelete")
        app.element("ownListing.close").tap()
        _ = app.reach("ownListing.delete")
        XCTAssertFalse(server.requests.contains { $0.contains(" /at/directory-resources") })

        app.tap("ownListing.delete", toSee: "ownListing.confirmDelete")
        app.reach("ownListing.confirmDelete").tap()
        XCTAssertTrue(app.element("ownListing.done").waitForExistence(timeout: 30), app.debugDescription)
        XCTAssertEqual(server.requests.filter { $0.hasPrefix("DELETE /at/directory-resources ") }.count, 1)
        app.element("ownListing.close").tap()
        XCTAssertTrue(app.reach("ownListing.removed").exists)
        XCTAssertFalse(app.element("ownListing.edit").exists)
        XCTAssertEqual(server.violations, [])
    }

    private func openResources() -> XCUIApplication {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tabBars.buttons["Browse"].tap()
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        return app
    }
}

/// The answers about the member's own record. After the app starts, it is only used on the server's own queue.
final class OwnListingAnswers {
    var publications: [(Int, [String: Any])] = []

    /// A shared fixture, in the signed-in account and at the address of the public listing.
    static func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: [
            "did:plc:alice": "did:plc:fixture", "fictional-pantry": "fictional-community-kitchen",
        ])
    }

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        guard path == "/at/directory-resources" else { return nil }
        switch method {
        case "GET": return (200, Self.fixture("own-listing"))
        case "POST": return publications.isEmpty ? nil : publications.removeFirst()
        case "PUT": return (200, Self.fixture("own-listing-saved"))
        case "DELETE": return (200, [:])
        default: return nil
        }
    }
}
