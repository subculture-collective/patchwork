import XCTest

/// A room of a group and the conversation about a request to join one, against a server inside the test.
final class GroupChatJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private let fixtures = GroupChatFixtures()
    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [fixtures] method, path, _ in fixtures.answer(method, path) }
        server.skipConsent()
        try server.start()
        app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("groups.open", toSee: "groups.refresh")
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testAMemberReadsARoomUntilItCloses() {
        let group = "22222222-2222-4222-8222-222222222222"
        app.tap("groups.group.\(group)", toSee: "groups.members.\(group)")
        app.tap("groups.members.\(group)", toSee: "groups.admin.refresh")
        app.tap("groups.chat.55555555-5555-4555-8555-555555555555", toSee: "chat.title")
        XCTAssertEqual(app.element("chat.title").label, "Fictional pantry crew — General")
        let fromCarol = NSPredicate(format: "label CONTAINS 'carol.example.test'")
        XCTAssertTrue(app.descendants(matching: .any).matching(identifier: "chat.entry")
            .matching(fromCarol).firstMatch.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.reach("chat.readers").label.contains("people who join later"))
        fixtures.close()
        app.reachAbove("chat.refresh").tap()
        assertNothingIsLeft()
    }

    func testAnApplicantWritesAboutTheirRequestUntilItIsDecided() {
        fixtures.applying()
        app.tap("groups.requestChat.77777777-7777-4777-8777-777777777777", toSee: "chat.title")
        XCTAssertEqual(app.element("chat.title").label, "Fictional garden")
        XCTAssertTrue(app.reach("chat.readers").label.hasPrefix("Only the applicant and current group moderators"))
        fixtures.close()
        app.reachAbove("chat.refresh").tap()
        assertNothingIsLeft()
    }

    private func assertNothingIsLeft() {
        XCTAssertTrue(app.element("chat.error").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(app.element("chat.error").label.hasPrefix("This conversation is not available to you."))
        XCTAssertFalse(app.element("chat.entry").exists)
        XCTAssertFalse(app.element("chat.title").exists)
        XCTAssertFalse(app.element("chat.message").exists)
        XCTAssertEqual(server.violations, [])
    }
}

/// The server's own answers, with the member signed in here in place of the fixtures' first person.
private final class GroupChatFixtures {
    /// The server answers on its own queue and the test changes this on the main one.
    private let lock = NSLock()
    private var applicant = false
    private var closed = false

    /// This person has asked to join a group, and belongs to none. Otherwise they are a member of one.
    func applying() { lock.withLock { applicant = true } }
    /// The room closes, or the request is decided.
    func close() { lock.withLock { closed = true } }

    func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        lock.withLock { () -> (Int, [String: Any])? in
            let conversation = applicant ? "88888888-8888-4888-8888-888888888888"
                : "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
            switch (method, path) {
            case ("GET", "/groups"):
                if !applicant { return (200, fixture("group-mine")) }
                return (200, ["groups": [Any](), "invitations": [Any](), "outgoingInvitations": [Any]()])
            case ("GET", "/groups/join-requests"):
                return (200, applicant ? fixture("group-join-requests") : ["requests": [Any]()])
            case ("GET", "/identity/handles"):
                return (200, ["handles": ["did:plc:bob": "bob.example.test",
                                          "did:plc:carol": "carol.example.test"]])
            case ("POST", "/chat/conversations"):
                return (201, fixture("chat-room-opened"))
            case ("GET", "/chat/conversations"):
                return (200, fixture("chat-group-conversations"))
            case ("GET", "/chat/messages"):
                if closed {
                    let code = applicant ? "CHAT_CONVERSATION_CLOSED" : "CHAT_ROOM_CLOSED"
                    return (409, ["error": ["code": code, "message": "fictional"]])
                }
                return (200, fixture("chat-room-messages",
                                     replacing: ["bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb": conversation]))
            case ("POST", "/chat/read"):
                return (200, fixture("chat-read", replacing: ["11111111-1111-4111-8111-111111111111": conversation]))
            default:
                return nil
            }
        }
    }

    private func fixture(_ name: String, replacing: [String: String] = [:]) -> [String: Any] {
        FixtureServer.fixture(name, replacing: replacing.merging(["did:plc:alice": "did:plc:fixture"]) { $1 })
    }
}
