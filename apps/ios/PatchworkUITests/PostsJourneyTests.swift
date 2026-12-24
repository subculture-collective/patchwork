import XCTest

/// Publishes, manages and prefills posts in the real app. The server is a stand-in inside the test.
final class PostsJourneyTests: XCTestCase {
    private var server: FixtureServer!
    private let title = "Fictional canary soup"

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = FixtureServer()
        server.hasConsent = true
        try server.start()
    }

    override func tearDown() { server.stop() }

    func testAnUnansweredPublishIsRetriedAndARefusedDeleteIsNotShownAsDone() {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.posting", toSee: "posting.zip")
        app.type("60601", into: "posting.zip")
        app.type(title, into: "posting.fieldTitle")
        app.type("Fictional neighbors need soup.", into: "posting.fieldDescription")

        server.loseNextPublishAnswer()
        app.reach("posting.publish").tap()
        XCTAssertTrue(shows("posting.outcome", "did not confirm", in: app))
        app.reach("posting.publish").tap()
        XCTAssertTrue(shows("posting.outcome", "Published.", in: app))
        let tries = server.publications
        XCTAssertEqual(tries.count, 2)
        XCTAssertEqual(tries.first?.key, tries.last?.key)
        XCTAssertEqual(tries.first?.body, tries.last?.body)
        XCTAssertEqual(tries.first?.body["location"] as? NSDictionary, ["countryCode": "US", "postalCode": "60601"])

        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.tap("account.myPosts", toSee: "posts.row")
        XCTAssertTrue(shows("posts.row", "Waiting to show up", in: app))
        app.tap("posts.row", toSee: "posts.detailTitle")

        app.reach("posts.delete").tap()
        app.alerts.buttons["Keep post"].tap()
        XCTAssertTrue(server.hasPost)
        server.refuseNextDelete()
        app.reach("posts.delete").tap()
        app.alerts.buttons["Delete post"].tap()
        XCTAssertTrue(shows("posts.notice", "did not allow", in: app))
        XCTAssertTrue(server.hasPost)
        app.reach("posts.delete").tap()
        app.alerts.buttons["Delete post"].tap()
        XCTAssertTrue(app.element("posts.empty").waitForExistence(timeout: 20))
        XCTAssertFalse(server.hasPost)
        XCTAssertEqual(server.violations, [])
    }

    func testAskingNeighborsFromAListingDoesNotReplaceADraftUnasked() {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.posting", toSee: "posting.zip")
        app.type(title, into: "posting.fieldTitle")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(app.element("account.posting").waitForExistence(timeout: 10))

        app.tabBars.buttons["Browse"].tap()
        app.reach("discovery.kind").tap()
        app.buttons["Public resources"].tap()
        app.tap("discovery.card", toSee: "discovery.detailTitle")

        app.tap("listing.ask", toSee: "posting.offered")
        app.reach("posting.keepDraft").tap()
        XCTAssertEqual(app.reach("posting.fieldTitle").value as? String, title)
        app.reach("posting.sheetClose").tap()

        app.tap("listing.ask", toSee: "posting.offered")
        app.reach("posting.replaceDraft").tap()
        XCTAssertEqual(app.reach("posting.fieldTitle").value as? String,
                       "I need help accessing Fictional Community Kitchen.")
        // The next journey must not find this draft.
        app.reach("posting.delete").tap()
        XCTAssertEqual(server.publications.count, 0)
        XCTAssertEqual(server.violations, [])
    }

    private func shows(_ identifier: String, _ text: String, in app: XCUIApplication) -> Bool {
        app.descendants(matching: .any).matching(identifier: identifier)
            .matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch.waitForExistence(timeout: 20)
    }
}
