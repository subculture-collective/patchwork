import XCTest
@testable import PatchworkCore

@MainActor
final class MemberAPITests: XCTestCase {
    private struct Named: Codable, Equatable { let name: String }
    private var refusals = 0

    override func setUp() async throws { StubServer.calls = [] }

    private func api(token: String? = "session") -> MemberAPI {
        MemberAPI(http: StubServer.http(), token: { token }, refused: { self.refusals += 1 })
    }

    private func answer(_ status: Int, _ body: String) { StubServer.answer = { _ in (status, body) } }

    private func failure(_ api: MemberAPI, line: UInt = #line) async -> RequestFailure? {
        do {
            let _: Named = try await api.get("/groups")
            XCTFail("Not refused", line: line)
        } catch { return error as? RequestFailure }
        return nil
    }

    func testReadsAndChangesCarryTheSessionAndTheKey() async throws {
        answer(200, #"{"name":"Fictional"}"#)
        let read: Named = try await api().get("/groups", query: [URLQueryItem(name: "q", value: "a b&c+d")])
        XCTAssertEqual(read.name, "Fictional")
        answer(200, "")
        let _: NoAnswer = try await api().send("POST", "/groups", body: read, idempotencyKey: "retry-key-1")
        let calls = StubServer.calls
        XCTAssertEqual(calls.map(\.path), ["/api/groups?q=a%20b%26c%2Bd", "/api/groups"])
        XCTAssertEqual(calls.map { $0.headers["Authorization"] }, ["Bearer session", "Bearer session"])
        XCTAssertEqual(calls.map { $0.headers["Idempotency-Key"] }, [nil, "retry-key-1"])
        XCTAssertEqual(calls[1].method, "POST")
        XCTAssertEqual(calls[1].body["name"] as? String, "Fictional")
        XCTAssertTrue(calls.allSatisfy { $0.headers["Cookie"] == nil })
    }

    func testNothingIsSharedWithABrowserOrKeptOnDisk() {
        let configuration = PrivateHTTP.configuration
        XCTAssertNil(configuration.httpCookieStorage)
        XCTAssertFalse(configuration.httpShouldSetCookies)
        XCTAssertEqual(configuration.httpCookieAcceptPolicy, .never)
        XCTAssertNil(configuration.urlCredentialStorage)
        XCTAssertNil(configuration.urlCache)
    }

    func testFailuresKeepTheServerCodeAndNothingElse() async {
        answer(409, #"{"error":{"code":"GROUP_CLOSED","message":"private canary"}}"#)
        let refused = await failure(api())
        XCTAssertEqual(refused, RequestFailure(code: "GROUP_CLOSED", status: 409))
        XCTAssertFalse(String(reflecting: refused).contains("canary"))
        for (status, body, code) in [(400, #"{"error":{"code":"private canary","message":""}}"#, "REQUEST_FAILED"),
                                     (502, "<html>private canary</html>", "REQUEST_FAILED"),
                                     (200, "private canary", "INVALID_RESPONSE")] {
            answer(status, body)
            let other = await failure(api())
            XCTAssertEqual(other, RequestFailure(code: code, status: status))
        }
        XCTAssertEqual(refusals, 0)
    }

    func testAnEndedSessionOrNewPolicyMakesTheAppCheckWhoIsSignedIn() async {
        for (status, code, expected) in [(401, "SESSION_EXPIRED", 1), (403, "CURRENT_POLICY_CONSENT_REQUIRED", 2),
                                         (403, "ACCOUNT_DEACTIVATED", 3), (403, "FORBIDDEN", 3)] {
            answer(status, #"{"error":{"code":"\#(code)","message":""}}"#)
            let refused = await failure(api())
            XCTAssertEqual(refused?.code, code)
            XCTAssertEqual(refusals, expected, code)
        }
        let ended = await failure(api(token: nil))
        XCTAssertEqual(ended?.code, "SESSION_EXPIRED")
        XCTAssertEqual(refusals, 4)
        XCTAssertEqual(StubServer.calls.count, 4)
    }

    func testRedirectsAreNotFollowed() async {
        answer(302, "https://other.example.test/session")
        let refused = await failure(api())
        XCTAssertEqual(refused?.status, 302)
        XCTAssertEqual(StubServer.calls.count, 1)
    }

    func testAnUnreachableServerIsOfflineButAClosedScreenIsNot() async {
        StubServer.answer = { _ in throw URLError(.notConnectedToInternet) }
        let offline = await failure(api())
        XCTAssertEqual(offline?.code, "OFFLINE")
        StubServer.answer = { _ in
            try await Task.sleep(for: .seconds(5))
            return (200, "{}")
        }
        let api = self.api()
        let screen = Task { let _: Named = try await api.get("/groups") }
        while StubServer.calls.count < 2 { await Task.yield() }
        screen.cancel()
        do {
            try await screen.value
            XCTFail("Not cancelled")
        } catch { XCTAssertTrue(error is CancellationError) }
    }
}
