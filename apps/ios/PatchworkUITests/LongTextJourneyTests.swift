import XCTest

/// The screens where a cut-off text or button does harm, at the largest text size: with every text twice as long,
/// and from right to left. These pseudolanguages show that the layout has room, not that a translation is ready.
final class LongTextJourneyTests: XCTestCase {
    private static let largest = ["-appLanguage", "system", "-UIPreferredContentSizeCategoryName",
                                  "UICTContentSizeCategoryAccessibilityXXXL"]
    private static let doubled = largest + ["-NSDoubleLocalizedStrings", "YES"]
    private static let mirrored = largest + ["-AppleTextDirection", "YES", "-NSForceRightToLeftWritingDirection", "YES"]
    private let server = FixtureServer()

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { method, path, _ in Self.answer(method, path) }
    }

    override func tearDown() { server.stop() }

    func testConsentWithDoubleLengthText() throws {
        server.haveMember(consented: false)
        try server.start()
        let app = XCUIApplication.launched(options: Self.doubled)
        app.signInAfresh(toSee: "auth.consentHelp")
        for name in ["terms-of-use", "privacy-notice", "community-guidelines", "synthetic-data-disclosure",
                     "location-sharing-consent", "adult"] {
            _ = app.reach("consent.\(name)")
        }
        _ = app.reach("auth.accept")
    }

    func testMemberScreensWithDoubleLengthText() throws { try walk(Self.doubled) }

    func testMemberScreensFromRightToLeft() throws { try walk(Self.mirrored) }

    /// Every path starts the app again, because where a back button is depends on the language's direction.
    private func walk(_ options: [String]) throws {
        server.skipConsent()
        try server.start()
        let app = XCUIApplication.launched(options: options, tab: nil)
        for line in ["crisis.911", "crisis.988", "crisis.211", "home.ask"] { _ = app.reach(line) }

        app.signInAfresh()
        app.tap("account.posting", toSee: "posting.kept")
        for part in ["posting.zip", "posting.fieldTitle", "posting.fieldDescription", "posting.category",
                     "posting.urgency", "posting.publish"] {
            _ = app.reach(part)
        }

        openConnection(app)
        app.tap("chat.open", toSee: "chat.title")
        for part in ["chat.readable", "chat.message", "chat.send"] { _ = app.reach(part) }

        openConnection(app)
        app.tap("location.open", toSee: "location.with")
        _ = app.reach("location.start")

        openConnection(app)
        app.tap("safety.block", toSee: "safety.block.name")
        for part in ["safety.block.lasting", "safety.block.confirm"] { _ = app.reach(part) }

        app.launch()
        app.openAccount()
        app.tap("notifications.open", toSee: "notifications.counts")
        _ = app.reach("notifications.channels")
        XCTAssertEqual(server.violations, [])
    }

    private func openConnection(_ app: XCUIApplication) {
        app.launch()
        app.openAccount()
        app.tap("account.inbox", toSee: "inbox.refresh")
        app.tap("inbox.connection", toSee: "inbox.summary")
    }

    private static func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/coordination/mine"): return (200, fixture("inbox-mine"))
        case ("GET", "/inbox"): return (200, fixture("inbox"))
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"): return (200, fixture("coordination-post"))
        case ("POST", "/chat/conversations"): return (201, fixture("chat-opened"))
        case ("GET", "/chat/conversations"): return (200, fixture("chat-conversations"))
        case ("GET", "/chat/messages"): return (200, fixture("chat-messages"))
        case ("POST", "/chat/read"): return (200, fixture("chat-read"))
        case ("GET", "/notifications"): return (200, fixture("notification-list"))
        default: return nil
        }
    }

    private static func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture",
                                                "did:plc:alice": "did:plc:fixture",
                                                "did:plc:bob": "did:plc:fictionalhelper"])
    }
}
