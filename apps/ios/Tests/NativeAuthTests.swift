import CryptoKit
import XCTest
@testable import PatchworkCore

private final class MemorySessions: SessionStore {
    var value: NativeSession?
    var broken = false
    func read() throws -> NativeSession? {
        if broken { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        return value
    }
    func write(_ session: NativeSession) throws {
        if broken { throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE") }
        value = session
    }
    func clear() { value = nil }
}

/// Follows the server's rules for a handful of accounts. Anything it should never receive fails the test.
@MainActor
private final class FixtureAPI: SignInBrowser {
    static let callback = "org.example.patchwork.shell.development.oauth://callback"
    var time = Date(server: "2026-11-16T12:00:00.000Z")!
    var token = String(repeating: "s", count: 43)
    var did = "did:plc:fixture"
    var consented = false
    /// Paths that fail, and how.
    var failures: [String: (Int, String)] = [:]
    var offline = false
    /// The path whose answer gets lost on the way.
    var lost: String?
    var authorization = "https://provider.example.test/authorize"
    /// What the provider's page ends on. Nil means that there is none, for the reason in `noAnswer`.
    var answer: ((_ state: String) -> String)? = { "\(callback)?code=\(String(repeating: "c", count: 43))&state=\($0)" }
    var noAnswer = "SIGN_IN_CANCELLED"
    private(set) var started: [[String: Any]] = []

    func paths() -> [String] { StubServer.calls.map { "\($0.method) \($0.path.dropFirst(4))" } }

    func open(_ page: URL, callbackScheme: String) async throws -> URL {
        XCTAssertEqual(callbackScheme, "org.example.patchwork.shell.development.oauth")
        guard let answer else { throw RequestFailure(code: noAnswer) }
        return URL(string: answer(started.last?["state"] as? String ?? ""))!
    }

    func respond(to call: StubServer.Call) throws -> (Int, String) {
        let path = String(call.path.dropFirst(4))
        if offline || path == lost { throw URLError(.networkConnectionLost) }
        if let (status, code) = failures[path] { return (status, #"{"error":{"code":"\#(code)","message":"private canary"}}"#) }
        XCTAssertNil(call.headers["Cookie"])
        let native = path.hasPrefix("/auth/native/")
        XCTAssertEqual(call.headers["Authorization"], native ? nil : "Bearer \(token)")
        switch path {
        case "/auth/native/start":
            started.append(call.body)
            XCTAssertEqual(call.body["redirectUri"] as? String, Self.callback)
            return (200, #"{"authorizationUrl":"\#(authorization)"}"#)
        case "/auth/native/exchange":
            let verifier = call.body["codeVerifier"] as? String ?? ""
            let challenge = Data(SHA256.hash(data: Data(verifier.utf8))).base64EncodedString()
                .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
            XCTAssertEqual(challenge, started.last?["codeChallenge"] as? String)
            XCTAssertEqual(call.body["state"] as? String, started.last?["state"] as? String)
            return (200, try StubServer.fixture("native-auth-session")
                .replacingOccurrences(of: String(repeating: "s", count: 43), with: token))
        case "/auth/session" where call.method == "DELETE":
            return (200, #"{"deleted":true}"#)
        case "/auth/session", "/auth/refresh":
            return (200, try StubServer.fixture("native-auth-current").replacingOccurrences(of: "did:plc:fixture", with: did))
        case "/account/onboarding", "/account/consent":
            if path == "/account/consent" { consented = true }
            let policy = try StubServer.fixture("native-auth-policy")
            return (200, consented ? policy.replacingOccurrences(of: "true", with: "false") : policy)
        default:
            return (200, "{}")
        }
    }
}

private struct NoPeers: PeerFactory {
    func connect(relays: [RelayServer], offers: Bool, report: @escaping @MainActor (PeerEvent) -> Void) -> LocationPeer {
        fatalError("Nothing connects without a session")
    }
}

private final class NoPositions: PositionSource {
    var allowed: PositionPermission { .refused }
    func askForPermission(_ answered: @escaping @MainActor () -> Void) {}
    func askForExactness(_ answered: @escaping @MainActor () -> Void) {}
    func isSwitchedOff(_ answer: @escaping @MainActor (Bool) -> Void) {}
    func listen(found: @escaping @MainActor (Position) -> Void, changed: @escaping @MainActor () -> Void) -> @MainActor () -> Void { {} }
}

/// Holds an answer back until the test lets it go.
@MainActor
private final class Hold {
    private var waiting: CheckedContinuation<Void, Never>?
    private var released = false
    func wait() async { if !released { await withCheckedContinuation { waiting = $0 } } }
    func release() {
        released = true
        waiting?.resume()
        waiting = nil
    }
}

@MainActor
final class NativeAuthTests: XCTestCase {
    private var api: FixtureAPI!
    private var store: MemorySessions!
    private var draftFile: MemoryBytes!
    private var drafts: PostDraftStore!
    private let documents: Set = ["terms-of-use", "privacy-notice", "community-guidelines",
                                  "synthetic-data-disclosure", "location-sharing-consent"]

    override func setUp() async throws {
        let api = FixtureAPI()
        self.api = api
        store = MemorySessions()
        draftFile = MemoryBytes()
        drafts = PostDraftStore(file: draftFile, now: { api.time })
        StubServer.calls = []
        StubServer.answer = { call in try api.respond(to: call) }
    }

    private func app(_ base: String = "https://api.example.test/api") -> NativeAuth {
        NativeAuth(http: StubServer.http(base), store: store, browser: api,
                   bundleIdentifier: "org.example.patchwork.shell.Development", data: [drafts], now: { [api] in api!.time })
    }

    /// Signed in, with the policies accepted.
    private func signedIn() async -> NativeAuth {
        api.consented = true
        let auth = app()
        await auth.signIn(handle: " member.example.test ")
        XCTAssertEqual(auth.state.phase, .ready)
        return auth
    }

    func testNamedAuthJourney() async throws {
        let auth = app()
        XCTAssertEqual(auth.state.phase, .checking)
        await auth.restore()
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut))
        XCTAssertTrue(StubServer.calls.isEmpty)

        await auth.signIn(handle: " member.example.test ")
        XCTAssertEqual(api.started.first?["handle"] as? String, "member.example.test")
        XCTAssertEqual(auth.state.phase, .consent)
        XCTAssertNil(auth.member)
        XCTAssertNotNil(store.value)

        await auth.accept(adult: false, documents: documents)
        await auth.accept(adult: true, documents: documents.subtracting(["terms-of-use"]))
        XCTAssertEqual(auth.state.phase, .consent)
        XCTAssertFalse(api.paths().contains("POST /account/consent"))
        await auth.accept(adult: true, documents: documents)
        XCTAssertEqual(auth.state.phase, .ready)
        let consent = try XCTUnwrap(StubServer.calls.first { $0.path == "/api/account/consent" })
        XCTAssertEqual(consent.body["policyVersion"] as? String, "2026-07-28")
        XCTAssertEqual(consent.body["asserted18OrOlder"] as? Bool, true)
        XCTAssertEqual((consent.body["acceptedDocuments"] as? [String]).map { Set($0) }, documents)
        XCTAssertNotNil(consent.headers["Idempotency-Key"])

        let relaunched = app()
        await relaunched.restore()
        XCTAssertEqual(relaunched.state.phase, .ready)
        XCTAssertEqual(relaunched.state.identity?.handle, "member.example.test")
        XCTAssertEqual(relaunched.member?.did, "did:plc:fixture")
        XCTAssertTrue(api.paths().contains("POST /auth/refresh"))

        await relaunched.signOut()
        XCTAssertEqual(relaunched.state, AuthState(phase: .signedOut))
        XCTAssertNil(relaunched.member)
        XCTAssertNil(store.value)
        XCTAssertEqual(api.paths().last, "DELETE /auth/session")

        api.did = "did:plc:other"
        api.token = String(repeating: "t", count: 43)
        await relaunched.signIn(handle: "other.example.test")
        XCTAssertEqual(relaunched.member?.did, "did:plc:other")
    }

    func testABlockReplacesTheMemberButKeepsTheSessionAndTheQuestion() async throws {
        let auth = await signedIn()
        let member = try XCTUnwrap(auth.member), safety = try XCTUnwrap(auth.safety)
        safety.startBlock("did:plc:fictionalhelper", name: nil)
        // The fixture server answers "{}", which confirms nothing.
        await safety.confirmBlock()
        XCTAssertEqual(auth.state.phase, .ready)
        XCTAssertFalse(auth.member === member)
        XCTAssertEqual(auth.member?.did, member.did)
        XCTAssertTrue(auth.safety === safety)
        XCTAssertEqual(auth.safety?.progress.unconfirmed, true)

        api.failures["/blocks"] = (503, "MAINTENANCE_MODE_ACTIVE")
        await safety.confirmBlock()
        XCTAssertEqual(auth.pauses, 1)

        await auth.signOut()
        XCTAssertNil(auth.safety)
        api.token = String(repeating: "t", count: 43)
        await auth.signIn(handle: "member.example.test")
        XCTAssertFalse(auth.safety === safety)
        XCTAssertNil(auth.safety?.block)
        // A late answer to the last session does not touch the next one.
        let next = auth.member
        await safety.confirmBlock()
        XCTAssertTrue(auth.member === next)
    }

    /// Nothing waits for the screen to close.
    func testSignOutAndABlockEndAnExactLocationExchange() async throws {
        let auth = await signedIn()
        func start() async throws -> LocationSharing {
            let member = try XCTUnwrap(auth.member)
            member.location.start(on: LocationAPI(api: member.api, connection: "fictional"), with: NoPeers(),
                                  positions: NoPositions())
            XCTAssertTrue(member.location.state.running)
            return member.location
        }
        // "{}" is no answer to an agreement, so the exchange ends by itself unless it is held here.
        let api = self.api!, held = Hold()
        StubServer.answer = { call in
            if call.path == "/api/location/consent" { await held.wait() }
            return try api.respond(to: call)
        }
        let blocked = try await start()
        let safety = try XCTUnwrap(auth.safety)
        safety.startBlock("did:plc:fictionalhelper", name: nil)
        await safety.confirmBlock()
        XCTAssertEqual(blocked.state, LocationState())
        held.release()
        await blocked.settled()
        XCTAssertEqual(self.api.paths().filter { $0 == "POST /location/revoke" }.count, 1)

        StubServer.answer = { call in
            if call.path != "/api/location/consent" { return try api.respond(to: call) }
            return (200, #"{"connectionId":"fictional","serverTime":"2026-12-24T12:00:00.000Z","session":null,"#
                + #""consent":{"actorConsented":true,"peerConsented":false,"freshForSeconds":120}}"#)
        }
        let left = try await start()
        while left.state.phase == .agreeing { try await Task.sleep(for: .milliseconds(5)) }
        XCTAssertEqual(left.state.phase, .waiting)
        await auth.signOut()
        XCTAssertEqual(left.state, LocationState())
        // The fixture server checks that this still carried the session.
        await left.settled()
        XCTAssertEqual(self.api.paths().filter { $0 == "POST /location/revoke" }.count, 2)
    }

    func testEverySignInHasItsOwnSecrets() async {
        api.answer = nil
        let auth = app()
        await auth.signIn(handle: "member.example.test")
        await auth.signIn(handle: "member.example.test")
        for name in ["state", "codeChallenge"] {
            let values = api.started.compactMap { $0[name] as? String }
            XCTAssertEqual(Set(values).count, 2, name)
            XCTAssertTrue(values.allSatisfy { $0.count == 43 }, name)
        }
    }

    func testAClosedOrInterruptedProviderPageSignsNobodyIn() async {
        api.answer = nil
        let auth = app()
        for code in ["SIGN_IN_CANCELLED", "SIGN_IN_INTERRUPTED"] {
            api.noAnswer = code
            await auth.signIn(handle: "member.example.test")
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: code))
        }
        XCTAssertEqual(api.paths(), ["POST /auth/native/start", "POST /auth/native/start"])
        XCTAssertNil(store.value)
    }

    func testAnUnusableHandleIsNotSent() async {
        let auth = app()
        for handle in ["", "  ", String(repeating: "a", count: 254)] {
            await auth.signIn(handle: handle)
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "INVALID_HANDLE"))
        }
        XCTAssertTrue(StubServer.calls.isEmpty)
    }

    func testOnlyTheExactCallbackIsExchanged() async {
        let valid = api.answer!
        let code = String(repeating: "c", count: 43)
        let wrong: [(String) -> String] = [
            { _ in valid("wrong") },
            { valid($0) + "&state=\($0)" },
            { valid($0) + "&extra=1" },
            { valid($0) + "#fragment" },
            { valid($0).replacingOccurrences(of: "callback?", with: "other?") },
            { valid($0).replacingOccurrences(of: "callback?", with: "callback/path?") },
            { valid($0).replacingOccurrences(of: "://", with: "://someone@") },
            { valid($0).replacingOccurrences(of: "org.example", with: "org.other") },
            { valid($0).replacingOccurrences(of: code, with: "short") },
            { "\(FixtureAPI.callback)?code=\(code)&code=\(code)&state=\($0)" },
            { "\(FixtureAPI.callback)?state=\($0)" },
            { "\(FixtureAPI.callback)?error=OAUTH_DENIED&state=\($0)" },
            { _ in FixtureAPI.callback }
        ]
        let auth = app()
        for (index, answer) in wrong.enumerated() {
            api.answer = answer
            await auth.signIn(handle: "member.example.test")
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "NATIVE_HANDOFF_INVALID"), "\(index)")
        }
        api.answer = { [api] in
            api!.time.addTimeInterval(600)
            return valid($0)
        }
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state.code, "NATIVE_HANDOFF_INVALID")
        XCTAssertFalse(api.paths().contains("POST /auth/native/exchange"))
        XCTAssertNil(store.value)
    }

    func testOnlyASecureProviderPageIsOpened() async {
        for page in ["http://provider.example.test/", "javascript:alert(1)", "https://user@provider.example.test/",
                     "http://127.0.0.1/authorize"] {
            api.authorization = page
            let auth = app()
            await auth.signIn(handle: "member.example.test")
            XCTAssertEqual(auth.state.code, "NATIVE_HANDOFF_INVALID", page)
        }
        XCTAssertFalse(api.paths().contains("POST /auth/native/exchange"))
        // A development build talks to a server on the same machine without TLS.
        api.authorization = "http://127.0.0.1:4000/authorize"
        let development = app("http://127.0.0.1:4000/api")
        await development.signIn(handle: "member.example.test")
        XCTAssertEqual(development.state.phase, .consent)
    }

    func testARefusedOrLostExchangeIsNotRepeated() async {
        api.failures["/auth/native/exchange"] = (400, "NATIVE_HANDOFF_INVALID")
        let auth = app()
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "NATIVE_HANDOFF_INVALID"))
        XCTAssertEqual(api.paths().filter { $0 == "POST /auth/native/exchange" }.count, 1)
        api.lost = "/auth/native/exchange"
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "OFFLINE"))
        XCTAssertEqual(api.paths().filter { $0 == "POST /auth/native/exchange" }.count, 2)
        XCTAssertNil(store.value)
    }

    func testASessionThatOutlivesTheLimitIsRefusedAndRevoked() async {
        let issued = api.time
        for (offset, accepted) in [(-299.0, true), (-301.0, false), (3600.0, false)] {
            api.time = issued.addingTimeInterval(offset)
            let auth = app()
            await auth.signIn(handle: "member.example.test")
            XCTAssertEqual(auth.state.phase, accepted ? .consent : .signedOut, "\(offset)")
            XCTAssertEqual(store.value != nil, accepted)
            if !accepted { XCTAssertEqual(api.paths().last, "DELETE /auth/session") }
            await auth.signOut()
        }
    }

    func testRefusedStorageStopsTheSignInAndRevokesTheSession() async {
        store.broken = true
        let auth = app()
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "SESSION_STORAGE_UNAVAILABLE"))
        XCTAssertEqual(api.paths().last, "DELETE /auth/session")
    }

    func testUnreadableStorageIsNotTreatedAsSignedOut() async {
        let first = await signedIn()
        XCTAssertNotNil(first.member)
        store.broken = true
        let auth = app()
        await auth.restore()
        XCTAssertEqual(auth.state, AuthState(phase: .unavailable, code: "SESSION_STORAGE_UNAVAILABLE"))
        store.broken = false
        await auth.recheck()
        XCTAssertEqual(auth.state.phase, .ready)
        store.broken = true
        let other = app()
        await other.restore()
        await other.signOut()
        XCTAssertEqual(other.state, AuthState(phase: .signedOut, code: "LOCAL_LOGOUT_ONLY"))
    }

    func testExpiredAndForeignSessionsAreClearedWithoutARequest() async {
        let token = String(repeating: "s", count: 43)
        for saved in [NativeSession(token: token, expiresAt: api.time, apiBase: "https://api.example.test/api"),
                      NativeSession(token: token, expiresAt: api.time.addingTimeInterval(3600), apiBase: "https://other.example.test")] {
            store.value = saved
            let auth = app()
            await auth.restore()
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "SESSION_EXPIRED"))
            XCTAssertNil(store.value)
        }
        XCTAssertTrue(StubServer.calls.isEmpty)
    }

    func testRefusalsEndTheSessionAndOtherFailuresKeepIt() async {
        let ending = [(401, "AUTHENTICATION_REQUIRED"), (401, "SESSION_EXPIRED"), (403, "UNAUTHORIZED"),
                      (403, "FORBIDDEN"), (403, "ACCOUNT_DEACTIVATED")]
        for (status, code) in ending {
            api.failures = [:]
            let auth = await signedIn()
            api.failures["/auth/session"] = (status, code)
            await auth.recheck()
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut,
                code: code == "ACCOUNT_DEACTIVATED" ? code : "SESSION_EXPIRED"), code)
            XCTAssertNil(auth.member)
            XCTAssertNil(store.value)
        }
        for (status, code) in [(503, "PDS_UNAVAILABLE"), (503, "MAINTENANCE_MODE_ACTIVE"), (500, "INTERNAL_ERROR")] {
            api.failures = [:]
            let auth = await signedIn()
            api.failures["/auth/session"] = (status, code)
            await auth.recheck()
            // Neither the account nor a permitted action is shown, but nothing typed there is lost.
            XCTAssertEqual(auth.state, AuthState(phase: .unavailable, code: code))
            XCTAssertNotNil(auth.member)
            XCTAssertNotNil(store.value)
            api.failures = [:]
            let kept = auth.member
            await auth.recheck()
            XCTAssertEqual(auth.state.phase, .ready)
            XCTAssertTrue(auth.member === kept)
            await auth.signOut()
        }
    }

    func testLaunchWithoutAConnectionKeepsTheSessionButShowsNoAccount() async {
        _ = await signedIn()
        api.offline = true
        let auth = app()
        await auth.restore()
        XCTAssertEqual(auth.state, AuthState(phase: .unavailable, code: "OFFLINE"))
        XCTAssertNil(auth.member)
        XCTAssertNotNil(store.value)
    }

    func testSignOutClearsThePhoneFirstAndSaysWhenTheServerDidNotConfirm() async {
        let auth = await signedIn()
        api.failures["/auth/session"] = (503, "PDS_UNAVAILABLE")
        await auth.signOut()
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "LOCAL_LOGOUT_ONLY"))
        XCTAssertNil(auth.member)
        XCTAssertNil(store.value)
        api.failures = [:]
        let other = await signedIn()
        api.failures["/auth/session"] = (401, "SESSION_EXPIRED")
        await other.signOut()
        XCTAssertEqual(other.state, AuthState(phase: .signedOut))
    }

    func testADraftStaysOnlyForThePersonWhoWroteIt() async {
        var draft = PostingDraft()
        draft.title = "Fictional canary"
        /// Signs in as the fixture account and writes the draft.
        func written() async -> NativeAuth {
            api.failures = [:]
            api.did = "did:plc:fixture"
            let auth = await signedIn()
            XCTAssertTrue(drafts.save(draft, for: api.did))
            return auth
        }

        // A session that only ended keeps it for the same person, also when the policies cannot be read.
        let ended = await written()
        api.failures["/auth/session"] = (401, "SESSION_EXPIRED")
        await ended.recheck()
        XCTAssertEqual(ended.state.phase, .signedOut)
        api.failures = ["/account/onboarding": (503, "MAINTENANCE_MODE_ACTIVE")]
        await ended.signIn(handle: "member.example.test")
        XCTAssertEqual(ended.state.phase, .unavailable)
        XCTAssertEqual(drafts.load("did:plc:fixture"), .found(draft))

        let left = await written()
        api.failures["/auth/session"] = (503, "PDS_UNAVAILABLE")
        await left.signOut()
        XCTAssertNil(draftFile.content)

        // Someone else is known from the session check, before the policies are read or accepted.
        let other = await written()
        api.failures["/auth/session"] = (401, "SESSION_EXPIRED")
        await other.recheck()
        api.failures = ["/account/onboarding": (503, "MAINTENANCE_MODE_ACTIVE")]
        api.did = "did:plc:other"
        await other.signIn(handle: "other.example.test")
        XCTAssertNil(draftFile.content)

        for path in ["/auth/session", "/auth/native/exchange"] {
            let closed = await written()
            if path == "/auth/native/exchange" {
                api.failures["/auth/session"] = (401, "SESSION_EXPIRED")
                await closed.recheck()
                XCTAssertNotNil(draftFile.content)
            }
            api.failures = [path: (403, "ACCOUNT_DEACTIVATED")]
            if path == "/auth/session" { await closed.recheck() } else { await closed.signIn(handle: "member.example.test") }
            XCTAssertEqual(closed.state, AuthState(phase: .signedOut, code: "ACCOUNT_DEACTIVATED"))
            XCTAssertNil(draftFile.content, path)
        }
    }

    /// What the account's data on the phone is told, and one last request.
    @MainActor
    private final class Recorder: AccountData {
        var log: [String] = []
        var last: ((MemberAPI) async -> Void)?
        func keepOnly(_ did: String) { log.append("keep \(did)") }
        func forget() { log.append("forget") }
        func sessionRefused() { log.append("refused") }
        func farewell() -> ((MemberAPI) async -> Void)? {
            log.append("farewell")
            return last
        }
    }

    private func recorded(_ patience: Duration = .seconds(5)) async -> (NativeAuth, Recorder) {
        api.consented = true
        let recorder = Recorder()
        let auth = NativeAuth(http: StubServer.http(), store: store, browser: api,
                              bundleIdentifier: "org.example.patchwork.shell.Development", data: [recorder],
                              patience: patience, now: { [api] in api!.time })
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state.phase, .ready)
        recorder.log = []
        StubServer.calls = []
        return (auth, recorder)
    }

    func testTheLastRequestsUseTheSessionBeforeItEnds() async {
        let (auth, recorder) = await recorded()
        recorder.last = { api in let _: NoAnswer? = try? await api.get("/last") }
        await auth.signOut()
        XCTAssertEqual(recorder.log, ["farewell", "forget"])
        XCTAssertEqual(api.paths(), ["GET /last", "DELETE /auth/session"])
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut))
    }

    func testAServerThatDoesNotAnswerDoesNotHoldUpTheSignOut() async {
        let (auth, recorder) = await recorded(.milliseconds(50))
        recorder.last = { _ in
            // The phone is cleared before anything is sent.
            XCTAssertNil(auth.member)
            try? await Task.sleep(for: .seconds(60))
        }
        let began = ContinuousClock.now
        await auth.signOut()
        XCTAssertLessThan(ContinuousClock.now - began, .seconds(5))
        XCTAssertEqual(api.paths(), ["DELETE /auth/session"])
        XCTAssertNil(store.value)
    }

    func testASessionThatRanOutIsNoRefusal() async {
        for (later, told) in [(TimeInterval(60), ["refused"]), (60 * 60 * 24, [])] {
            let (auth, recorder) = await recorded()
            for path in ["/last", "/auth/session"] { api.failures[path] = (401, "SESSION_EXPIRED") }
            api.time.addTimeInterval(later)
            let _: NoAnswer? = try? await auth.member?.api.get("/last")
            for _ in 0..<100 where auth.state.phase != .signedOut { try? await Task.sleep(for: .milliseconds(10)) }
            XCTAssertEqual(auth.state.code, "SESSION_EXPIRED")
            XCTAssertEqual(recorder.log.filter { $0 == "refused" }, told)
            XCTAssertFalse(recorder.log.contains("forget"))
            api.failures = [:]
        }
    }

    func testRetriedConsentKeepsTheChoicesAndTheKey() async {
        let auth = app()
        await auth.signIn(handle: "member.example.test")
        api.failures["/account/consent"] = (503, "MAINTENANCE_MODE_ACTIVE")
        await auth.accept(adult: true, documents: documents)
        XCTAssertEqual(auth.state.phase, .consent)
        XCTAssertEqual(auth.state.code, "MAINTENANCE_MODE_ACTIVE")
        api.failures["/account/consent"] = (400, "INVALID_POLICY_CONSENT")
        await auth.accept(adult: true, documents: documents)
        XCTAssertEqual(auth.state.phase, .consent)
        api.failures = [:]
        await auth.accept(adult: true, documents: documents)
        XCTAssertEqual(auth.state.phase, .ready)
        let keys = StubServer.calls.filter { $0.path == "/api/account/consent" }.map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 3)
        XCTAssertEqual(Set(keys).count, 1)
    }

    func testWorkBegunByOnePersonNeverUsesTheNextPersonsSession() async throws {
        let auth = await signedIn()
        let first = try XCTUnwrap(auth.member)
        let _: NoAnswer = try await first.api.get("/inbox")
        XCTAssertEqual(StubServer.calls.last?.headers["Authorization"], "Bearer \(api.token)")
        await auth.signOut()
        api.did = "did:plc:other"
        api.token = String(repeating: "t", count: 43)
        await auth.signIn(handle: "other.example.test")
        XCTAssertFalse(auth.member === first)
        let before = StubServer.calls.count
        do {
            let _: NoAnswer = try await first.api.get("/inbox")
            XCTFail("Sent with another session")
        } catch { XCTAssertEqual(error as? RequestFailure, RequestFailure(code: "SESSION_EXPIRED", status: 401)) }
        // The late refusal must not disturb the person who is signed in now.
        await auth.restore()
        XCTAssertEqual(auth.member?.did, "did:plc:other")
        XCTAssertFalse(StubServer.calls[before...].contains { $0.path == "/api/inbox" })
    }

    func testRefusedMemberRequestsSignOutOnceAndSayWhy() async throws {
        let auth = await signedIn()
        let member = try XCTUnwrap(auth.member)
        for path in ["/inbox", "/auth/session"] { api.failures[path] = (401, "SESSION_EXPIRED") }
        let before = StubServer.calls.count
        for _ in 0..<3 {
            do {
                let _: NoAnswer = try await member.api.get("/inbox")
                XCTFail("Not refused")
            } catch {}
        }
        while auth.busy || auth.state.phase == .ready { await Task.yield() }
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "SESSION_EXPIRED"))
        XCTAssertEqual(StubServer.calls[before...].filter { $0.path == "/api/auth/session" }.count, 1)
    }

    func testNewPolicyClosesMemberScreensUntilItIsAccepted() async throws {
        let auth = await signedIn()
        let member = try XCTUnwrap(auth.member)
        api.consented = false
        api.failures["/inbox"] = (403, "CURRENT_POLICY_CONSENT_REQUIRED")
        do {
            let _: NoAnswer = try await member.api.get("/inbox")
            XCTFail("Not refused")
        } catch {}
        while auth.busy || auth.state.phase == .ready { await Task.yield() }
        XCTAssertEqual(auth.state.phase, .consent)
        XCTAssertTrue(auth.member === member)
        await auth.accept(adult: true, documents: documents)
        XCTAssertEqual(auth.state.phase, .ready)
    }

    func testStepsAskedForTogetherRunInOrder() async {
        let auth = await signedIn()
        async let check: Void = auth.restore()
        async let leave: Void = auth.signOut()
        _ = await (check, leave)
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut))
        XCTAssertNil(store.value)
        XCTAssertFalse(auth.busy)
    }
}
