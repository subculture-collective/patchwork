import XCTest
@testable import PatchworkCore

private let uri = "at://did:plc:fictionalowner/app.patchwork.aid.post/groceries"
private let connectionId = "00000000-0000-4000-8000-000000000002"

/// Every answer here is one the server's own test produced, or a small change to it.
@MainActor
final class InboxTests: XCTestCase {
    private var mine = NSMutableDictionary(), listed = NSMutableDictionary()
    /// What a path answers instead. Nil is a connection that drops.
    private var instead: [String: (Int, String)?] = [:]
    private var refusedSessions = 0

    override func setUp() async throws {
        mine = try fixture("inbox-mine")
        listed = try fixture("inbox")
        StubServer.calls = []
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) async throws -> (Int, String) {
        let path = String(call.path.dropFirst("/api".count).prefix { $0 != "?" })
        if let other = instead[path] {
            guard let other else { throw URLError(.notConnectedToInternet) }
            return other
        }
        switch path {
        case "/coordination/mine": return try json(mine)
        case "/inbox": return try json(listed)
        case "/identity/handles": return try json(["handles": ["did:plc:fictionalhelper": "helper.example.test"]])
        case "/query/aid-post": return (200, try StubServer.fixture("coordination-post"))
        case "/inbox/read":
            entry(0)["readAt"] = "2026-12-01T12:00:00.000Z"
            listed["unread"] = 1
            return (200, try StubServer.fixture("inbox-read"))
        case "/coordination/connections":
            let changed = try fixture("inbox-connection-completed")
            if call.body["action"] as? String == "cancel" {
                (changed["connection"] as! NSMutableDictionary)["status"] = "cancelled"
            }
            connection["status"] = (changed["connection"] as! NSDictionary)["status"]
            return try json(changed)
        default: throw URLError(.badURL)
        }
    }

    private func make(pause: @escaping () async throws -> Void = { throw CancellationError() }) -> InboxModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { self.refusedSessions += 1 })
        return InboxModel(api: InboxAPI(api: api, did: "did:plc:fictionalowner"), pause: pause)
    }

    // Fixtures come back as dictionaries that can be changed in place.
    private func fixture(_ name: String) throws -> NSMutableDictionary {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data, options: .mutableContainers) as? NSMutableDictionary)
    }

    private func json(_ object: Any, _ status: Int = 200) throws -> (Int, String) {
        (status, String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self))
    }

    private func refuse(_ path: String, _ status: Int, _ code: String) throws {
        instead[path] = try json(["error": ["code": code, "message": "fictional"]], status)
    }

    private func refuse(_ path: String, _ name: String) throws {
        let refusal = try XCTUnwrap(fixture("coordination-refusals")[name] as? NSDictionary)
        try refuse(path, XCTUnwrap(refusal["status"] as? Int), XCTUnwrap(refusal["code"] as? String))
    }

    private var connection: NSMutableDictionary { (mine["connections"] as! NSMutableArray)[0] as! NSMutableDictionary }
    private func entry(_ index: Int) -> NSMutableDictionary {
        (listed["items"] as! NSMutableArray)[index] as! NSMutableDictionary
    }
    private func changes() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }
    private func keys() -> [String?] { changes().map { $0.headers["Idempotency-Key"] } }

    /// A model that has read the inbox, or the connection's screen.
    private func opened(open: String? = nil) async -> InboxModel {
        let model = make()
        await model.watch(open)
        StubServer.calls = []
        return model
    }

    func testReadsConnectionsActivityNamesAndThePostOnScreen() async throws {
        let model = make()
        await model.watch(connectionId)
        let data = try XCTUnwrap(model.data)
        XCTAssertEqual(data.connections.map(\.status), ["active"])
        XCTAssertEqual(data.entries.map(\.type), ["outcome", "offer"])
        XCTAssertEqual(data.unread, 2)
        XCTAssertEqual(data.name(of: "did:plc:fictionalhelper"), "@helper.example.test")
        XCTAssertEqual(model.post?.title, "Groceries needed")
        XCTAssertEqual(data.entries.map(data.place), [.connection(connectionId), .post(uri)])
        // Names and titles are a convenience.
        try refuse("/identity/handles", 503, "UNAVAILABLE")
        instead["/query/aid-post"] = .some(nil)
        await model.watch(connectionId)
        XCTAssertEqual(model.data?.connections.count, 1)
        XCTAssertNil(model.data?.handles["did:plc:fictionalhelper"])
        XCTAssertNil(model.post)
    }

    func testFollowsOnlyAddressesTheAppKnows() async throws {
        let read = await opened()
        let data = try XCTUnwrap(read.data)
        func place(_ address: String, about: [String: String] = [:]) throws -> InboxPlace? {
            let entry: [String: Any] = ["id": "fictional", "type": "other", "title": "Fictional", "summary": "Fictional",
                                        "actionUrl": address, "metadata": about, "occurredAt": "2026-12-01T12:00:00.000Z"]
            let read = try JSONDecoder().decode(InboxEntry.self,
                                                from: JSONSerialization.data(withJSONObject: entry))
            return data.place(read)
        }
        XCTAssertEqual(try place("/scheduling?connection=\(connectionId)"), .connection(connectionId))
        XCTAssertEqual(try place("/inbox", about: ["offerId": "00000000-0000-4000-8000-000000000001"]), .post(uri))
        XCTAssertEqual(try place("/inbox?connection=unlisted", about: ["requestUri": uri]), .post(uri))
        XCTAssertEqual(try place("/groups"), .groups)
        XCTAssertEqual(try place("/organizations?organizationId=fictional"), .organizations)
        XCTAssertEqual(try place("/chat?conversation=fictional"), .website)
        for kind in ["direct", "group", "join-request"] {
            XCTAssertEqual(try place("/chat?conversation=fictional",
                                     about: ["conversationId": "fictional", "kind": kind]), .chat("fictional"))
        }
        XCTAssertEqual(try place("/chat?conversation=fictional",
                                 about: ["conversationId": "fictional", "kind": "broadcast"]), .website)
        XCTAssertEqual(try place("/verification"), .website)
        for address in ["https://example.test/groups", "//example.test/groups", "/elsewhere", "/inbox?uri=not-a-post"] {
            XCTAssertNil(try place(address), address)
        }
    }

    func testAFailedOrRefusedReadClearsTheScreen() async throws {
        let cases: [(String, Int, String, String, Int)] = [
            ("/coordination/mine", 401, "SESSION_INVALID", "member.failed", 1),
            ("/inbox", 403, "ACCOUNT_DEACTIVATED", "auth.deactivated", 1),
            ("/identity/handles", 401, "SESSION_EXPIRED", "auth.expired", 1),
            ("/query/aid-post", 403, "FORBIDDEN", "member.failed", 0),
            ("/inbox", 500, "UNAVAILABLE", "member.failed", 0),
        ]
        for (path, status, code, text, refused) in cases {
            instead = [:]
            refusedSessions = 0
            let model = await opened(open: connectionId)
            try refuse(path, status, code)
            await model.watch(connectionId)
            XCTAssertNil(model.data, path)
            XCTAssertNil(model.post, path)
            XCTAssertEqual(model.loadFailure, text, path)
            XCTAssertEqual(refusedSessions, refused, path)
        }
        // A connection that names two other people is not shown.
        instead = [:]
        connection["requesterDid"] = "did:plc:fictionalstranger"
        let model = make()
        await model.watch()
        XCTAssertNil(model.data)
        XCTAssertEqual(model.loadFailure, "member.failed")
    }

    func testReadsByItselfOnlySoOftenAndStopsWithItsTask() async throws {
        var pauses = 0
        let model = make { pauses += 1 }
        await model.watch()
        XCTAssertTrue(model.paused)
        XCTAssertEqual(pauses, InboxModel.refreshLimit)
        XCTAssertEqual(StubServer.calls.filter { $0.path == "/api/coordination/mine" }.count, 1 + InboxModel.refreshLimit)
        // Cancelled while it waits, it reads no more.
        StubServer.calls = []
        let left = make()
        await left.watch()
        XCTAssertFalse(left.paused)
        XCTAssertEqual(StubServer.calls.filter { $0.path == "/api/coordination/mine" }.count, 1)
    }

    func testAnOlderReadIsIgnored() async throws {
        let model = make()
        var held: CheckedContinuation<Void, Never>?
        let waiting = expectation(description: "the first read is on its way")
        StubServer.answer = { call in
            if held == nil {
                await withCheckedContinuation { held = $0; waiting.fulfill() }
            }
            return try await self.answer(call)
        }
        let first = Task { await model.watch() }
        await fulfillment(of: [waiting], timeout: 5)
        model.show(unreadOnly: true)
        held?.resume()
        await first.value
        XCTAssertNil(model.data)
        await model.watch()
        XCTAssertEqual(StubServer.calls.last { $0.path.hasPrefix("/api/inbox") }?.path, "/api/inbox?unread=true")
    }

    func testMarksOnlyWhatIsShownAsRead() async throws {
        let model = await opened()
        let first = try XCTUnwrap(model.data?.entries.first)
        instead["/inbox/read"] = .some(nil)
        await model.markRead(first)
        XCTAssertEqual(model.notice, "offers.unconfirmed")
        try refuse("/inbox/read", 503, "UNAVAILABLE")
        await model.markRead(first)
        instead = [:]
        await model.markRead(first)
        XCTAssertEqual(model.notice, "inbox.markedRead")
        XCTAssertEqual(model.data?.unread, 1)
        XCTAssertEqual(changes().count, 3)
        XCTAssertEqual(Set(keys()).count, 1)
        XCTAssertEqual(changes().first?.body as NSDictionary?, ["itemId": first.id])
        // It is read already, so there is nothing to send.
        await model.markRead(first)
        XCTAssertEqual(changes().count, 3)

        let second = try XCTUnwrap(model.data?.entries.last)
        try refuse("/inbox/read", "notYourEntry")
        await model.markRead(second)
        XCTAssertEqual(model.notice, "inbox.refusedEntry")
    }

    func testChecksTheServerBeforeCompletingOrCancelling() async throws {
        for (step, text) in [(ConnectionStep.complete, "inbox.completed"), (.cancel, "inbox.cancelled")] {
            connection["status"] = "active"
            let model = await opened(open: connectionId)
            let now = try XCTUnwrap(model.data?.connection(connectionId))
            await model.change(now, step)
            XCTAssertEqual(StubServer.calls.first?.method, "GET")
            XCTAssertEqual(changes().map(\.path), ["/api/coordination/connections"])
            XCTAssertEqual(changes().first?.body as NSDictionary?,
                           ["connectionId": connectionId, "action": step.rawValue])
            XCTAssertEqual(model.notice, text)
            XCTAssertEqual(model.data?.connection(connectionId)?.status, step.status)
            // It has ended, so neither can be sent again.
            await model.change(now, step)
            XCTAssertEqual(changes().count, 1)
        }
    }

    func testSendsNothingWhenWhatIsOnScreenIsOldOrCannotBeChecked() async throws {
        let model = await opened(open: connectionId)
        let old = try XCTUnwrap(model.data?.connection(connectionId))
        connection["status"] = "cancelled"
        await model.change(old, .complete)
        XCTAssertEqual(changes().count, 0)
        XCTAssertEqual(model.notice, "offers.changed")

        connection["status"] = "active"
        let other = await opened(open: connectionId)
        instead["/coordination/mine"] = .some(nil)
        await other.change(old, .cancel)
        XCTAssertEqual(changes().count, 0)
        XCTAssertEqual(other.notice, "member.offline")
        XCTAssertNil(other.data)

        // A status this version does not know allows nothing.
        instead = [:]
        connection["status"] = "disputed"
        let unknown = await opened(open: connectionId)
        await unknown.change(old, .complete)
        XCTAssertEqual(StubServer.calls.count, 0)
    }

    func testALostAnswerRepeatsItsKeyAndARefusalSaysWhy() async throws {
        let model = await opened(open: connectionId)
        let now = try XCTUnwrap(model.data?.connection(connectionId))
        instead["/coordination/connections"] = .some(nil)
        await model.change(now, .complete)
        XCTAssertEqual(model.notice, "offers.unconfirmed")
        await model.change(now, .complete)
        XCTAssertEqual(Set(keys()).count, 1)
        XCTAssertEqual(keys().count, 2)
        for (name, text) in [("notActive", "inbox.refusedNotActive"), ("connectionExpired", "inbox.refusedExpired"),
                             ("notParticipant", "offers.refusedForbidden"), ("blocked", "offers.refusedBlocked")] {
            StubServer.calls = []
            try refuse("/coordination/connections", name)
            await model.change(now, .complete)
            await model.change(now, .complete)
            XCTAssertEqual(model.notice, text, name)
            // The server settled the first try, so the second is new.
            XCTAssertEqual(Set(keys()).count, 2, name)
        }
    }
}
