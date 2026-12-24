import XCTest
@testable import PatchworkCore

private let connectionId = "00000000-0000-4000-8000-000000000002"
private let none = #"{"feedback":[]}"#

/// Every answer here is one the server's own test produced, or a small change to it.
@MainActor
final class OutcomesTests: XCTestCase {
    private var mine = none
    /// What a send answers. Nil is a connection that drops.
    private var sent: (Int, String)?
    /// What the server lists after a send whose answer is lost.
    private var landed: String?
    /// What every read answers instead.
    private var readFailure: (Int, String)?
    private var refusedSessions = 0

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { try await self.answer($0) }
    }

    private func answer(_ call: StubServer.Call) async throws -> (Int, String) {
        if call.method == "GET" { return readFailure ?? (200, mine) }
        if let landed { mine = landed }
        guard let sent else { throw URLError(.networkConnectionLost) }
        return sent
    }

    private func make(connection: String = connectionId) -> OutcomeModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: { self.refusedSessions += 1 })
        return OutcomeModel(api: OutcomesAPI(api: api), connection: connection)
    }

    /// A model that has read, with the form filled in.
    private func filled() async -> OutcomeModel {
        let model = make()
        await model.load()
        model.draft = OutcomeDraft(outcome: "partially-successful", rating: 3,
                                   comment: "  Half of the fictional groceries arrived. ", unsafe: true)
        return model
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        let all = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(try StubServer.fixture("outcome-refusals").utf8)) as? [String: [String: Any]])
        let one = try XCTUnwrap(all[name])
        return (try XCTUnwrap(one["status"] as? Int),
                #"{"error":{"code":"\#(try XCTUnwrap(one["code"] as? String))","message":"fictional"}}"#)
    }

    private func sends() -> [StubServer.Call] { StubServer.calls.filter { $0.method == "POST" } }
    private func keys() -> [String?] { sends().map { $0.headers["Idempotency-Key"] } }

    func testShowsOnlyWhatWasRecordedForThisConnection() async throws {
        mine = try StubServer.fixture("outcomes-mine")
        let model = make()
        await model.load()
        guard case .recorded(let feedback) = model.shown else { return XCTFail("\(model.shown)") }
        XCTAssertEqual(feedback.outcome, "partially-successful")
        XCTAssertEqual(feedback.rating, 3)
        XCTAssertTrue(feedback.unsafe)
        let other = make(connection: "00000000-0000-4000-8000-000000000009")
        await other.load()
        XCTAssertEqual(other.shown, .form)
        XCTAssertEqual(OutcomeModel.name("something-new"), "status.unknown")
    }

    func testSendsNothingUntilTheAnswersAreComplete() async {
        let model = make()
        await model.load()
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.chooseBoth")
        model.draft = OutcomeDraft(outcome: "successful", rating: 5,
                                   comment: String(repeating: "👍", count: OutcomeModel.maxComment / 2 + 1))
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.shorten")
        XCTAssertEqual(sends().count, 0)
    }

    func testRecordsWithTheCommentTrimmedOrNull() async throws {
        let model = await filled()
        sent = (201, try StubServer.fixture("outcome-recorded"))
        mine = try StubServer.fixture("outcomes-mine")
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.recordedSafety")
        XCTAssertEqual(model.draft, OutcomeDraft())
        let body = try XCTUnwrap(sends().first).body
        XCTAssertEqual(body["comment"] as? String, "Half of the fictional groceries arrived.")
        XCTAssertEqual(body["tags"] as? [String], ["safety-concern"])
        XCTAssertEqual(body["connectionId"] as? String, connectionId)

        mine = none
        let empty = make()
        await empty.load()
        empty.draft = OutcomeDraft(outcome: "successful", rating: 5, comment: "   ")
        sent = nil
        await empty.send()
        XCTAssertTrue(try XCTUnwrap(sends().last).body["comment"] is NSNull)
        XCTAssertEqual(sends().last?.body["tags"] as? [String], [])
    }

    func testALostAnswerKeepsTheWordsAndRepeatsTheKeyUntilTheyChange() async {
        let model = await filled()
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.unconfirmed")
        XCTAssertEqual(model.shown, .form)
        XCTAssertEqual(model.draft.rating, 3)
        await model.send()
        model.draft.rating = 2
        await model.send()
        XCTAssertEqual(keys()[0], keys()[1])
        XCTAssertNotEqual(keys()[1], keys()[2])
    }

    func testALostAnswerIsConfirmedByWhatTheServerLists() async throws {
        let model = await filled()
        landed = try StubServer.fixture("outcomes-mine")
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.recordedSafety")
        XCTAssertEqual(model.draft, OutcomeDraft())
    }

    func testEachRefusalSaysWhyReadsAgainAndKeepsTheWords() async throws {
        let said = ["notCompleted": "outcomes.refusedNotCompleted", "alreadyRecorded": "outcomes.refusedAlready",
                    "invalid": "outcomes.refusedInvalid", "notParticipant": "offers.refusedForbidden",
                    "missing": "inbox.gone"]
        for (name, words) in said {
            let model = await filled()
            sent = try refusal(name)
            StubServer.calls = []
            let changed = await model.send()
            XCTAssertTrue(changed, name)
            XCTAssertEqual(model.notice, words, name)
            XCTAssertEqual(model.draft.rating, 3, name)
            XCTAssertEqual(StubServer.calls.map(\.method), ["POST", "GET"], name)
            await model.send()
            XCTAssertNotEqual(keys()[0], keys()[1], name)
        }
    }

    func testAnAnswerAboutAnotherConnectionIsNotBelieved() async throws {
        let model = await filled()
        sent = (201, try StubServer.fixture("outcome-recorded")
            .replacingOccurrences(of: connectionId, with: "00000000-0000-4000-8000-000000000009"))
        await model.send()
        XCTAssertEqual(model.notice, "outcomes.unconfirmed")
        XCTAssertEqual(model.shown, .form)
    }

    func testAReadThatFailsHidesWhatWasShownAndARefusedSessionIsReported() async throws {
        mine = try StubServer.fixture("outcomes-mine")
        let model = make()
        await model.load()
        readFailure = (401, #"{"error":{"code":"UNAUTHORIZED","message":"fictional"}}"#)
        await model.load()
        XCTAssertEqual(model.shown, .failed("member.failed"))
        XCTAssertEqual(refusedSessions, 1)
    }
}
