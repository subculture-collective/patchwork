import XCTest
@testable import PatchworkCore

/// Reports, blocks and the service status, against the server's shared fixtures.
@MainActor
final class SafetyTests: XCTestCase {
    private let post = "at://did:plc:fictionalhelper/app.patchwork.aid.post/groceries"
    private let helper = "did:plc:fictionalhelper"
    /// What the server answers, in order. The last one stays.
    private var answers: [(Int, String)] = []
    private var restarts = 0

    override func setUp() async throws {
        StubServer.calls = []
        restarts = 0
        StubServer.answer = { [unowned self] _ in
            guard let next = answers.first else { throw URLError(.networkConnectionLost) }
            if answers.count > 1 { answers.removeFirst() }
            return next
        }
    }

    private func model() -> SafetyModel {
        let api = MemberAPI(http: StubServer.http(), token: { "session" }, refused: {})
        return SafetyModel(api: SafetyAPI(api: api), did: "did:plc:fixture", startOver: { self.restarts += 1 })
    }

    private func fixture(_ name: String, _ part: String) throws -> [String: Any] {
        let whole = try JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any]
        return try XCTUnwrap(whole?[part] as? [String: Any])
    }

    private func answer(_ part: String, status: Int = 201) throws -> (Int, String) {
        let body = try JSONSerialization.data(withJSONObject: fixture("safety-answers", part))
        return (status, String(decoding: body, as: UTF8.self))
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"error":{"code":"\#(code)","message":"private canary"}}"#)
    }

    private var keys: [String?] { StubServer.calls.map { $0.headers["Idempotency-Key"] } }

    func testAReportSendsWhatTheServerExpectsAndForgetsTheWords() async throws {
        answers = [try answer("reported"), try answer("reported", status: 200)]
        let model = model()
        model.startReport(post)
        await model.sendReport()
        XCTAssertTrue(StubServer.calls.isEmpty, "A report needs a reason")
        model.edit(reason: .abuse, details: "  Fictional private details.\n")
        await model.sendReport()

        let call = try XCTUnwrap(StubServer.calls.first)
        XCTAssertEqual([call.method, call.path], ["POST", "/api/reports"])
        XCTAssertEqual(call.body as NSDictionary, try fixture("safety-requests", "report") as NSDictionary)
        XCTAssertEqual(model.progress, SafetyProgress(done: true, messages: ["safety.reported"]))
        XCTAssertEqual(model.report?.details, "")
        XCTAssertNil(model.report?.reason)
        await model.sendReport()
        XCTAssertEqual(StubServer.calls.count, 1)

        model.close()
        XCTAssertNil(model.report)
        XCTAssertNil(model.host)
        model.startReport(post, in: .sheet)
        XCTAssertEqual(model.host, .sheet)
        model.edit(reason: .spam, details: "  \n")
        await model.sendReport()
        XCTAssertNil(StubServer.calls[1].body["details"])
        XCTAssertNotEqual(keys[0], keys[1])
        XCTAssertEqual(restarts, 0)
    }

    func testOnlySomeoneElsesRecordCanBeReported() {
        XCTAssertEqual(SafetyAPI.author(of: post), helper)
        let model = model()
        for uri in ["", helper, "at://did:plc:a/one", post + "/more", "https://example.test/a/b",
                    "at://did:plc:fixture/app.patchwork.aid.post/own"] {
            model.startReport(uri)
            XCTAssertNil(model.report, uri)
        }
        model.startBlock("did:plc:fixture", name: nil)
        XCTAssertNil(model.block)
    }

    func testDetailsAreCountedAsTheServerCountsThem() async throws {
        answers = [try answer("reported")]
        let model = model()
        model.startReport(post)
        // Each of these is two UTF-16 units.
        model.edit(reason: .other, details: String(repeating: "🧺", count: 501))
        XCTAssertEqual(model.report?.tooLong, true)
        await model.sendReport()
        XCTAssertTrue(StubServer.calls.isEmpty)
        model.edit(reason: .other, details: String(repeating: "🧺", count: 500) + " ")
        XCTAssertEqual(model.report?.tooLong, false)
        await model.sendReport()
        XCTAssertEqual(StubServer.calls.count, 1)
    }

    func testALostReportRepeatsItsKeyAndItsWords() async throws {
        let model = model()
        model.startReport(post)
        model.edit(reason: .fraud, details: "Fictional.")
        await model.sendReport()
        XCTAssertEqual(model.progress, SafetyProgress(unconfirmed: true, messages: ["safety.reportUnconfirmed"]))
        model.edit(reason: .spam, details: "Something else.")
        XCTAssertEqual(model.report?.details, "Fictional.")

        // A clear refusal now says nothing about the try before it.
        answers = [refusal(429, "RATE_LIMITED")]
        await model.sendReport()
        XCTAssertEqual(model.progress, SafetyProgress(
            unconfirmed: true, messages: ["safety.tooMany", "safety.reportUnconfirmed"]))
        answers = [refusal(400, "INVALID_REPORT")]
        await model.sendReport()
        XCTAssertEqual(model.progress.messages, ["safety.reportUnconfirmed"])

        answers = [try answer("reported", status: 200)]
        await model.sendReport()
        XCTAssertTrue(model.progress.done)
        XCTAssertEqual(Set(keys).count, 1)
        XCTAssertEqual(Set(StubServer.calls.map { $0.body as NSDictionary }).count, 1)
    }

    func testEachRefusalHasItsOwnWordsAndNoneLooksDone() async throws {
        let refused = try fixture("safety-refusals", "reportSubject")
        let cases = [(refusal(refused["status"] as? Int ?? 0, refused["code"] as? String ?? ""), "safety.reportRefused"),
                     (refusal(401, "AUTHENTICATION_REQUIRED"), "auth.expired"),
                     (refusal(403, "ACCOUNT_DEACTIVATED"), "auth.deactivated"),
                     (refusal(403, "CURRENT_POLICY_CONSENT_REQUIRED"), "member.consentRequired"),
                     ((503, try StubServer.fixture("error-maintenance")), "member.maintenance"),
                     (refusal(429, "RATE_LIMITED"), "safety.tooMany")]
        for (answer, words) in cases {
            answers = [answer]
            let model = model()
            model.startReport(post)
            model.edit(reason: .abuse, details: "")
            await model.sendReport()
            XCTAssertEqual(model.progress, SafetyProgress(messages: [words]))
        }
        for answer in [refusal(503, "IDEMPOTENCY_STORE_UNAVAILABLE"), (200, "{}"), (200, #"{"reportId":"1","created":null}"#)] {
            answers = [answer]
            let model = model()
            model.startReport(post)
            model.edit(reason: .abuse, details: "")
            await model.sendReport()
            XCTAssertTrue(model.progress.unconfirmed)
            XCTAssertFalse(model.progress.done)
        }
    }

    func testABlockClearsTheScreensAndSaysHowItWent() async throws {
        answers = [try answer("blocked")]
        let model = model()
        model.startBlock(helper, name: "@helper.example.test")
        await model.confirmBlock()
        let call = try XCTUnwrap(StubServer.calls.first)
        XCTAssertEqual(call.path, "/api/blocks")
        XCTAssertEqual(call.body as NSDictionary, try fixture("safety-requests", "block") as NSDictionary)
        XCTAssertEqual(model.progress, SafetyProgress(done: true, messages: ["safety.blocked"]))
        XCTAssertEqual(model.blocked, [helper])
        XCTAssertEqual(restarts, 1)
        await model.confirmBlock()
        XCTAssertEqual(StubServer.calls.count, 1)

        answers = [try answer("blockedAgain", status: 200)]
        model.startBlock(helper, name: nil)
        await model.confirmBlock()
        XCTAssertEqual(model.progress.messages, ["safety.blockedAlready"])
        XCTAssertNotEqual(keys[0], keys[1])
    }

    func testALostBlockStaysUnconfirmedAfterItsQuestionIsClosed() async throws {
        let model = model()
        model.startBlock(helper, name: nil)
        await model.confirmBlock()
        XCTAssertEqual(model.progress, SafetyProgress(unconfirmed: true, messages: ["safety.blockUnconfirmed"]))
        XCTAssertTrue(model.blocked.isEmpty)
        XCTAssertEqual(restarts, 1)

        model.close()
        model.startBlock("did:plc:other", name: nil)
        XCTAssertFalse(model.progress.unconfirmed)
        model.startBlock(helper, name: nil)
        XCTAssertEqual(model.progress, SafetyProgress(unconfirmed: true, messages: ["safety.blockUnconfirmed"]))
        answers = [try answer("blocked", status: 200)]
        await model.confirmBlock()
        XCTAssertEqual(model.blocked, [helper])
        XCTAssertEqual(Set(keys).count, 1)
    }

    func testARefusedBlockChangesNothing() async throws {
        let refused = try fixture("safety-refusals", "blockSelf")
        answers = [refusal(refused["status"] as? Int ?? 0, refused["code"] as? String ?? "")]
        let model = model()
        model.startBlock(helper, name: nil)
        await model.confirmBlock()
        XCTAssertEqual(model.progress, SafetyProgress(messages: ["safety.blockRefused"]))
        XCTAssertTrue(model.blocked.isEmpty)
        XCTAssertEqual(restarts, 0)
    }

    func testAQuestionCannotBeClosedOrReplacedWhileItIsSent() async throws {
        let model = model()
        let done = try answer("blocked")
        StubServer.answer = { _ in
            model.close()
            model.startReport(self.post)
            XCTAssertTrue(model.progress.busy)
            XCTAssertNotNil(model.block)
            return done
        }
        model.startBlock(helper, name: nil)
        await model.confirmBlock()
        XCTAssertTrue(model.progress.done)
    }

    func testNothingOfAReportOrABlockIsPrinted() {
        let model = model()
        model.startReport(post)
        model.edit(reason: .abuse, details: "private canary")
        var printed = ""
        dump(model, to: &printed)
        dump(model.report, to: &printed)
        printed += "\(String(describing: model.report)) \(String(reflecting: model))"
        model.startBlock(helper, name: "private canary")
        dump(model.block, to: &printed)
        XCTAssertFalse(printed.contains("canary") || printed.contains("fictionalhelper"), printed)
    }

    func testTheServiceStatusIsReadWithoutASession() async throws {
        let service = ServiceMonitor(http: StubServer.http())
        XCTAssertNil(service.state.warning)
        answers = [(200, try StubServer.fixture("service-status-running"))]
        await service.check()
        XCTAssertEqual(service.state, .running)
        XCTAssertEqual(StubServer.calls.first?.path, "/api/status")
        XCTAssertNil(StubServer.calls.first?.headers["Authorization"])

        answers = [(200, try StubServer.fixture("service-status-paused"))]
        await service.check()
        XCTAssertEqual(service.state,
                       .paused("Fictional pause: new posts and offers are off while we check a problem."))
        XCTAssertEqual(service.state.warning, "safety.servicePaused")
        // A pause ends when the server says so.
        let unread: [[(Int, String)]] = [[], [(500, "")]]
        for answer in unread {
            answers = answer
            await service.check()
            XCTAssertTrue(service.paused)
        }
        answers = [(200, try StubServer.fixture("service-status-running"))]
        await service.check()
        XCTAssertEqual(service.state, .running)
    }

    func testAnUnreadableServiceStatusIsNotNormalService() async {
        for (status, body) in [(200, "{}"), (200, #"{"maintenance":{"active":"false"}}"#),
                               (200, #"{"maintenance":{"active":1}}"#), (503, "")] {
            let service = ServiceMonitor(http: StubServer.http())
            answers = [(status, body)]
            await service.check()
            XCTAssertEqual(service.state, .unclear, body)
        }
        let long = ServiceMonitor(http: StubServer.http())
        answers = [(200, #"{"maintenance":{"active":true,"publicMessage":" \#(String(repeating: "a", count: 400))"}}"#)]
        await long.check()
        XCTAssertEqual(long.state, .paused(String(repeating: "a", count: 300)))
        answers = []
        let offline = ServiceMonitor(http: StubServer.http())
        await offline.check()
        XCTAssertEqual(offline.state, .unreachable)
        XCTAssertNil(offline.state.warning)
    }
}
