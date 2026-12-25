import XCTest

/// The member's notifications, and what a tapped notification and a link open, against a server inside the test.
/// Nothing here asks Apple for anything: this build has no push.
final class NotificationsJourneyTests: XCTestCase {
    private static let group = "33333333-3333-4333-8333-333333333333"
    private let server = FixtureServer()
    private var read = false

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [unowned self] method, path, _ in answer(method, path) }
        server.skipConsent()
        try server.start()
    }

    override func tearDown() { server.stop() }

    func testReadsTheListAndSaysThatThisBuildHasNoPhoneNotifications() {
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh(toSee: "notifications.open")
        app.tap("notifications.open", toSee: "notifications.counts")
        XCTAssertEqual(app.element("notifications.counts").label, "2 unread · 4 active")
        app.reach("notifications.readAll").tap()
        XCTAssertTrue(app.element("notifications.notice").waitForExistence(timeout: 10))
        XCTAssertTrue(read)
        app.tap("notifications.channels", toSee: "channels.phone")
        XCTAssertTrue(app.element("channels.phone").label.hasPrefix("This version of the app cannot show phone notifications."))
        XCTAssertFalse(app.element("channels.phone.on").exists)
        XCTAssertEqual(server.violations, [])
    }

    func testATappedNotificationStartsTheAppOnItsScreen() {
        // The invitation in the shared list.
        let app = launched(["-PatchworkTappedNotification", "7d1f3c52-0000-4000-8000-000000000103"])
        XCTAssertTrue(app.element("groups.refresh").waitForExistence(timeout: 60), app.debugDescription)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(app.element("notifications.refresh").waitForExistence(timeout: 10))
        XCTAssertEqual(server.violations, [])
    }

    func testALinkToAGroupShowsItsPublicPage() {
        let app = launched(["-PatchworkLink", "http://127.0.0.1:5173/groups?group=\(Self.group)"])
        XCTAssertTrue(app.element("groups.found").waitForExistence(timeout: 60), app.debugDescription)
        XCTAssertEqual(app.element("groups.found").label, "Fictional garden")
        XCTAssertEqual(server.violations, [])
    }

    private func launched(_ options: [String]) -> XCUIApplication {
        XCUIApplication.launched(options: ["-appLanguage", "system", "-PatchworkSession", FixtureServer.memberSession,
                                           "-PatchworkSessionEnd", String(Int(FixtureServer.memberSessionEnd))] + options)
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/notifications"): return (200, FixtureServer.fixture("notification-list"))
        case ("GET", "/notifications/channels"):
            return (200, FixtureServer.fixture("notification-channels")["none"] as? [String: Any] ?? [:])
        case ("POST", "/notifications/read-all"):
            read = true
            return (200, ["updated": 2])
        case ("POST", "/notifications/read"): return (200, ["updated": true])
        case ("GET", "/groups"): return (200, FixtureServer.fixture("group-mine"))
        case ("GET", "/groups/join-requests"): return (200, ["requests": [Any]()])
        case ("GET", "/groups/details"): return (200, FixtureServer.fixture("group-details"))
        case ("GET", "/identity/handles"): return (200, FixtureServer.fixture("identity-handles"))
        default: return nil
        }
    }
}
