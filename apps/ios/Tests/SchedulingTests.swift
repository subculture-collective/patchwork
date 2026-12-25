import XCTest
@testable import PatchworkCore

private let owner = "did:plc:fictionalowner"
private let helper = "did:plc:fictionalhelper"
private let connectionId = "00000000-0000-4000-8000-000000000002"
private let newYork = TimeZone(identifier: "America/New_York")!
private let madrid = TimeZone(identifier: "Europe/Madrid")!
private let now = PublicTime.date("2026-12-01T12:00:00Z")!

/// A wall-clock time as the pickers hold it.
private func wall(_ text: String) -> Date { PublicTime.date(text + ":00Z")! }

private func draft(_ start: String, _ end: String, startLater: Bool? = nil, endLater: Bool? = nil) -> ScheduleDraft {
    ScheduleDraft(start: PickedTime(wall: wall(start), later: startLater),
                  end: PickedTime(wall: wall(end), later: endLater))
}

/// Every answer here is one the server's own test produced, or a small change to it. The zones are fixed, so
/// that nothing depends on the machine's own.
@MainActor
final class SchedulingTests: XCTestCase {
    /// The window the server lists, or nil for none.
    private var listed: NSMutableDictionary?
    /// What a path answers instead. Nil is a connection that drops.
    private var instead: [String: (Int, String)?] = [:]
    private var refusedSessions = 0

    override func setUp() async throws {
        listed = try row("scheduling-proposed")
        StubServer.calls = []
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) async throws -> (Int, String) {
        let path = String(call.path.dropFirst("/api".count).prefix { $0 != "?" })
        if let other = instead["\(call.method) \(path)"] {
            guard let other else { throw URLError(.notConnectedToInternet) }
            return other
        }
        switch (call.method, path) {
        case ("GET", "/coordination/windows"): return try json(["windows": listed.map { [$0] } ?? []])
        case ("POST", "/coordination/windows"): return (201, try StubServer.fixture("scheduling-proposed"))
        case ("POST", "/coordination/window-decisions"):
            let name = call.body["action"] as? String == "cancel" ? "scheduling-cancelled" : "scheduling-confirmed"
            listed = try row(name)
            return (200, try StubServer.fixture(name))
        default: throw URLError(.badURL)
        }
    }

    // Fixtures come back as dictionaries that can be changed in place.
    private func fixture(_ name: String) throws -> NSMutableDictionary {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data, options: .mutableContainers) as? NSMutableDictionary)
    }

    private func row(_ name: String) throws -> NSMutableDictionary {
        try XCTUnwrap(fixture(name)["window"] as? NSMutableDictionary)
    }

    private func json(_ object: Any, _ status: Int = 200) throws -> (Int, String) {
        (status, String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self))
    }

    private func refuse(_ request: String, _ status: Int, _ code: String) throws {
        instead[request] = try json(["error": ["code": code, "message": "fictional"]], status)
    }

    private func changes() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }
    private func keys() -> [String?] { changes().map { $0.headers["Idempotency-Key"] } }

    private func make(_ did: String = owner) -> SchedulingModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { self.refusedSessions += 1 })
        return SchedulingModel(api: SchedulingAPI(api: api, did: did, connection: connectionId))
    }

    private func opened(_ did: String = owner) async -> SchedulingModel {
        let model = make(did)
        await model.load()
        StubServer.calls = []
        return model
    }

    func testAClockChangeSkipsOrRepeatsATime() {
        XCTAssertEqual(ScheduleTime.instants(wall("2030-03-10T02:30"), in: newYork), [])
        XCTAssertEqual(ScheduleTime.instants(wall("2030-11-03T01:30"), in: newYork),
                       [PublicTime.date("2030-11-03T05:30:00Z")!, PublicTime.date("2030-11-03T06:30:00Z")!])
        XCTAssertEqual(ScheduleTime.instants(wall("2030-03-31T02:30"), in: madrid), [])
        XCTAssertEqual(ScheduleTime.instants(wall("2030-10-27T02:30"), in: madrid).count, 2)
        // The same clock time is an ordinary one where the clocks do not change that night.
        XCTAssertEqual(ScheduleTime.instants(wall("2030-03-10T02:30"), in: madrid),
                       [PublicTime.date("2030-03-10T01:30:00Z")!])
    }

    func testEachTimeIsSentWithItsOwnOffset() throws {
        // Spring forward: 01:30 to 03:30 on the clock is one hour.
        let across = try draft("2030-03-10T01:30", "2030-03-10T03:30").times(in: newYork, now: now)
        XCTAssertEqual(across.start, "2030-03-10T01:30:00-05:00")
        XCTAssertEqual(across.end, "2030-03-10T03:30:00-04:00")
        let twice = try draft("2030-11-03T01:30", "2030-11-03T01:30", startLater: false, endLater: true)
            .times(in: newYork, now: now)
        XCTAssertEqual(twice.start, "2030-11-03T01:30:00-04:00")
        XCTAssertEqual(twice.end, "2030-11-03T01:30:00-05:00")
        XCTAssertEqual(ScheduleTime.wire(PublicTime.date("2030-05-01T08:00:00Z")!,
                                         in: TimeZone(identifier: "Asia/Kolkata")!), "2030-05-01T13:30:00+05:30")

        func problem(_ draft: ScheduleDraft) -> ScheduleProblem? {
            do { _ = try draft.times(in: newYork, now: now) } catch { return error as? ScheduleProblem }
            return nil
        }
        XCTAssertEqual(problem(ScheduleDraft()), .missing)
        XCTAssertEqual(problem(draft("2030-03-10T02:30", "2030-03-10T04:00")), .skipped)
        XCTAssertEqual(problem(draft("2030-11-03T01:30", "2030-11-03T03:00")), .repeated)
        // The later one first would end before it starts.
        XCTAssertEqual(problem(draft("2030-11-03T01:30", "2030-11-03T01:30", startLater: true, endLater: false)), .order)
        XCTAssertEqual(problem(draft("2020-05-01T10:00", "2020-05-01T11:00")), .past)
        XCTAssertEqual(problem(draft("2030-05-01T10:00", "2030-05-09T10:00")), .tooLong)

        // A bare offset is not a name the server knows.
        XCTAssertEqual(ScheduleTime.zoneName(TimeZone(secondsFromGMT: 7200)!), "UTC")
        XCTAssertEqual(ScheduleTime.zoneName(madrid), "Europe/Madrid")
    }

    func testTheZoneAndLanguageChangeOnlyHowAWindowLooks() async throws {
        let model = await opened()
        let window = try XCTUnwrap(model.read?.window)
        XCTAssertEqual(window.status, "proposed")
        XCTAssertEqual(window.proposerDid, helper)
        XCTAssertEqual(window.timezone, "America/New_York")
        XCTAssertEqual(window.start, PublicTime.date("2099-11-01T05:30:00Z"))
        let english = Locale(identifier: "en_US"), spanish = Locale(identifier: "es_ES")
        // New York repeats 01:30 that night, so only the offset tells the two apart.
        XCTAssertTrue(ScheduleTime.text(window.start, in: newYork, locale: english).contains("1:30"))
        XCTAssertTrue(ScheduleTime.text(window.start, in: newYork, locale: english).hasSuffix("(UTC-04:00)"))
        XCTAssertTrue(ScheduleTime.text(window.end, in: newYork, locale: english).hasSuffix("(UTC-05:00)"))
        XCTAssertTrue(ScheduleTime.text(window.start, in: madrid, locale: english).contains("6:30"))
        XCTAssertTrue(ScheduleTime.text(window.start, in: madrid, locale: spanish).hasSuffix("(UTC+01:00)"))
    }

    func testAProposalCarriesItsZoneAndKeepsItWhenThePhoneMoves() async throws {
        listed = nil
        let model = await opened()
        XCTAssertEqual(model.read, SchedulingModel.Read(window: nil))
        model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
        model.edit(model.draft, phone: madrid)
        XCTAssertEqual(model.draft.zone, "America/New_York")
        await model.propose(phone: madrid, now: now)
        let body = try XCTUnwrap(changes().first?.body)
        XCTAssertEqual(body as NSDictionary, [
            "connectionId": connectionId, "startAt": "2030-05-01T10:00:00-04:00",
            "endAt": "2030-05-01T11:00:00-04:00", "timezone": "America/New_York",
        ] as NSDictionary)
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.sent", done: true))
        XCTAssertEqual(model.draft, ScheduleDraft())

        // Cleared times are chosen anew, in the phone's zone.
        model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
        model.edit(ScheduleDraft(), phone: newYork)
        model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: madrid)
        XCTAssertEqual(model.draft.zone, "Europe/Madrid")
    }

    func testAWindowThatClosedLetsTheOneTheServerNamesProposeAgain() async throws {
        for status in ["declined", "cancelled", "expired"] {
            for mine in [false, true] {
                listed = try row("scheduling-cancelled")
                listed?["status"] = status
                listed?["canPropose"] = mine
                let model = await opened()
                model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
                await model.propose(phone: newYork, now: now)
                XCTAssertEqual(changes().map { $0.body["expectedVersion"] as? Int }, mine ? [3] : [], status)
            }
        }
    }

    func testATimeThatCannotBeSentIsSaidAndSendsNothing() async {
        listed = nil
        let model = await opened()
        model.edit(draft("2030-03-10T02:30", "2030-03-10T04:00"), phone: newYork)
        await model.propose(phone: newYork, now: now)
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.skipped", fromForm: true))
        model.edit(draft("2030-11-03T01:30", "2030-11-03T03:00"), phone: newYork)
        await model.propose(phone: newYork, now: now)
        XCTAssertEqual(model.notice?.key, "scheduling.repeated")
        XCTAssertEqual(changes().count, 0)
    }

    func testAConflictIsSaidReadAgainAndGetsANewKey() async throws {
        let model = await opened()
        let refusals = try fixture("scheduling-refusals")
        let conflict = try XCTUnwrap(refusals["conflict"] as? NSDictionary)
        try refuse("POST /coordination/window-decisions", XCTUnwrap(conflict["status"] as? Int),
                   XCTUnwrap(conflict["code"] as? String))
        await model.decide(.accept, version: 1)
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.refusedConflict"))
        XCTAssertEqual(StubServer.calls.map(\.method), ["POST", "GET"])
        await model.decide(.accept, version: 1)
        XCTAssertNotEqual(keys()[0], keys()[1])
        instead = [:]
        StubServer.calls = []
        await model.decide(.accept, version: 1)
        XCTAssertEqual(try XCTUnwrap(changes().first?.body) as NSDictionary,
                       ["connectionId": connectionId, "action": "accept", "expectedVersion": 1] as NSDictionary)
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.accepted", done: true))
        XCTAssertEqual(model.read?.window?.status, "confirmed")
        // Pressed for the window that was there before: nothing is sent.
        StubServer.calls = []
        await model.decide(.accept, version: 1)
        await model.decide(.decline, version: 2)
        XCTAssertEqual(StubServer.calls.count, 0)
        await model.decide(.cancel, version: 2)
        XCTAssertEqual(model.notice?.key, "scheduling.cancelled")
    }

    func testEveryRefusalHasItsOwnWords() throws {
        let refusals = try fixture("scheduling-refusals")
        let expected = [
            "notRecipient": "offers.refusedForbidden", "notYourTurn": "offers.refusedForbidden",
            "notParticipant": "inbox.gone", "stale": "offers.changed", "notConfirmed": "offers.changed",
            "notPending": "offers.changed", "notProposable": "offers.changed",
            "offsetMismatch": "scheduling.refusedOffset", "unknownZone": "scheduling.refusedZone",
            "past": "scheduling.refusedInterval", "conflict": "scheduling.refusedConflict",
            "expired": "scheduling.refusedExpired", "blocked": "offers.refusedBlocked",
            "otherDeactivated": "offers.refusedDeactivated", "underReview": "offers.refusedModeration",
            "notActive": "inbox.refusedNotActive",
        ]
        XCTAssertEqual(Set(expected.keys), Set(refusals.allKeys as? [String] ?? []))
        for (name, key) in expected {
            let code = try XCTUnwrap((refusals[name] as? NSDictionary)?["code"] as? String)
            XCTAssertEqual(SchedulingModel.refusal(code), key, name)
        }
    }

    func testALostAnswerRepeatsItsKeyAndNeverCountsAsDone() async throws {
        let model = await opened()
        instead["POST /coordination/window-decisions"] = .some(nil)
        await model.decide(.accept, version: 1)
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "offers.unconfirmed"))
        XCTAssertEqual(model.read?.window?.status, "proposed")
        // This time it went through, though the answer got lost again.
        listed = try row("scheduling-confirmed")
        await model.decide(.accept, version: 1)
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.accepted", done: true))
    }

    func testAProposalThatArrivedIsRecognisedOnALaterRead() async throws {
        listed = nil
        let model = await opened()
        model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
        instead["POST /coordination/windows"] = .some(nil)
        await model.propose(phone: newYork, now: now)
        await model.propose(phone: newYork, now: now)
        XCTAssertEqual(keys()[0], keys()[1])
        // Other times are another change.
        model.edit(draft("2030-05-01T10:00", "2030-05-01T12:00"), phone: newYork)
        instead["GET /coordination/windows"] = .some(nil)
        await model.propose(phone: newYork, now: now)
        XCTAssertNotEqual(keys()[1], keys()[2])
        XCTAssertNil(model.read)
        XCTAssertEqual(model.loadFailure, "member.offline")
        XCTAssertEqual(model.notice?.key, "offers.unconfirmed")

        instead = [:]
        let arrived = try row("scheduling-proposed")
        arrived["proposerDid"] = owner
        arrived["recipientDid"] = helper
        arrived["startAt"] = "2030-05-01T14:00:00.000Z"
        arrived["endAt"] = "2030-05-01T16:00:00.000Z"
        listed = arrived
        await model.load()
        XCTAssertEqual(model.notice, SchedulingModel.Notice(key: "scheduling.sent", done: true))
        XCTAssertEqual(model.draft, ScheduleDraft())
    }

    func testAListThatFailsOrASessionThatEndsLeavesNothingShown() async throws {
        let model = await opened()
        try refuse("GET /coordination/windows", 500, "INTERNAL_ERROR")
        await model.load()
        XCTAssertNil(model.read)
        XCTAssertEqual(model.loadFailure, "member.failed")
        // Nothing can be sent against what is no longer shown.
        model.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
        await model.propose(phone: newYork, now: now)
        await model.decide(.accept, version: 1)
        XCTAssertEqual(changes().count, 0)
        try refuse("GET /coordination/windows", 401, "AUTHENTICATION_REQUIRED")
        await model.load()
        XCTAssertNil(model.read)
        XCTAssertEqual(refusedSessions, 1)
    }

    func testSomeoneElsesWindowAndUnknownStatusesAreNotActedOn() async throws {
        let stranger = await opened("did:plc:fictionalstranger")
        XCTAssertNil(stranger.read)
        XCTAssertEqual(stranger.loadFailure, "member.failed")
        listed?["status"] = "paused"
        let model = await opened()
        XCTAssertEqual(model.read?.window?.status, "paused")
        XCTAssertFalse(TimeWindow.mayPropose(model.read?.window))
        await model.decide(.accept, version: 1)
        await model.decide(.cancel, version: 1)
        XCTAssertEqual(changes().count, 0)
        // Only the recipient answers a waiting proposal, and only whom the server names replaces it.
        listed?["status"] = "proposed"
        listed?["canPropose"] = false
        let proposer = await opened(helper)
        await proposer.decide(.accept, version: 1)
        proposer.edit(draft("2030-05-01T10:00", "2030-05-01T11:00"), phone: newYork)
        await proposer.propose(phone: newYork, now: now)
        XCTAssertEqual(changes().count, 0)
    }
}
