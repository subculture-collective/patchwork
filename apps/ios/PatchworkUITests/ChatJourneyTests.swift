import XCTest

/// The conversation of one connection against a server inside the test.
final class ChatJourneyTests: XCTestCase {
    private let server = FixtureServer()
    private var app: XCUIApplication!
    private var tries = 0
    private var sent = false
    private var removed = false
    private var ended = false

    override func setUpWithError() throws {
        continueAfterFailure = false
        server.feature = { [unowned self] method, path, _ in answer(method, path) }
        server.skipConsent()
        try server.start()
        app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.signInAfresh()
        app.tap("account.inbox", toSee: "inbox.refresh")
        app.tap("inbox.connection", toSee: "inbox.summary")
        app.tap("chat.open", toSee: "chat.title")
    }

    override func tearDown() {
        // The Keychain outlives the app, and the other tests expect a signed-out phone.
        let app = XCUIApplication.launched(options: ["-appLanguage", "system"])
        app.openAccount()
        if app.element("auth.logout").waitForExistence(timeout: 10) { app.tap("auth.logout", toSee: "auth.start") }
        server.stop()
    }

    func testSendsAgainAfterALostAnswer() {
        XCTAssertTrue(app.reach("chat.readable").label.contains("not end-to-end encrypted"))
        app.type("See you soon.", into: "chat.message")
        app.reach("chat.send").tap()
        XCTAssertTrue(app.reach("chat.notice").label.hasPrefix("Patchwork did not confirm"))
        XCTAssertEqual(app.reach("chat.send").label, "Retry message")
        // Another tab keeps what was typed, and that it was not confirmed.
        app.tabBars.buttons["Browse"].tap()
        app.openAccount()
        XCTAssertEqual(app.reach("chat.message").value as? String, "See you soon.")
        XCTAssertEqual(app.reach("chat.send").label, "Retry message")
        app.reach("chat.send").tap()
        let done = app.element("chat.notice")
        let confirmed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == %@", "Message sent."),
                                                  object: done)
        XCTAssertEqual(XCTWaiter().wait(for: [confirmed], timeout: 10), .completed)
        XCTAssertEqual(tries, 2)
        // A screen that was closed starts empty.
        app.type("Not sent.", into: "chat.message")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.tap("chat.open", toSee: "chat.title")
        XCTAssertNotEqual(app.reach("chat.message").value as? String, "Not sent.")
        XCTAssertEqual(server.violations, [])
    }

    func testRemovesAMessageAndClearsAConversationThatEnded() {
        app.reach("chat.remove").tap()
        let question = app.alerts.firstMatch
        XCTAssertTrue(question.waitForExistence(timeout: 10))
        question.buttons["Remove"].tap()
        XCTAssertEqual(app.reach("chat.changeNotice").label, "Message removed.")
        XCTAssertTrue(removed)
        XCTAssertFalse(app.element("chat.remove").exists)
        ended = true
        app.reachAbove("chat.refresh").tap()
        XCTAssertTrue(app.element("chat.error").waitForExistence(timeout: 10))
        XCTAssertFalse(app.element("chat.entry").exists)
        XCTAssertFalse(app.element("chat.title").exists)
        XCTAssertFalse(app.element("chat.message").exists)
        XCTAssertEqual(server.violations, [])
    }

    private func answer(_ method: String, _ path: String) -> (Int, [String: Any])? {
        switch (method, path) {
        case ("GET", "/coordination/mine"):
            return (200, fixture("inbox-mine"))
        case ("GET", "/inbox"):
            return (200, fixture("inbox"))
        case ("GET", "/identity/handles"):
            return (200, ["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case ("GET", "/query/aid-post"):
            return (200, fixture("coordination-post"))
        case ("POST", "/chat/conversations"):
            return (201, fixture("chat-opened"))
        case ("GET", "/chat/conversations"):
            return (200, fixture("chat-conversations"))
        case ("GET", "/chat/messages"):
            if ended { return (409, ["error": ["code": "CHAT_CONNECTION_INACTIVE", "message": "fictional"]]) }
            var page = fixture("chat-messages")
            var messages = page["messages"] as? [[String: Any]] ?? []
            if removed, !messages.isEmpty {
                messages[0]["status"] = "redacted"
                messages[0]["body"] = NSNull()
            }
            if sent, var message = fixture("chat-sent")["message"] as? [String: Any] {
                message["id"] = "sent"
                message["sequence"] = 4
                messages.append(message)
            }
            page["messages"] = messages
            return (200, page)
        case ("POST", "/chat/messages"):
            // The first answer is lost.
            tries += 1
            if tries == 1 { return (500, ["error": ["code": "REQUEST_FAILED", "message": "fictional"]]) }
            sent = true
            return (201, fixture("chat-sent"))
        case ("POST", "/chat/read"):
            return (200, fixture("chat-read"))
        case ("POST", "/chat/messages/redactions"):
            removed = true
            var answer = fixture("chat-removed")
            if var message = answer["message"] as? [String: Any] {
                message["id"] = "message-1"
                message["sequence"] = 1
                answer["message"] = message
            }
            return (200, answer)
        default:
            return nil
        }
    }

    /// The server's own answer, with the member signed in here as the one who writes first, and the other
    /// person of the inbox's connection as the one who answers.
    private func fixture(_ name: String) -> [String: Any] {
        FixtureServer.fixture(name, replacing: ["did:plc:fictionalowner": "did:plc:fixture",
                                                "did:plc:alice": "did:plc:fixture",
                                                "did:plc:bob": "did:plc:fictionalhelper"])
    }
}
