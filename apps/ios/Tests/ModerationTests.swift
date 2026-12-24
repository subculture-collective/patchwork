import XCTest
@testable import PatchworkCore

/// The moderators' queue, their decisions and the pause, against the server's shared fixtures.
@MainActor
final class ModerationTests: XCTestCase {
    private final class Lock: DeviceLock {
        var secure = true
        var unlocks = true
        var asked = 0
        /// Runs while the phone's prompt is open.
        var during: () -> Void = {}

        func unlock(reason: String) async -> Bool {
            asked += 1
            during()
            return unlocks
        }
        func cancel() {}
    }

    private let lock = Lock()
    private var time = ContinuousClock.now
    private var denials = 0
    /// What the server answers to each path. A path without an answer is offline.
    private var routes: [String: (StubServer.Call) throws -> (Int, String)] = [:]

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { [unowned self] call in
            guard let route = routes[call.path.replacingOccurrences(of: "/api", with: "")] else {
                throw URLError(.networkConnectionLost)
            }
            return try route(call)
        }
        let queue = try StubServer.fixture("moderation-queue")
        routes["/moderation/queue"] = { _ in (200, queue) }
        let item = try json(["item": fixtureCase()])
        routes["/moderation/state"] = { _ in (200, item) }
        routes["/moderation/audit"] = { _ in (200, #"{"total":0,"results":[]}"#) }
    }

    private func json(_ object: Any) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func object(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    /// The first case of the shared queue, changed by `changes`.
    private func fixtureCase(_ changes: [String: Any] = [:]) throws -> [String: Any] {
        let results = try XCTUnwrap(object("moderation-queue")["results"] as? [[String: Any]])
        return results[0].merging(changes) { $1 }
    }

    private func decoded(_ changes: [String: Any] = [:]) throws -> ModerationCase {
        try JSONDecoder().decode(ModerationCase.self, from: Data(json(fixtureCase(changes)).utf8))
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"error":{"code":"\#(code)","message":"private canary"}}"#)
    }

    private var api: ModerationAPI {
        ModerationAPI(api: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
    }

    private func gate() -> UnlockGate { UnlockGate(lock: lock, now: { self.time }) }

    /// An open case that was read and has a reason.
    private func openCase() async throws -> CaseModel {
        let model = CaseModel(try decoded(), api: api, gate: gate()) { self.denials += 1 }
        await model.read()
        model.edit("  Fictional reason  ")
        StubServer.calls = []
        return model
    }

    private var decisions: [StubServer.Call] { StubServer.calls.filter { $0.path == "/api/moderation/policy/apply" } }

    /// The server has recorded someone's decision with `key`.
    private func recorded(key: String, id: String = "action:new") throws {
        let decided = try StubServer.fixture("moderation-decided")
        routes["/moderation/state"] = { _ in (200, decided) }
        var audit = try object("moderation-audit")
        var entry = try XCTUnwrap((audit["results"] as? [[String: Any]])?.first)
        (entry["idempotencyKey"], entry["actionId"]) = (key, id)
        audit["results"] = [entry]
        let trail = try json(audit)
        routes["/moderation/audit"] = { _ in (200, trail) }
    }

    // MARK: Rules

    func testActionsLeadWhereTheServerSaysTheyDo() throws {
        struct Table: Decodable {
            struct Row: Decodable { let state: [String]; let needsTriage: Bool; let next: [[String]?] }
            let actions: [CaseAction]
            let cases: [Row]
        }
        func state(_ parts: [String]) throws -> CaseState {
            let body = ["queueStatus": parts[0], "visibility": parts[1], "appealState": parts[2]]
            return try JSONDecoder().decode(CaseState.self, from: JSONEncoder().encode(body))
        }
        let table = try JSONDecoder().decode(Table.self, from: Data(StubServer.fixture("moderation-transitions").utf8))
        XCTAssertEqual(table.actions, CaseAction.choices)
        XCTAssertFalse(table.cases.isEmpty)
        for row in table.cases {
            for (action, next) in zip(table.actions, row.next) {
                var expected = try next.map(state)
                // An appeal that finds the decision wrong takes its mark away.
                if action == .rejectAppeal { expected?.mark = .visible }
                XCTAssertEqual(try state(row.state).after(action, newEvidence: row.needsTriage), expected,
                               "\(row.state) \(action)")
            }
        }
        let unknown = try state(["queued", "brand-new", "none"])
        XCTAssertTrue(CaseAction.allCases.allSatisfy { unknown.after($0, newEvidence: true) == nil })
    }

    func testOffersOnlyWhatChangesSomething() throws {
        XCTAssertEqual(try decoded().offered, [.suspend, .delist, .openAppeal])
        XCTAssertEqual(try decoded(["visibility": "delisted", "appealState": "under-review"]).offered,
                       [.suspend, .restore, .upholdAppeal, .rejectAppeal])
        XCTAssertEqual(try decoded(["queueStatus": "resolved", "visibility": "suspended", "needsTriage": true]).offered,
                       [.reopen, .delist, .restore, .openAppeal])
        XCTAssertEqual(try decoded(["visibility": "brand-new"]).offered, [])
    }

    func testAMarkIsSaidToHideOnlyWhatItHides() throws {
        for collection in ["aid.post", "directory.resource", "volunteer.profile"] {
            let item = try decoded(["subjectUri": "at://did:example:a/app.patchwork.\(collection)/one"])
            XCTAssertEqual(item.effect(of: .delist), "moderation.delistEffect")
            XCTAssertEqual(item.effect(of: .suspend), "moderation.suspendEffect")
        }
        for uri in ["did:example:a", "at://did:example:a/app.patchwork.group/one", "conversation:fictional"] {
            XCTAssertEqual(try decoded(["subjectUri": uri]).effect(of: .suspend), "moderation.markOnlyEffect")
        }
    }

    func testReadsWhatIsLeftOfAnOldCaseAndPrintsNothing() throws {
        let old = try decoded(["queueStatus": "resolved", "visibility": "delisted", "latestReason": "", "reasonCodes": [String](),
                               "reportCount": 0, "safePreview": [String: String](), "priority": NSNull()])
        XCTAssertEqual(old.reasons, [])
        XCTAssertNil(old.label)
        XCTAssertEqual(old.priority, .normal)
        XCTAssertTrue(old.offered.contains(.restore))
        // New evidence is the latest report, not what was found before.
        XCTAssertEqual(try decoded(["needsTriage": true]).reasons, ["user-report:fraud"])
        XCTAssertEqual(try decoded().reasons, ["contact-details"])
        var dumped = ""
        dump(try decoded(), to: &dumped)
        XCTAssertFalse("\(try decoded())\(dumped)".contains("fictional"))
    }

    // MARK: The queue

    func testTheQueueFiltersAndClearsWhenTheRoleIsGone() async throws {
        let model = ModerationModel(api: api, gate: gate())
        await model.load()
        XCTAssertEqual(model.found.count, 3)
        model.filters.status = .queued
        XCTAssertEqual(model.found.count, 3, "New evidence on a closed case waits too")
        model.filters.appeal = .underReview
        XCTAssertEqual(model.found.map(\.kind), [.resource])
        model.filters = CaseFilters(status: .resolved)
        XCTAssertEqual(model.found.map(\.state.mark), [.suspended])
        model.filters = CaseFilters(kind: .conversation)
        XCTAssertEqual(model.found, [])

        routes["/moderation/queue"] = nil
        await model.load()
        XCTAssertEqual(model.failure?.reviewWords, "member.offline")
        XCTAssertEqual(model.queue?.count, 3)

        model.page = .pause
        let refused = refusal(403, "FORBIDDEN")
        routes["/moderation/queue"] = { _ in refused }
        await model.load()
        XCTAssertTrue(model.denied)
        XCTAssertNil(model.queue)
        XCTAssertNil(model.page)
    }

    // MARK: Decisions

    func testADecisionIsConfirmedUnlockedAndRecorded() async throws {
        let model = try await openCase()
        model.edit(" \n")
        model.ask(.delist)
        XCTAssertNil(model.asking, "A decision needs a reason")
        model.edit("  Fictional reason  ")
        model.ask(.restore)
        XCTAssertNil(model.asking, "Nothing to restore")
        model.ask(.delist)
        XCTAssertEqual(model.asking, .delist)
        XCTAssertTrue(decisions.isEmpty)

        routes["/moderation/policy/apply"] = { [unowned self] call in
            try recorded(key: call.headers["Idempotency-Key"] ?? "")
            return (200, try StubServer.fixture("moderation-decided"))
        }
        await model.confirm(unlock: "why")
        XCTAssertEqual(lock.asked, 1)
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertNil(model.asking)
        XCTAssertEqual(model.item?.state.mark, .delisted)
        XCTAssertEqual(model.audit?.count, 1)
        XCTAssertEqual(model.reason, "")
        let body = try XCTUnwrap(decisions.first?.body as? [String: String])
        XCTAssertEqual(Set(body.keys), ["subjectUri", "action", "reason", "occurredAt", "expectedUpdatedAt"])
        XCTAssertEqual(body["action"], "delist")
        XCTAssertEqual(body["reason"], "Fictional reason")
        XCTAssertEqual(body["expectedUpdatedAt"], "2026-12-24T08:00:00.000Z")
    }

    func testEachReadingAsksTheServerAnew() async throws {
        let model = try await openCase()
        await model.read()
        await model.read()
        let keys = StubServer.calls.map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 4)
        XCTAssertEqual(Set(keys).count, 4)
    }

    func testAnotherPersonsDecisionIsShownAndNotOverwritten() async throws {
        let model = try await openCase()
        let refused = refusal(409, ModerationAPI.caseChanged)
        routes["/moderation/policy/apply"] = { [unowned self] _ in
            try recorded(key: "theirs")
            return refused
        }
        model.ask(.suspend)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .decidedByOther)
        XCTAssertEqual(model.other?.key, "theirs")
        XCTAssertEqual(model.item?.state.mark, .delisted)
        XCTAssertEqual(decisions.count, 1)
        XCTAssertNil(model.unanswered)
        XCTAssertEqual(model.written, "Fictional reason")
    }

    func testANewReportIsNotCalledADecision() async throws {
        let model = try await openCase()
        let refused = refusal(409, ModerationAPI.caseChanged)
        let newer = try json(["item": fixtureCase(["updatedAt": "2026-12-24T10:00:00.000Z", "reportCount": 2])])
        routes["/moderation/policy/apply"] = { [unowned self] _ in
            routes["/moderation/state"] = { _ in (200, newer) }
            return refused
        }
        model.ask(.suspend)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .newReport)
        XCTAssertNil(model.other)
        XCTAssertEqual(model.item?.reports, 2)
    }

    func testALostAnswerIsNeverCalledRecordedUntilTheServerSaysSo() async throws {
        let model = try await openCase()
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertNil(model.notice)
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        XCTAssertFalse(model.canDecide)
        model.edit("Other words")
        XCTAssertEqual(model.written, "Fictional reason")

        // The case is as it was, so the first try may still arrive.
        await model.read()
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        XCTAssertNil(model.notice)

        await model.sendAgain(unlock: "why")
        let sent = decisions
        XCTAssertEqual(sent.count, 2)
        XCTAssertEqual(sent[0].headers["Idempotency-Key"], sent[1].headers["Idempotency-Key"])
        XCTAssertEqual(sent[0].body as NSDictionary, sent[1].body as NSDictionary)

        try recorded(key: XCTUnwrap(sent[0].headers["Idempotency-Key"]))
        await model.read()
        XCTAssertEqual(model.notice, .recorded)
        XCTAssertNil(model.waiting)
        XCTAssertNil(model.other)
    }

    func testARefusedSecondTryStillFindsTheFirst() async throws {
        let model = try await openCase()
        model.ask(.delist)
        await model.confirm(unlock: "why")
        let refused = refusal(409, ModerationAPI.caseChanged)
        routes["/moderation/policy/apply"] = { _ in refused }
        let state = routes["/moderation/state"]
        routes["/moderation/state"] = nil
        await model.sendAgain(unlock: "why")
        XCTAssertNil(model.notice, "Nothing is known while the case cannot be read")
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        XCTAssertNotNil(model.failure)

        routes["/moderation/state"] = state
        try recorded(key: XCTUnwrap(decisions.first?.headers["Idempotency-Key"]))
        await model.sendAgain(unlock: "why")
        XCTAssertEqual(model.notice, .recorded)
    }

    func testAStoredServerErrorIsReadAndNotRepeated() async throws {
        let model = try await openCase()
        let failed = refusal(500, "REQUEST_FAILED")
        routes["/moderation/policy/apply"] = { _ in failed }
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.waiting, "moderation.unansweredLook")
        await model.sendAgain(unlock: "why")
        XCTAssertEqual(decisions.count, 1)
        await model.read()
        XCTAssertEqual(model.notice, .notRecorded)
        XCTAssertTrue(model.canDecide)
    }

    func testACaseThatIsGoneAndAClearRefusal() async throws {
        let model = try await openCase()
        let gone = refusal(404, ModerationAPI.caseMissing), busy = refusal(429, "RATE_LIMITED")
        routes["/moderation/policy/apply"] = { _ in busy }
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .refused)
        XCTAssertEqual(model.refusal?.reviewWords, "safety.tooMany")
        XCTAssertTrue(model.canDecide)

        routes["/moderation/policy/apply"] = { _ in gone }
        routes["/moderation/state"] = { _ in gone }
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.refusal?.reviewWords, "moderation.caseGone")
        XCTAssertNil(model.item)
        XCTAssertFalse(model.canDecide)
    }

    func testALostRoleClosesTheScreen() async throws {
        let model = try await openCase()
        let refused = refusal(403, "FORBIDDEN")
        routes["/moderation/policy/apply"] = { _ in refused }
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(denials, 1)
        XCTAssertNil(model.notice)
    }

    // MARK: The unlock

    func testTheUnlockLastsFiveMinutes() async {
        let gate = gate()
        var answers = [await gate.pass(reason: "why")]
        time = time.advanced(by: .seconds(300))
        answers.append(await gate.pass(reason: "why"))
        XCTAssertEqual(lock.asked, 1)
        time = time.advanced(by: .seconds(1))
        answers.append(await gate.pass(reason: "why"))
        XCTAssertEqual(lock.asked, 2)
        XCTAssertEqual(answers, [.passed, .passed, .passed])
        // Whoever takes the passcode away takes the unlock away too.
        lock.secure = false
        let without = await gate.pass(reason: "why")
        XCTAssertEqual(without, .noPasscode)
    }

    func testNothingIsSentWithoutTheUnlock() async throws {
        let model = try await openCase()
        lock.unlocks = false
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .notUnlocked)
        lock.secure = false
        model.ask(.delist)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .noPasscode)

        // A question that was closed under the prompt is not answered by it.
        (lock.secure, lock.unlocks) = (true, true)
        model.ask(.delist)
        lock.during = { model.cancel() }
        await model.confirm(unlock: "why")
        XCTAssertNil(model.asking)
        XCTAssertNil(model.notice)
        XCTAssertNil(model.work)
        XCTAssertEqual(decisions.count, 0)
    }

    // MARK: The pause

    private func openPause(_ status: String = "service-status-running") async throws -> PauseModel {
        let body = try StubServer.fixture(status)
        routes["/maintenance"] = { _ in (200, body) }
        let model = PauseModel(api: api, gate: gate()) { self.denials += 1 }
        await model.read()
        StubServer.calls = []
        return model
    }

    func testAPauseSendsWhatWasChosenAndShowsWhatTheServerSaysAfterwards() async throws {
        let model = try await openPause()
        XCTAssertEqual(model.words, "moderation.pauseRunning")
        let request = try object("moderation-pause-request")
        let message = try XCTUnwrap(request["publicMessage"] as? String)
        model.ask(.pause, message: message)
        XCTAssertNil(model.asking, "A pause needs a reason")
        model.choose(.backup, true)
        model.choose(.integrity, true)
        model.choose(.abuse, true)
        model.choose(.abuse, false)
        XCTAssertFalse(model.canPause(" "))
        XCTAssertFalse(model.canPause(String(repeating: "a", count: 301)))
        model.ask(.resume)
        XCTAssertNil(model.asking, "Nothing to resume")
        model.ask(.pause, message: message)
        XCTAssertTrue(StubServer.calls.isEmpty)

        let paused = try StubServer.fixture("service-status-paused")
        routes["/maintenance/declare"] = { [unowned self] _ in
            routes["/maintenance"] = { _ in (200, paused) }
            return (200, paused)
        }
        await model.confirm(unlock: "why")
        XCTAssertEqual(lock.asked, 1)
        XCTAssertEqual(StubServer.calls.map(\.path), ["/api/maintenance/declare", "/api/maintenance"])
        XCTAssertEqual(StubServer.calls[0].body as NSDictionary, request as NSDictionary)
        XCTAssertEqual(model.notice, .sent)
        XCTAssertEqual(model.words, "moderation.pauseActive")

        // A lost answer says nothing. The reading after it does.
        model.ask(.resume)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .unclear)
        XCTAssertEqual(model.words, "moderation.pauseActive")
        // Without that reading the app does not claim to know.
        routes["/maintenance"] = nil
        model.ask(.resume)
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.words, "moderation.pauseUnread")
    }

    func testAnOldSignInKeepsTheSessionAndTheServersOwnPauseStays() async throws {
        var checks = 0
        let member = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { checks += 1 })
        let old = refusal(401, ModerationAPI.signInTooOld)
        let running = try StubServer.fixture("service-status-running")
        routes["/maintenance"] = { _ in (200, running) }
        routes["/maintenance/declare"] = { _ in old }
        let model = PauseModel(api: ModerationAPI(api: member), gate: gate()) { self.denials += 1 }
        await model.read()
        model.choose(.privacy, true)
        model.ask(.pause, message: "Fictional")
        await model.confirm(unlock: "why")
        XCTAssertEqual(model.notice, .signInTooOld)
        XCTAssertEqual(checks, 0)

        let override = try await openPause("maintenance-override")
        XCTAssertEqual(override.service?.environmentOverride, true)
        override.ask(.resume)
        XCTAssertNil(override.asking)
        XCTAssertEqual(denials, 0)
    }

    func testTheServiceIsCheckedAgainWhenAskedDuringACheck() async throws {
        let running = try StubServer.fixture("service-status-running"), paused = try StubServer.fixture("service-status-paused")
        let monitor = ServiceMonitor(http: StubServer.http())
        var asked = 0
        StubServer.answer = { _ in
            asked += 1
            // The pause starts while the first answer is on its way.
            if asked == 1 { await monitor.check() }
            return (200, asked == 1 ? running : paused)
        }
        await monitor.check()
        XCTAssertEqual(asked, 2)
        XCTAssertTrue(monitor.paused)
    }

    func testOnlyModeratorsAndAdminsSeeTheScreens() async throws {
        for (role, moderates) in [("user", false), ("moderator", true), ("admin", true), ("super_admin", true), ("new", false)] {
            let body = try StubServer.fixture("native-auth-current").replacingOccurrences(of: #""user""#, with: "\"\(role)\"")
            routes["/auth/session"] = { _ in (200, body) }
            let identity = try await AuthAPI(http: StubServer.http()).identity(token: "session", refresh: false)
            XCTAssertEqual(identity.moderates, moderates, role)
            XCTAssertEqual(identity.signedInAt, Date(server: "2026-11-16T12:00:00.000Z"))
        }
        XCTAssertFalse(SessionIdentity(did: "did:plc:fixture", handle: nil, expiresAt: .now).moderates)
    }
}
