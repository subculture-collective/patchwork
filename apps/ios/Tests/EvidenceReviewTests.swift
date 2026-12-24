import XCTest
@testable import PatchworkCore

private let reviewer = "did:plc:fictionalreviewer"
/// In the shared queue: an approval that ends soon, a pending application with files, and the reviewer's own.
private let approved = "00000000-0000-4000-8000-000000000001"
private let pending = "00000000-0000-4000-8000-000000000002"
private let ownCase = "00000000-0000-4000-8000-000000000003"
private let appeal = "00000000-0000-4000-8000-000000000008"
private let cleanFile = "00000006-1111-4111-8111-111111111111"
private let decisions = "/api/verification/decisions"
private let addressDecisions = "/api/verification/exact-address/decisions"
private let fileReviews = "/api/attachments/review"

/// Reviewing verification evidence and exact addresses, against the server's shared fixtures.
@MainActor
final class EvidenceReviewTests: XCTestCase {
    private final class Lock: DeviceLock {
        var secure = true
        var unlocks = true
        func unlock(reason: String) async -> Bool { unlocks }
        func cancel() {}
    }

    private let lock = Lock()
    private var denials = 0
    private var token: String? = "session"
    /// What the server answers to each path. A path without an answer is a lost connection.
    private var routes: [String: (Int, String)] = [:]

    override func setUp() async throws {
        StubServer.calls = []
        StubServer.answer = { [unowned self] call in
            guard let answer = routes[call.path.components(separatedBy: "?")[0]] else {
                throw URLError(.networkConnectionLost)
            }
            return answer
        }
        routes["/api/verification/review"] = (200, try StubServer.fixture("evidence-review-queue"))
        routes["/api/verification/exact-address/review"] = (200, try StubServer.fixture("evidence-review-addresses"))
    }

    // MARK: Helpers

    private func object(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    private func json(_ object: Any) throws -> String {
        String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
    }

    private func answer(_ name: String) throws -> (Int, String) {
        (200, try json(XCTUnwrap(object("evidence-review-decided")[name])))
    }

    private func refusal(_ name: String) throws -> (Int, String) {
        let found = try XCTUnwrap(object("evidence-review-refusals")[name] as? [String: Any])
        let code = try XCTUnwrap(found["code"] as? String)
        return (try XCTUnwrap(found["status"] as? Int), #"{"error":{"code":"\#(code)","message":"private canary"}}"#)
    }

    /// The queue with one list changed by `change`.
    private func queue(_ list: String, _ change: (inout [[String: Any]]) -> Void) throws {
        var queue = try object("evidence-review-queue")
        var rows = try XCTUnwrap(queue[list] as? [[String: Any]])
        change(&rows)
        queue[list] = rows
        routes["/api/verification/review"] = (200, try json(queue))
    }

    private func setFile(_ status: String) throws {
        try queue("evidence") { rows in
            for index in rows.indices where rows[index]["attachmentId"] as? String == cleanFile {
                rows[index]["attachment"] = ["id": cleanFile, "status": status, "detectedMime": "application/pdf"]
            }
        }
    }

    private var api: EvidenceReviewAPI {
        EvidenceReviewAPI(api: MemberAPI(http: StubServer.http(), token: { self.token }, refused: {}))
    }

    /// An open case that was read and has a reason.
    private func openCase(_ ref: EvidenceRef) async -> EvidenceCaseModel {
        let model = EvidenceCaseModel(ref, me: reviewer, api: api, gate: UnlockGate(lock: lock)) { self.denials += 1 }
        await model.read()
        model.edit("  The fictional evidence is complete.  ")
        StubServer.calls = []
        return model
    }

    private func sent(_ path: String) -> [StubServer.Call] { StubServer.calls.filter { $0.path == path } }

    private func evidence(_ model: EvidenceCaseModel, file: String = cleanFile) throws -> ReviewEvidence {
        var listed: [ReviewEvidence] = []
        if case .application(_, let evidence)? = model.item { listed = evidence }
        return try XCTUnwrap(listed.first { $0.attachment?.id == file })
    }

    /// The body as it is compared: without regard to the order of its fields.
    private func body(_ call: StubServer.Call) -> NSDictionary { call.body as NSDictionary }

    private func expected(_ name: String, _ changes: [String: Any]) throws -> NSDictionary {
        let fixture = try XCTUnwrap(object("evidence-review-requests")[name] as? [String: Any])
        return fixture.merging(changes) { $1 } as NSDictionary
    }

    // MARK: Lists and privacy

    func testTheListsHoldNoAddressAndNothingPrivatePrintsItself() async throws {
        let lists = EvidenceReviewModel(api: api, gate: UnlockGate(lock: lock), me: reviewer) {}
        await lists.load()
        let queue = try XCTUnwrap(lists.queue)
        XCTAssertEqual(queue.applications.map(\.id), [approved, pending, ownCase])
        XCTAssertEqual(queue.appeals.map(\.id), [appeal])
        XCTAssertEqual(queue.addresses.count, 2)
        var dump = ""
        Swift.dump(queue, to: &dump)
        Swift.dump(lists, to: &dump)
        XCTAssertFalse(dump.contains("Fictional Way"))

        let open = await openCase(.address(approved))
        guard case .address(_, let address)? = open.item else { return XCTFail("No address") }
        XCTAssertEqual(address.streetAddress, "6 Fictional Way")
        dump = "\(String(describing: open.item)) \(String(reflecting: open.item)) \(address)"
        Swift.dump(open.item, to: &dump)
        Swift.dump(open, to: &dump)
        XCTAssertFalse(dump.contains("Fictional Way"))
        XCTAssertFalse(dump.contains("41.5"))
    }

    func testARoleThatTheServerNoLongerAcceptsLeavesNothingShown() async throws {
        var removed = 0
        let lists = EvidenceReviewModel(api: api, gate: UnlockGate(lock: lock), me: reviewer) { removed += 1 }
        await lists.load()
        routes["/api/verification/review"] = try refusal("notAReviewer")
        await lists.load()
        XCTAssertTrue(lists.denied)
        XCTAssertNil(lists.queue)
        XCTAssertEqual(removed, 1)
    }

    // MARK: Decisions

    func testADecisionIsReadAgainFirstAndSendsWhatTheServerExpects() async throws {
        let model = await openCase(.application(pending))
        XCTAssertEqual(model.item?.offered, [.approve, .deny])
        await model.ask(.approve)
        XCTAssertEqual(sent("/api/verification/review").count, 1)
        XCTAssertEqual(model.asking?.choice, .approve)

        routes[decisions] = try answer("application")
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .decision(.recorded))
        XCTAssertEqual(model.reason, "")
        let call = try XCTUnwrap(sent(decisions).first)
        XCTAssertEqual(body(call), try expected("approve", ["applicationId": pending]))
        XCTAssertNotNil(call.headers["Idempotency-Key"])
    }

    func testARevocationSaysWhatIsLostAndOwnCasesAreLeftToOthers() async throws {
        let model = await openCase(.application(approved))
        XCTAssertEqual(model.item?.offered, [.renew, .revoke])
        XCTAssertEqual(model.item?.effect(of: .revoke), "evidence.revokeOrganizationEffect")

        let own = await openCase(.application(ownCase))
        XCTAssertTrue(own.own)
        XCTAssertFalse(own.canDecide)
        await own.ask(.approve)
        XCTAssertNil(own.asking)
    }

    func testACaseThatChangedIsNotAskedAboutAndKeepsTheReason() async throws {
        let model = await openCase(.application(pending))
        // A file of this application was quarantined meanwhile: the application's own time does not move.
        try setFile("quarantined")
        await model.ask(.approve)
        XCTAssertNil(model.asking)
        XCTAssertEqual(model.notice, .decision(.changed))
        XCTAssertEqual(model.written, "The fictional evidence is complete.")
        XCTAssertTrue(sent(decisions).isEmpty)
    }

    func testTheServersRefusalOfAnOutdatedDecisionRecordsNothing() async throws {
        let model = await openCase(.application(pending))
        await model.ask(.deny)
        routes[decisions] = try refusal("applicationChanged")
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .decision(.changed))
        XCTAssertNil(model.unanswered)
        XCTAssertEqual(model.written, "The fictional evidence is complete.")
        XCTAssertEqual(sent(decisions).count, 1)
        XCTAssertEqual(sent("/api/verification/review").count, 2)
    }

    func testADemandForAnotherReviewerIsExplainedAndIsNotALostRole() async throws {
        let model = await openCase(.appeal(appeal))
        await model.ask(.uphold)
        routes["/api/verification/appeal-decisions"] =
            (403, #"{"error":{"code":"INDEPENDENT_REVIEW_REQUIRED","message":"Fictional"}}"#)
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .needsAnother)
        XCTAssertEqual(denials, 0)
        let call = try XCTUnwrap(sent("/api/verification/appeal-decisions").first)
        XCTAssertEqual(call.body["decision"] as? String, "upheld")
        XCTAssertEqual(call.body["resolutionNote"] as? String, "The fictional evidence is complete.")
    }

    func testALostAnswerIsSentAgainAsTheSameRequest() async throws {
        let model = await openCase(.application(pending))
        await model.ask(.approve)
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertNotNil(model.unanswered)
        XCTAssertEqual(model.waiting, "moderation.unanswered")
        XCTAssertFalse(model.canDecide)

        // Refused before it got as far as the decision, so the first try is still unknown.
        routes[decisions] = (429, #"{"error":{"code":"RATE_LIMITED","message":"Fictional"}}"#)
        await model.sendAgain(unlock: "Fictional prompt")
        XCTAssertNotNil(model.unanswered)

        routes[decisions] = try answer("application")
        await model.sendAgain(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .decision(.recorded))
        let calls = sent(decisions)
        XCTAssertEqual(calls.count, 3)
        XCTAssertEqual(Set(calls.compactMap { $0.headers["Idempotency-Key"] }).count, 1)
        XCTAssertEqual(body(calls[0]), body(calls[2]))
    }

    func testAnAddressThatTheServerSetsAsideIsNotCalledApproved() async throws {
        let model = await openCase(.address(approved))
        await model.ask(.approveAddress)
        routes[addressDecisions] = try answer("addressHeld")
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .held)
        XCTAssertEqual(body(try XCTUnwrap(sent(addressDecisions).first)),
                       try expected("approveAddress", ["reason": "The fictional evidence is complete."]))

        let confidential = await openCase(.address("00000000-0000-4000-8000-000000000002"))
        XCTAssertEqual(confidential.item?.offered, [.rejectAddress])
    }

    func testAnUnlockThatFailsSendsNothing() async throws {
        let model = await openCase(.application(pending))
        await model.ask(.approve)
        lock.unlocks = false
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(model.notice, .decision(.notUnlocked))
        XCTAssertTrue(sent(decisions).isEmpty)
    }

    // MARK: Files

    func testAFileDecisionNamesTheStateItSawAndALostAnswerIsNotSentAgain() async throws {
        let model = await openCase(.application(pending))
        await model.ask(.quarantine, file: try evidence(model))
        await model.confirm(unlock: "Fictional prompt")
        XCTAssertEqual(body(try XCTUnwrap(sent(fileReviews).first)),
                       try expected("quarantineFile", ["reason": "The fictional evidence is complete."]))
        XCTAssertFalse(model.canSendAgain)
        XCTAssertEqual(model.waiting, "moderation.unansweredLook")

        try setFile("quarantined")
        await model.read()
        XCTAssertNil(model.unanswered)
        XCTAssertEqual(model.notice, .unsure)
        XCTAssertEqual(sent(fileReviews).count, 1)
    }

    func testAFileOpensOnlyAfterItsCheckThroughANewAddressAndIsLetGo() async throws {
        let model = await openCase(.application(pending))
        let held = try evidence(model, file: "00000007-1111-4111-8111-111111111111")
        await model.open(held)
        XCTAssertTrue(StubServer.calls.isEmpty)

        let file: [String: Any] = ["id": cleanFile, "purpose": "verification-evidence", "filename": "fictional.pdf",
                                   "byteSize": 12, "status": "clean", "uploadExpiresAt": "2026-12-01T12:00:00.000Z"]
        routes["/api/attachments/access"] = (200, try json([
            "attachment": file,
            "access": ["url": "https://files.example.test/attachments/content/\(cleanFile)?expires=1&signature=fictional"],
        ]))
        routes["/api/attachments/content/\(cleanFile)"] = (200, "%PDF-1.4 fictional")
        let clean = try evidence(model)
        await model.open(clean)
        XCTAssertEqual(model.shown?.content, Data("%PDF-1.4 fictional".utf8))
        model.close()
        XCTAssertNil(model.shown)
        await model.open(clean)
        XCTAssertEqual(sent("/api/attachments/access").count, 2)

        // The session ends while the next one is on its way.
        model.close()
        StubServer.answer = { [unowned self] call in
            if call.path.hasPrefix("/api/attachments/content/") { await MainActor.run { self.token = nil } }
            return routes[call.path.components(separatedBy: "?")[0]] ?? (404, "{}")
        }
        await model.open(clean)
        XCTAssertNil(model.shown)
    }
}
