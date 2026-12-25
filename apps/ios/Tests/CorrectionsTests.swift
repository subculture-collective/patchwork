import XCTest
@testable import PatchworkCore

@MainActor
final class CorrectionsTests: XCTestCase {
    /// The next answers in order. A request without one is lost on the way.
    private var answers: [(Int, String)] = []
    private var token: String? = "session"
    private var refusedSession = 0

    private var submit: [String: Any] = [:]
    private var answer: [String: Any] = [:]
    private var uri = ""
    private var words = CorrectionText()

    override func setUp() async throws {
        StubServer.calls = []
        answers = []
        StubServer.answer = { _ in
            guard !self.answers.isEmpty else { throw URLError(.networkConnectionLost) }
            return self.answers.removeFirst()
        }
        let requests = try json("correction-requests")
        submit = try XCTUnwrap(requests["submit"] as? [String: Any])
        answer = try XCTUnwrap(requests["respond"] as? [String: Any])
        uri = try XCTUnwrap(submit["resourceUri"] as? String)
        words = CorrectionText(explanation: text(submit, "explanation"), source: text(submit, "sourceUrl"))
    }

    private func json(_ name: String) throws -> [String: Any] {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func text(_ row: [String: Any], _ key: String) -> String { row[key] as? String ?? "" }

    private func reply(_ name: String, status: Int = 200) throws { answers.append((status, try StubServer.fixture(name))) }

    private func refuse(_ name: String) throws {
        let refusal = try XCTUnwrap(try json("correction-refusals")[name] as? [String: Any])
        answers.append((try XCTUnwrap(refusal["status"] as? Int), "{\"error\":{\"code\":\"\(text(refusal, "code"))\",\"message\":\"x\"}}"))
    }

    private func member() -> Member {
        Member(did: "did:plc:alice", api: MemberAPI(http: StubServer.http(), token: { self.token },
                                                    refused: { self.refusedSession += 1 }))
    }

    private func model(member: Member? = nil) -> CorrectionsModel {
        CorrectionsModel(api: CorrectionsAPI(http: StubServer.http(), member: member?.api))
    }

    private func sentReceipts() -> [String] { StubServer.calls.compactMap { $0.body["receipt"] as? String } }

    private func assertSameBody(_ expected: [String: Any], _ actual: [String: Any], line: UInt = #line) {
        XCTAssertEqual(actual as NSDictionary, expected as NSDictionary, line: line)
    }

    func testRequestsAndAnswersMatchTheSharedFixtures() async throws {
        let api = CorrectionsAPI(http: StubServer.http())
        try reply("correction-submitted")
        var spaced = words
        spaced.explanation = "  \(words.explanation)\n"
        try await api.submit(receipt: text(submit, "receipt"), resourceURI: uri, category: "hours", text: spaced)
        assertSameBody(submit, StubServer.calls[0].body)

        try reply("correction-status")
        let checked = try await api.status(receipt: text(submit, "receipt"))
        XCTAssertEqual(checked.status, "needs-information")
        XCTAssertEqual(checked.revision, 2)
        XCTAssertEqual(checked.response, "Which hours does it keep on Saturdays?")
        XCTAssertEqual(checked.changes, [])

        try reply("correction-responded")
        try await api.respond(receipt: text(answer, "receipt"), to: checked,
                              text: CorrectionText(explanation: text(answer, "explanation")))
        assertSameBody(answer, StubServer.calls[2].body)
        XCTAssertEqual(StubServer.calls.map(\.path), ["/api/resource-corrections", "/api/resource-corrections/status",
                                                      "/api/resource-corrections/respond"])
        XCTAssertTrue(StubServer.calls.allSatisfy { $0.headers["Authorization"] == nil })
    }

    func testAMemberSendsTheirSessionOnlyWhereItNamesThem() async throws {
        let api = CorrectionsAPI(http: StubServer.http(), member: member().api)
        try reply("correction-submitted")
        try await api.submit(receipt: text(submit, "receipt"), resourceURI: uri, category: "hours", text: words)
        try reply("correction-status")
        let checked = try await api.status(receipt: text(submit, "receipt"))
        try reply("correction-responded")
        try await api.respond(receipt: nil, to: checked, text: words)
        try reply("correction-mine")
        let page = try await api.mine(page: 1)

        XCTAssertEqual(page.items.map(\.status), ["applied", "needs-information"])
        XCTAssertFalse(page.hasNextPage)
        XCTAssertEqual(StubServer.calls.map { $0.headers["Authorization"] },
                       ["Bearer session", nil, "Bearer session", "Bearer session"])
        XCTAssertEqual(StubServer.calls[2].body["id"] as? String, checked.id)
        XCTAssertNil(StubServer.calls[2].body["receipt"])
        XCTAssertEqual(StubServer.calls[3].path, "/api/resource-corrections?page=1")

        // Signed out, there is nothing to list or to answer without a receipt, and nothing is asked.
        let anyone = CorrectionsAPI(http: StubServer.http())
        do {
            _ = try await anyone.mine(page: 1)
            XCTFail("Listed without a session")
        } catch {
            XCTAssertEqual((error as? RequestFailure)?.code, "AUTHENTICATION_REQUIRED")
        }
        XCTAssertEqual(StubServer.calls.count, 4)
    }

    func testProviderChangesAndUnknownStatesAreReadWithoutLookingKnown() async throws {
        var body = try json("correction-status")
        var row = try XCTUnwrap(body["correction"] as? [String: Any])
        row["status"] = "archived"
        row["response"] = NSNull()
        row["provider_answer"] = ["patch": ["openHours": "Sat 10-2", "contact": ["url": "https://example.org"]]]
        body["correction"] = row
        answers = [(200, String(decoding: try JSONSerialization.data(withJSONObject: body), as: UTF8.self)),
                   (200, "{\"correction\":{\"id\":\"only\"}}")]
        let api = CorrectionsAPI(http: StubServer.http())
        let checked = try await api.status(receipt: text(submit, "receipt"))
        XCTAssertEqual(checked.status, "archived")
        XCTAssertEqual(checked.response, "")
        XCTAssertEqual(checked.changes.map { "\($0.field)=\($0.value)" },
                       ["openHours=Sat 10-2", "url=https://example.org", "phone="])
        do {
            _ = try await api.status(receipt: text(submit, "receipt"))
            XCTFail("Read half a report")
        } catch {
            XCTAssertEqual((error as? RequestFailure)?.code, "INVALID_RESPONSE")
        }
    }

    func testASecondTapWhileSendingMakesNoSecondRequest() async throws {
        let model = model()
        model.edit(uri, category: "hours", text: words)
        try reply("correction-submitted")
        async let first: Void = model.submit(uri)
        async let second: Void = model.submit(uri)
        _ = await (first, second)
        await model.submit(uri)
        XCTAssertEqual(StubServer.calls.count, 1)
        XCTAssertTrue(model.report(uri).sent)
        // What was sent cannot be edited.
        model.edit(uri, category: "other", text: words)
        XCTAssertEqual(model.report(uri).category, "hours")
    }

    func testARetryAfterALostAnswerUsesTheSameReceipt() async throws {
        let model = model()
        model.edit(uri, category: "hours", text: words)
        await model.submit(uri)
        XCTAssertTrue(model.report(uri).unanswered)
        XCTAssertEqual(model.report(uri).message, "member.offline")
        let first = try XCTUnwrap(model.report(uri).receipt)
        XCTAssertTrue(Receipt.isValid(first))
        XCTAssertEqual(model.lookup(uri).receipt, first)

        // A refusal of the retry says nothing about the first try, so the receipt stays.
        answers = [(429, "{}")]
        await model.submit(uri)
        XCTAssertEqual(model.report(uri).receipt, first)
        XCTAssertEqual(model.report(uri).message, "corrections.rateLimited")

        try reply("correction-submitted")
        await model.submit(uri)
        XCTAssertTrue(model.report(uri).sent)
        XCTAssertEqual(sentReceipts(), [first, first, first])
        model.forget(uri)
        XCTAssertNil(model.report(uri).receipt)
        XCTAssertEqual(model.lookup(uri).receipt, "")
    }

    func testChangedWordsAfterALostAnswerCannotBecomeASecondReport() async throws {
        let model = model()
        model.edit(uri, category: "hours", text: words)
        await model.submit(uri)
        model.edit(uri, category: "hours", text: CorrectionText(explanation: "It opens on Sundays too."))
        try refuse("conflict")
        await model.submit(uri)
        XCTAssertEqual(Set(sentReceipts()).count, 1)
        XCTAssertTrue(model.report(uri).sent)
        XCTAssertEqual(model.report(uri).message, "corrections.conflict")
    }

    func testAClearRefusalDropsTheReceiptAndTheNextSendMakesANewOne() async throws {
        let model = model()
        model.edit(uri, category: "hours", text: words)
        try refuse("listing")
        await model.submit(uri)
        XCTAssertNil(model.report(uri).receipt)
        XCTAssertEqual(model.report(uri).message, "corrections.listingUnavailable")
        model.edit(uri, category: "hours", text: CorrectionText(explanation: words.explanation))
        XCTAssertNil(model.report(uri).message)
        try refuse("invalid")
        await model.submit(uri)
        XCTAssertEqual(Set(sentReceipts()).count, 2)
    }

    func testIncompleteWordsAreNotSent() async {
        let model = model()
        for text in [CorrectionText(explanation: "too short"), CorrectionText(explanation: String(repeating: "x", count: 2001)),
                     CorrectionText(explanation: words.explanation, source: "example.org"),
                     CorrectionText(explanation: words.explanation, source: "ftp://example.org"),
                     CorrectionText(explanation: words.explanation, source: "https://exa mple.org")] {
            model.edit(uri, category: "hours", text: text)
            await model.submit(uri)
        }
        XCTAssertTrue(StubServer.calls.isEmpty)
        XCTAssertTrue(CorrectionText(explanation: words.explanation).complete)
    }

    func testAReceiptShowsItsReportAndAnswersTheReviewer() async throws {
        let model = model()
        model.edit(receipt: "not a receipt", at: "")
        await model.check("")
        XCTAssertTrue(StubServer.calls.isEmpty)

        model.edit(receipt: " \(text(submit, "receipt"))\n", at: "")
        try refuse("receipt")
        await model.check("")
        XCTAssertNil(model.lookup("").correction)
        XCTAssertEqual(model.lookup("").message, "corrections.receiptUnavailable")

        try reply("correction-status")
        await model.check("")
        let correction = try XCTUnwrap(model.lookup("").correction)

        model.edit(followUp: correction.id, text: CorrectionText(explanation: text(answer, "explanation")))
        await model.respond(to: correction, at: "")
        XCTAssertEqual(model.followUp(correction.id).message, "corrections.followupUnanswered")
        XCTAssertEqual(model.followUp(correction.id).text.explanation, text(answer, "explanation"))

        // The first try arrived after all: the server says the report moved on, and it is read again.
        try refuse("changed")
        answers.append((200, try StubServer.fixture("correction-status")
            .replacingOccurrences(of: "needs-information", with: "pending")))
        await model.respond(to: correction, at: "")
        XCTAssertEqual(model.followUp(correction.id).message, "corrections.changed")
        XCTAssertEqual(model.lookup("").correction?.status, "pending")
        XCTAssertTrue(StubServer.calls.allSatisfy { $0.headers["Authorization"] == nil })
        XCTAssertEqual(sentReceipts(), Array(repeating: text(submit, "receipt"), count: StubServer.calls.count))

        model.edit(receipt: "", at: "")
        XCTAssertNil(model.lookup("").correction)
    }

    func testAMemberAnswersFromTheirListAndItIsReadAgain() async throws {
        let model = model(member: member())
        try reply("correction-mine")
        await model.load(1)
        let correction = try XCTUnwrap(model.mine.items?.first { $0.status == "needs-information" })
        model.edit(followUp: correction.id, text: CorrectionText(explanation: text(answer, "explanation")))
        try reply("correction-responded")
        try reply("correction-mine")
        await model.respond(to: correction, at: nil)
        XCTAssertEqual(model.followUp(correction.id).message, "corrections.followupSent")
        XCTAssertEqual(model.followUp(correction.id).text.explanation, "")
        XCTAssertEqual(StubServer.calls.map(\.method), ["GET", "POST", "GET"])
    }

    func testOfflineKeepsTheListAndARefusedSessionDoesNot() async throws {
        let model = model(member: member())
        try reply("correction-mine")
        await model.load(1)
        await model.load(1)
        XCTAssertEqual(model.mine.items?.count, 2)
        XCTAssertEqual(model.mine.failure, "member.offline")
        answers = [(401, "{\"error\":{\"code\":\"AUTHENTICATION_REQUIRED\",\"message\":\"x\"}}")]
        await model.load(1)
        XCTAssertNil(model.mine.items)
        XCTAssertEqual(refusedSession, 1)
    }

    func testOnePersonNeverSeesWhatAnotherWroteSignedIn() {
        let keeper = CorrectionsKeeper(http: StubServer.http())
        let alice = member(), bob = member()
        let anyone = keeper.model(member: nil, ready: false)
        let hers = keeper.model(member: alice, ready: true)
        hers.edit(receipt: "her receipt", at: "")
        XCTAssertFalse(hers === anyone)
        // A session that cannot be confirmed for now hides her reports and keeps them.
        XCTAssertTrue(keeper.model(member: alice, ready: false) === anyone)
        XCTAssertTrue(keeper.model(member: alice, ready: true) === hers)
        // Signing out drops them. Those written without signing in stay.
        XCTAssertTrue(keeper.model(member: nil, ready: false) === anyone)
        XCTAssertEqual(keeper.model(member: alice, ready: true).lookup("").receipt, "")
        XCTAssertFalse(keeper.model(member: bob, ready: true) === hers)
    }

    func testNothingPrivateReachesTextThatCouldBeLogged() async throws {
        let model = model()
        model.edit(uri, category: "hours", text: words)
        await model.submit(uri)
        let secret = try XCTUnwrap(model.report(uri).receipt)
        try reply("correction-status")
        await model.check(uri)
        let values: [Any] = [model.report(uri), model.lookup(uri), try XCTUnwrap(model.lookup(uri).correction), words]
        var all = values.map { String(describing: $0) + String(reflecting: $0) }.joined()
        for value in values { dump(value, to: &all) }
        XCTAssertFalse(all.contains(secret))
        XCTAssertFalse(all.contains("Saturdays"))
    }
}
