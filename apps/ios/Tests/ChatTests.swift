import XCTest
@testable import PatchworkCore

private let connectionId = "00000000-0000-4000-8000-000000000002"
private let conversationId = "11111111-1111-4111-8111-111111111111"
/// The fixtures' room, its conversation, and the conversation about a request to join.
private let roomId = "55555555-5555-4555-8555-555555555555"
private let roomConversationId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
private let applicationConversationId = "88888888-8888-4888-8888-888888888888"
/// The fixture conversation's last message, from the other person.
private let latest = "33333333-3333-4333-8333-333333333333"

/// Every answer here is one the server's own test produced, or a small change to it. The messages are kept in
/// `stored` and paged as the server pages them.
@MainActor
final class ChatTests: XCTestCase {
    private var stored: [[String: Any]] = []
    private var lastRead = 0
    /// What a request answers instead, by method and path. Nil is a connection that drops.
    private var instead: [String: (Int, String)?] = [:]
    private var refusedSessions = 0

    override func setUp() async throws {
        stored = try XCTUnwrap(fixture("chat-messages")["messages"] as? [[String: Any]])
        lastRead = 1
        StubServer.calls = []
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) async throws -> (Int, String) {
        let parts = try XCTUnwrap(URLComponents(string: String(call.path.dropFirst("/api".count))))
        let path = parts.path
        if let other = instead["\(call.method) \(path)"] {
            guard let other else { throw URLError(.notConnectedToInternet) }
            return other
        }
        func value(_ name: String) -> Int? { parts.queryItems?.first { $0.name == name }?.value.flatMap(Int.init) }
        switch (call.method, path) {
        case ("POST", "/chat/conversations"): return (201, try StubServer.fixture("chat-opened"))
        case ("GET", "/chat/conversations"):
            var listed = try fixture("chat-conversations")
            var conversations = try XCTUnwrap(listed["conversations"] as? [[String: Any]])
            conversations[0]["lastReadSequence"] = lastRead
            conversations += try XCTUnwrap(fixture("chat-group-conversations")["conversations"] as? [[String: Any]])
            // A kind a newer server might have.
            var unknown = conversations[1]
            unknown["id"] = "unknown-kind"
            unknown["kind"] = "broadcast"
            listed["conversations"] = conversations + [unknown]
            return try json(listed)
        case ("GET", "/chat/messages"):
            let older = stored.filter { number($0) < value("before") ?? .max }
            let page = Array(older.suffix(try XCTUnwrap(value("limit"))))
            let more: Any = older.count > page.count ? number(page[0]) : NSNull()
            return try json(["messages": page, "nextCursor": more])
        case ("GET", "/identity/handles"):
            let asked = parts.queryItems?.first { $0.name == "dids" }?.value?.split(separator: ",").map(String.init)
            let known = ["did:plc:bob": "bob.example.test", "did:plc:carol": "carol.example.test"]
            return try json(["handles": known.filter { asked?.contains($0.key) == true }])
        case ("POST", "/chat/messages"):
            var sent = try fixture("chat-sent")
            var message = try XCTUnwrap(sent["message"] as? [String: Any])
            message["id"] = "sent"
            message["conversationId"] = call.body["conversationId"]
            message["sequence"] = number(stored[stored.count - 1]) + 1
            message["body"] = call.body["body"]
            stored.append(message)
            sent["message"] = message
            return try json(sent, 201)
        case ("POST", "/chat/read"):
            var read = try fixture("chat-read")
            let through = call.body["throughMessageId"] as? String
            lastRead = number(try XCTUnwrap(stored.first { $0["id"] as? String == through }))
            read["lastReadSequence"] = lastRead
            read["conversationId"] = call.body["conversationId"]
            return try json(read)
        case ("POST", "/chat/messages/redactions"):
            let index = try XCTUnwrap(stored.firstIndex { $0["id"] as? String == call.body["messageId"] as? String })
            redact(index)
            return try json(["message": stored[index]])
        case ("POST", "/chat/reports"): return (201, try StubServer.fixture("chat-reported"))
        default: throw URLError(.badURL)
        }
    }

    private func make(_ target: ChatTarget = .connection(connectionId),
                      pause: @escaping (Duration) async throws -> Void = { _ in throw CancellationError() }) -> ChatModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { self.refusedSessions += 1 })
        return ChatModel(api: ChatAPI(api: api, did: "did:plc:alice"), target: target, pause: pause)
    }

    /// A model that has read the conversation.
    private func opened() async -> ChatModel {
        let model = make()
        await model.watch()
        StubServer.calls = []
        return model
    }

    private func fixture(_ name: String) throws -> [String: Any] {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func json(_ object: Any, _ status: Int = 200) throws -> (Int, String) {
        (status, String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self))
    }

    private func refuse(_ path: String, _ status: Int, _ code: String) throws {
        instead[path] = try json(["error": ["code": code, "message": "fictional"]], status)
    }

    private func refuse(_ path: String, _ name: String) throws {
        let refusal = try XCTUnwrap(fixture("chat-refusals")[name] as? [String: Any])
        try refuse(path, XCTUnwrap(refusal["status"] as? Int), XCTUnwrap(refusal["code"] as? String))
    }

    private func number(_ message: [String: Any]) -> Int { message["sequence"] as? Int ?? 0 }

    private func redact(_ index: Int) {
        stored[index]["body"] = NSNull()
        stored[index]["status"] = "redacted"
    }

    /// The other person writes until the conversation holds `count` messages.
    private func arrive(upTo count: Int) {
        while stored.count < count {
            var message = stored[stored.count - 1]
            let next = number(message) + 1
            message["id"] = "message-\(next)"
            message["sequence"] = next
            message["authorDid"] = "did:plc:bob"
            message["body"] = "Fictional message \(next)"
            message["status"] = "active"
            stored.append(message)
        }
    }

    private func calls(_ path: String) -> [StubServer.Call] {
        StubServer.calls.filter { $0.method == "POST" && $0.path == "/api" + path }
    }
    private func keys(_ path: String) -> [String?] { calls(path).map { $0.headers["Idempotency-Key"] } }

    func testOpensTheConversationOfAConnection() async throws {
        let model = make()
        await model.watch()
        XCTAssertEqual(calls("/chat/conversations").first?.body as? [String: String],
                       ["kind": "direct", "connectionId": connectionId])
        XCTAssertEqual(model.conversation?.id, conversationId)
        XCTAssertEqual(model.handle(of: "did:plc:bob"), "@bob.example.test")
        XCTAssertEqual(model.messages.map(\.text), ["I am home until five.", nil, "On my way."])
        XCTAssertEqual(model.messages.map { model.own($0) }, [true, false, false])
        XCTAssertNil(model.older)
        XCTAssertEqual(model.firstUnread, "message-2")
        XCTAssertNil(model.loadFailure)
        // Nothing said, and nobody, shows in a log or a dump.
        var printed = "\(model.messages) \(String(describing: model.conversation))"
        dump(model, to: &printed)
        dump(model.messages, to: &printed)
        dump(model.conversation, to: &printed)
        for secret in ["home until", "did:plc:bob", "bob.example"] { XCTAssertFalse(printed.contains(secret), secret) }
        // An entry of the inbox names the conversation, and nothing is opened anew.
        StubServer.calls = []
        let entry = make(.conversation(conversationId))
        await entry.watch()
        XCTAssertEqual(entry.messages.count, 3)
        XCTAssertEqual(calls("/chat/conversations").count, 0)
        // A kind this version does not know is not opened.
        let unknown = make(.conversation("unknown-kind"))
        await unknown.watch()
        XCTAssertNil(unknown.conversation)
        XCTAssertEqual(unknown.loadFailure, "chat.unavailable")
    }

    /// The server holds the fixtures' messages of several people, in this conversation.
    private func storeMessagesOfSeveral(in conversation: String) throws {
        let messages = try XCTUnwrap(fixture("chat-room-messages")["messages"] as? [[String: Any]])
        stored = messages.map { $0.merging(["conversationId": conversation]) { $1 } }
    }

    private var lookups: Int { StubServer.calls.filter { $0.path.hasPrefix("/api/identity/handles") }.count }

    func testOpensARoomAndSaysWhoWroteEachMessage() async throws {
        try storeMessagesOfSeveral(in: roomConversationId)
        instead["POST /chat/conversations"] = (201, try StubServer.fixture("chat-room-opened"))
        let model = make(.room(roomId))
        await model.watch()
        XCTAssertEqual(calls("/chat/conversations").first?.body as? [String: String],
                       ["kind": "group", "roomId": roomId])
        XCTAssertEqual(model.kind, .room)
        XCTAssertEqual(model.conversation?.title, "Fictional pantry crew — General")
        XCTAssertEqual(model.messages.map { message in message.authorDid.flatMap { model.handle(of: $0) } },
                       [nil, "@carol.example.test", nil, "@bob.example.test"])
        XCTAssertEqual(model.messages.map { model.own($0) }, [false, false, true, false])
        XCTAssertEqual(model.firstUnread, "message-4")
        XCTAssertEqual(lookups, 1)
        // Someone without a handle is asked about once, and someone new is named when they write.
        arrive(upTo: 5)
        stored[4]["authorDid"] = "did:plc:fictionalstranger"
        await model.watch()
        await model.watch()
        XCTAssertEqual(lookups, 2)
        XCTAssertNil(model.handle(of: "did:plc:fictionalstranger"))
        // Sending, reading and reporting work as between two people.
        await model.saw(["message-4", "message-5"])
        XCTAssertEqual(calls("/chat/read").last?.body["conversationId"] as? String, roomConversationId)
        model.draft = "I will bring the list."
        await model.send()
        XCTAssertEqual(model.notice?.key, "chat.sent")
        await model.report(model.messages[1])
        XCTAssertEqual(model.notice?.key, "chat.reported")
    }

    func testNamesAreAskedForAgainAfterAFailure() async throws {
        try storeMessagesOfSeveral(in: roomConversationId)
        try refuse("GET /identity/handles", 503, "SERVICE_UNAVAILABLE")
        let model = make(.conversation(roomConversationId))
        await model.watch()
        XCTAssertEqual(model.messages.count, 4)
        XCTAssertEqual(model.handles, [:])
        instead = [:]
        await model.watch()
        XCTAssertEqual(model.handle(of: "did:plc:carol"), "@carol.example.test")
    }

    func testARoomAndARequestThatClosedToThisPersonAreCleared() async throws {
        let refusals = try fixture("chat-group-refusals")
        for (scope, conversation) in [("room", roomConversationId), ("joinRequest", applicationConversationId)] {
            let cases = try XCTUnwrap(refusals[scope] as? [String: [String: Any]])
            for (name, refusal) in cases {
                for method in ["GET", "POST"] {
                    instead = [:]
                    try storeMessagesOfSeveral(in: conversation)
                    let model = make(.conversation(conversation))
                    await model.watch()
                    XCTAssertEqual(model.messages.count, stored.count, name)
                    model.draft = "Unsent words"
                    try refuse("\(method) /chat/messages", XCTUnwrap(refusal["status"] as? Int),
                               XCTUnwrap(refusal["code"] as? String))
                    if method == "POST" { await model.send() } else { await model.watch() }
                    XCTAssertNil(model.conversation, name)
                    XCTAssertEqual(model.messages, [], name)
                    XCTAssertEqual(model.handles, [:], name)
                    XCTAssertEqual(model.draft, "", name)
                    XCTAssertEqual(model.loadFailure, "chat.unavailable", name)
                }
            }
        }
        // A room that cannot be opened reads nothing, and a conversation the server does not list reads the same.
        instead = [:]
        try refuse("POST /chat/conversations", 409, "CHAT_ROOM_CLOSED")
        for target in [ChatTarget.room(roomId), .conversation("not-listed")] {
            StubServer.calls = []
            let model = make(target)
            await model.watch()
            XCTAssertEqual(model.loadFailure, "chat.unavailable")
            XCTAssertFalse(StubServer.calls.contains { $0.path.hasPrefix("/api/chat/messages") })
        }
    }

    func testTheConversationAboutARequestIsNamedByTheServer() async throws {
        try storeMessagesOfSeveral(in: applicationConversationId)
        let model = make(.conversation(applicationConversationId))
        await model.watch()
        XCTAssertEqual(model.kind, .application)
        XCTAssertEqual(model.conversation?.title, "Fictional garden")
        XCTAssertEqual(calls("/chat/conversations").count, 0)
        // Its ID comes from the server's list of requests.
        instead["GET /groups/join-requests"] = (200, try StubServer.fixture("group-join-requests"))
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        let requests = try await GroupsAPI(api: api, did: "did:plc:alice").applications()
        XCTAssertEqual(requests.map(\.conversationId), [applicationConversationId])
    }

    func testReadsOlderMessagesAndLeavesNoGapAndNoRemovedText() async throws {
        arrive(upTo: 150)
        let model = await opened()
        XCTAssertEqual(model.messages.map(\.sequence), Array(121...150))
        XCTAssertEqual(model.older, 121)
        await model.loadOlder()
        XCTAssertEqual(model.messages.map(\.sequence), Array(91...150))
        XCTAssertEqual(model.older, 91)
        // More arrive than a page holds, and one far above them is removed.
        arrive(upTo: 290)
        redact(94)
        await model.watch()
        XCTAssertEqual(model.messages.map(\.sequence), Array(91...290))
        XCTAssertEqual(model.older, 91)
        XCTAssertNil(model.messages.first { $0.sequence == 95 }?.text)
        XCTAssertEqual(model.arrived, 140)
        // What cannot be read stays where it was, and says so.
        instead["GET /chat/messages"] = .some(nil)
        await model.loadOlder()
        XCTAssertTrue(model.olderFailed)
        XCTAssertFalse(model.loadingOlder)
        XCTAssertTrue(model.stale)
        XCTAssertEqual(model.messages.count, 200)
    }

    func testALostAnswerRepeatsTheKeyAndNeverShowsSuccess() async throws {
        let model = await opened()
        model.draft = "  See you soon.  "
        instead["POST /chat/messages"] = .some(nil)
        await model.send()
        XCTAssertEqual(model.notice?.key, "chat.unconfirmed")
        XCTAssertTrue(model.unconfirmed)
        XCTAssertEqual(model.draft, "  See you soon.  ")
        XCTAssertEqual(model.sentCount, 0)
        // Too many requests says nothing about the first try.
        try refuse("POST /chat/messages", 429, "RATE_LIMITED")
        await model.send()
        XCTAssertTrue(model.unconfirmed)
        instead = [:]
        await model.send()
        XCTAssertEqual(model.notice?.key, "chat.sent")
        XCTAssertFalse(model.unconfirmed)
        XCTAssertEqual(model.draft, "")
        XCTAssertEqual(model.sentCount, 1)
        XCTAssertEqual(Set(keys("/chat/messages")).count, 1)
        XCTAssertEqual(calls("/chat/messages").count, 3)
        let body = calls("/chat/messages")[0].body as? [String: String]
        XCTAssertEqual(body?["body"], "See you soon.")
        XCTAssertEqual(body?["clientMessageId"], keys("/chat/messages")[0])
        XCTAssertEqual(model.messages.last?.text, "See you soon.")
    }

    func testEditedTextAfterALostAnswerIsNotSentTwice() async throws {
        let model = await opened()
        model.draft = "See you at five."
        instead["POST /chat/messages"] = .some(nil)
        await model.send()
        model.draft = "See you at six."
        try refuse("POST /chat/messages", "changedText")
        await model.send()
        XCTAssertEqual(model.notice?.key, "chat.sentEarlier")
        XCTAssertEqual(model.draft, "See you at six.")
        XCTAssertFalse(model.unconfirmed)
        XCTAssertEqual(model.sentCount, 0)
        XCTAssertEqual(keys("/chat/messages")[0], keys("/chat/messages")[1])
        // Sent again, it is a new message.
        instead = [:]
        await model.send()
        XCTAssertNotEqual(keys("/chat/messages")[2], keys("/chat/messages")[0])
        XCTAssertEqual(model.notice?.key, "chat.sent")
        // A refusal that names the limit ends the try. Its words stay to be sent later.
        model.draft = "One more."
        try refuse("POST /chat/messages", "tooMany")
        await model.send()
        XCTAssertEqual(model.notice?.key, "chat.refusedLimit")
        XCTAssertEqual(model.draft, "One more.")
        XCTAssertFalse(model.unconfirmed)
        // Nothing empty or too long is sent.
        for draft in ["   ", String(repeating: "a", count: 2001), String(repeating: "🌱", count: 1001)] {
            model.draft = draft
            XCTAssertFalse(model.canSend)
        }
    }

    func testARefusedConversationIsClearedFromMemory() async throws {
        let cases = ["blocked", "connectionEnded", "closed", "missing", "deactivated", "underReview"]
        for name in cases {
            for method in ["GET", "POST"] {
                instead = [:]
                let model = await opened()
                model.draft = "Unsent words"
                try refuse("\(method) /chat/messages", name)
                if method == "POST" { await model.send() } else { await model.watch() }
                XCTAssertNil(model.conversation, name)
                XCTAssertEqual(model.handles, [:], name)
                XCTAssertEqual(model.messages, [], name)
                XCTAssertEqual(model.draft, "", name)
                XCTAssertNil(model.notice, name)
                XCTAssertEqual(model.loadFailure, "chat.unavailable", name)
                XCTAssertFalse(model.paused, name)
            }
        }
        // It is not read again until the member asks.
        instead = [:]
        let model = await opened()
        try refuse("GET /chat/messages", 403, "ACCOUNT_DEACTIVATED")
        await model.watch()
        XCTAssertEqual(model.loadFailure, "auth.deactivated")
        XCTAssertEqual(refusedSessions, 1)
        instead = [:]
        StubServer.calls = []
        await model.watch()
        XCTAssertEqual(StubServer.calls.count, 0)
        model.reload()
        await model.watch()
        XCTAssertEqual(model.messages.count, 3)
    }

    func testAnUnreachableServerKeepsWhatIsOnScreenAsOutOfDate() async throws {
        let model = await opened()
        for (status, code) in [(429, "RATE_LIMITED"), (503, "MAINTENANCE_MODE_ACTIVE")] {
            try refuse("GET /chat/messages", status, code)
            await model.watch()
            XCTAssertTrue(model.stale)
            XCTAssertEqual(model.messages.count, 3)
        }
        instead["GET /chat/messages"] = .some(nil)
        await model.watch()
        XCTAssertEqual(model.messages.count, 3)
        instead = [:]
        await model.watch()
        XCTAssertFalse(model.stale)
        // An answer that is not about this conversation is not kept.
        instead["GET /chat/messages"] = (200, try StubServer.fixture("chat-room-messages"))
        await model.watch()
        XCTAssertEqual(model.messages, [])
        XCTAssertEqual(model.loadFailure, "member.failed")
    }

    /// Answers nothing until the first request is let go, so a test can act while it is on its way.
    private func holdTheNextRequest() -> (arrived: XCTestExpectation, release: () -> Void) {
        var held: CheckedContinuation<Void, Never>?
        var holding = true
        let arrived = expectation(description: "a request is on its way")
        StubServer.answer = { call in
            if holding {
                holding = false
                await withCheckedContinuation { held = $0; arrived.fulfill() }
            }
            return try await self.answer(call)
        }
        return (arrived, { held?.resume() })
    }

    func testLeavingForAWhileKeepsTheMessagesTheWordsAndTheKey() async throws {
        let model = await opened()
        model.draft = "See you at five."
        instead["POST /chat/messages"] = .some(nil)
        await model.send()
        instead = [:]
        // Out of sight, the screen cancels the reading, in the middle of a request or not.
        let request = holdTheNextRequest()
        let reading = Task { await model.watch() }
        await fulfillment(of: [request.arrived], timeout: 5)
        reading.cancel()
        await reading.value
        request.release()
        XCTAssertEqual(model.messages.count, 3)
        XCTAssertEqual(model.draft, "See you at five.")
        XCTAssertTrue(model.unconfirmed)
        XCTAssertFalse(model.stale)
        XCTAssertNil(model.loadFailure)
        // Back in sight, it reads again, and the retry is the same message.
        arrive(upTo: 4)
        await model.watch()
        XCTAssertEqual(model.messages.count, 4)
        await model.send()
        XCTAssertEqual(Set(keys("/chat/messages")).count, 1)
        XCTAssertEqual(model.draft, "")
    }

    func testAnAnswerThatArrivesAfterAccessEndedIsDropped() async throws {
        let model = await opened()
        model.draft = "Unsent words"
        try refuse("POST /chat/read", "blocked")
        let request = holdTheNextRequest()
        let sending = Task { await model.send() }
        await fulfillment(of: [request.arrived], timeout: 5)
        await model.saw(["message-2", latest])
        XCTAssertNil(model.conversation)
        XCTAssertEqual(model.messages, [])
        XCTAssertEqual(model.draft, "")
        request.release()
        await sending.value
        XCTAssertEqual(model.messages, [])
        XCTAssertNil(model.notice)
        XCTAssertFalse(model.sending)
        XCTAssertEqual(model.sentCount, 0)
    }

    func testMarksOnlyWhatWasOnScreenAndNeverPastAnUnreadMessage() async throws {
        arrive(upTo: 5)
        let model = await opened()
        // Messages 2 to 5 are unread, and 2 has not been on screen.
        await model.saw([latest, "message-4"])
        XCTAssertEqual(calls("/chat/read").count, 0)
        await model.saw(["message-2"])
        XCTAssertEqual(calls("/chat/read").last?.body["throughMessageId"] as? String, "message-4")
        await model.saw(["message-2"])
        XCTAssertEqual(calls("/chat/read").count, 1)
        await model.saw(["message-5"])
        XCTAssertEqual(calls("/chat/read").last?.body["throughMessageId"] as? String, "message-5")
        // While unread messages may be above what is loaded, nothing is marked.
        arrive(upTo: 50)
        lastRead = 1
        let behind = await opened()
        await behind.saw(Set(behind.messages.map(\.id)))
        XCTAssertEqual(calls("/chat/read").count, 0)
        await behind.loadOlder()
        await behind.saw(Set(behind.messages.map(\.id)))
        XCTAssertEqual(calls("/chat/read").last?.body["throughMessageId"] as? String, "message-50")
    }

    func testRemovesOwnMessagesAndReportsTheOtherPersons() async throws {
        let model = await opened()
        let mine = model.messages[0], theirs = model.messages[2]
        await model.remove(theirs)
        await model.report(mine)
        XCTAssertEqual(StubServer.calls.count, 0)

        instead["POST /chat/reports"] = .some(nil)
        await model.report(theirs)
        XCTAssertEqual(model.notice, ChatNotice(key: "chat.changeUnconfirmed", message: latest))
        instead = [:]
        await model.report(theirs)
        XCTAssertEqual(model.notice, ChatNotice(key: "chat.reported", message: latest))
        XCTAssertEqual(Set(keys("/chat/reports")).count, 1)
        // The report names the message. Its text is not sent.
        XCTAssertEqual(calls("/chat/reports")[0].body as? [String: String],
                       ["conversationId": conversationId, "messageId": latest, "reason": "other"])
        try refuse("POST /chat/reports", "notReportable")
        await model.report(theirs)
        XCTAssertEqual(model.notice?.key, "chat.refusedReport")
        try refuse("POST /chat/messages/redactions", "notRemovable")
        await model.remove(mine)
        XCTAssertEqual(model.notice?.key, "chat.refusedRemove")
        XCTAssertEqual(model.messages.count, 3)

        // The text goes even when the conversation cannot be read right after.
        instead = ["GET /chat/messages": nil]
        await model.remove(mine)
        XCTAssertEqual(model.notice, ChatNotice(key: "chat.removed", message: mine.id))
        XCTAssertNil(model.messages[0].text)
    }

    func testReadsByItselfForTenMinutesAndLessOftenWithALongHistory() async throws {
        var waits: [Duration] = []
        let model = make { waits.append($0) }
        await model.watch()
        XCTAssertTrue(model.paused)
        XCTAssertEqual(waits, Array(repeating: .seconds(10), count: 60))
        XCTAssertEqual(StubServer.calls.filter { $0.path.hasPrefix("/api/chat/messages") }.count, 61)
        // 120 messages take two requests to read again.
        arrive(upTo: 120)
        waits = []
        await model.watch()
        XCTAssertEqual(model.messages.count, 120)
        XCTAssertEqual(waits, Array(repeating: .seconds(20), count: 30))
    }
}
