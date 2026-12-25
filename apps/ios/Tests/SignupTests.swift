import XCTest
@testable import PatchworkCore

@MainActor
final class SignupTests: XCTestCase {
    private let suite = "SignupTests"
    private var defaults: UserDefaults!
    private let handle = "maple-street.subcult.tv"
    private let canaries = ["canary-password-7", "canary-email@example.test", "canary-invite-abcde"]
    private let refusals = ["HANDLE_ALREADY_EXISTS", "INVALID_INVITE_CODE"]

    override func setUp() async throws {
        defaults = UserDefaults(suiteName: suite)
        defaults.removePersistentDomain(forName: suite)
        StubServer.calls = []
        answer(201, try StubServer.fixture("signup-created"))
    }

    override func tearDown() async throws { defaults.removePersistentDomain(forName: suite) }

    private func answer(_ status: Int, _ body: String) { StubServer.answer = { _ in (status, body) } }

    private func refuse(_ status: Int, _ code: String) {
        answer(status, #"{"error":{"code":"\#(code)","message":"private diagnostic"}}"#)
    }

    private func api(_ base: String = "https://api.example.test/api") -> SignupAPI {
        let configuration = PrivateHTTP.configuration
        configuration.protocolClasses = [StubServer.self]
        return SignupAPI(baseURL: URL(string: base)!, configuration: configuration)
    }

    private func signup() -> Signup { Signup(api: api(), defaults: defaults) }

    private var filled: SignupForm {
        SignupForm(label: "maple-street", email: " \(canaries[1]) ", password: canaries[0], repeated: canaries[0],
                   invite: canaries[2], documents: true, adult: true)
    }

    private func object(_ fixture: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(fixture).utf8)) as? [String: Any])
    }

    /// The shared request fixture as this app would send it.
    private func request(_ fixture: String) throws -> SignupRequest {
        let body = try object(fixture)
        let link = (body["inviteToken"] as? String).map { "https://patchwork.example.test/signup?invite=\($0)" }
        return SignupRequest(handle: try XCTUnwrap(body["handle"] as? String), email: try XCTUnwrap(body["email"] as? String),
                             password: try XCTUnwrap(body["password"] as? String),
                             invite: try XCTUnwrap(Invite(try XCTUnwrap(link ?? body["inviteCode"] as? String))))
    }

    // MARK: The form

    func testTheFormAllowsOnlyWhatTheServerAccepts() {
        XCTAssertTrue(filled.isComplete)
        let long = String(repeating: "p", count: 257)
        let changes: [(inout SignupForm) -> Void] = [
            { $0.label = "ab" }, { $0.label = "-ab" }, { $0.label = "ab-" }, { $0.label = String(repeating: "a", count: 19) },
            { $0.email = "neighbor" }, { $0.email = "a b@example.test" }, { $0.email = String(repeating: "a", count: 250) + "@b.test" },
            { $0.password = "short"; $0.repeated = "short" }, { $0.password = long; $0.repeated = long },
            { $0.repeated = "different" }, { $0.invite = " " }, { $0.documents = false }, { $0.adult = false }
        ]
        for (index, change) in changes.enumerated() {
            var form = filled
            change(&form)
            XCTAssertFalse(form.isComplete, "\(index)")
        }
        for (typed, label) in [(" Maple-Street.!", "maple-street"), ("maple-street.subcult.tv", "maple-street"),
                               ("mäple٣_1", "mple1"), (String(repeating: "a", count: 40), String(repeating: "a", count: 18))] {
            XCTAssertEqual(SignupForm.label(from: typed), label)
        }
    }

    func testOnlyALinkIsReadAsAnInvitationToken() {
        let token = String(repeating: "i", count: 43), page = "https://patchwork.example.test/signup"
        for link in ["\(page)?invite=\(token)", " patchwork.example.test/signup?returnTo=%2Fmap&invite=\(token)#top "] {
            XCTAssertEqual(Invite(link), .token(token))
        }
        for code in ["example-test-abcde-fghij", token] { XCTAssertEqual(Invite(" \(code) "), .code(code)) }
        for bad in ["", "  ", page, "\(page)?invite=short", "\(page)?invite=\(token)x", String(repeating: "c", count: 129)] {
            XCTAssertNil(Invite(bad))
        }
    }

    // MARK: The request

    func testTheRequestHoldsExactlyTheSharedFieldsAndNoBrowserHeader() async throws {
        for fixture in ["signup-request-code", "signup-request-invitation"] {
            let result = await api().create(try request(fixture))
            XCTAssertEqual(result, .created)
            let sent = try XCTUnwrap(StubServer.calls.last)
            XCTAssertEqual("\(sent.method) \(sent.path)", "POST /api/auth/signup")
            XCTAssertEqual(sent.body as NSDictionary, try object(fixture) as NSDictionary)
            // The server refuses an app request that carries any of these.
            for name in sent.headers.keys.map({ $0.lowercased() }) {
                XCTAssertFalse(["origin", "cookie", "referer", "authorization"].contains(name) || name.hasPrefix("sec-"), name)
            }
        }
        let policy = try object("native-auth-policy")
        XCTAssertEqual(policy["policyVersion"] as? String, SignupAPI.policyVersion)
        XCTAssertEqual(policy["requiredDocuments"] as? [String], SignupAPI.policyDocuments)
    }

    func testEveryServerErrorIsARefusalWithItsOwnTextOrAnOpenQuestion() async throws {
        struct Refusal: Decodable { let code: String; let status: Int; let accountMayExist: Bool }
        let errors = try JSONDecoder().decode([Refusal].self, from: Data(StubServer.fixture("signup-errors").utf8))
        XCTAssertGreaterThanOrEqual(errors.count, 20)
        for error in errors + [Refusal(code: "MAINTENANCE_MODE_ACTIVE", status: 503, accountMayExist: false)] {
            refuse(error.status, error.code)
            let result = await api().create(try request("signup-request-code"))
            XCTAssertEqual(result, error.accountMayExist ? .unknown : .refused(error.code), error.code)
            if !error.accountMayExist {
                XCTAssertNotEqual(SignupProblem(code: error.code, handle: handle, unanswered: nil), .failed, error.code)
            }
        }
        XCTAssertEqual(SignupProblem(code: "A_FUTURE_CODE", handle: handle, unanswered: nil), .failed)
    }

    func testALostOrUnreadableAnswerClaimsNothingAndIsNotSentAgain() async throws {
        let account = try request("signup-request-code")
        let answers: [(Int, String)] = [
            (502, "<html>Bad gateway</html>"), (503, "{}"), (201, "not JSON"), (200, "{}"), (201, #"{"did":"did:plc:fixture"}"#),
            (201, #"{"did":"did:plc:fixture","handle":"other.subcult.tv"}"#), (201, #"{"did":"","handle":"\#(handle)"}"#)
        ]
        for (index, (status, body)) in answers.enumerated() {
            answer(status, body)
            let result = await api().create(account)
            XCTAssertEqual(result, .unknown, "\(index)")
        }
        for code in [URLError.Code.networkConnectionLost, .timedOut, .cannotParseResponse, .cancelled] {
            StubServer.answer = { _ in throw URLError(code) }
            let result = await api().create(account)
            XCTAssertEqual(result, .unknown, "\(code)")
        }
        XCTAssertEqual(StubServer.calls.count, answers.count + 4)
    }

    func testNothingIsCreatedWhenTheRequestNeverLeftOrWasRefused() async throws {
        let account = try request("signup-request-code")
        for code in [URLError.Code.notConnectedToInternet, .cannotConnectToHost, .cannotFindHost] {
            StubServer.answer = { _ in throw URLError(code) }
            let result = await api().create(account)
            XCTAssertEqual(result, .refused("OFFLINE"), "\(code)")
        }
        let before = StubServer.calls.count
        for base in ["http://api.example.test", "http://192.0.2.7:4000", "ftp://127.0.0.2"] {
            let result = await api(base).create(account)
            XCTAssertEqual(result, .refused("INSECURE_API"), base)
        }
        XCTAssertEqual(StubServer.calls.count, before)
        answer(403, "<html>Blocked</html>")
        let result = await api().create(account)
        XCTAssertEqual(result, .refused(""))
    }

    func testThePasswordDoesNotFollowARedirect() async throws {
        answer(302, "https://other.example.test/signup")
        let result = await api().create(try request("signup-request-code"))
        XCTAssertEqual(result, .refused(""))
        XCTAssertEqual(StubServer.calls.count, 1)
    }

    // MARK: The steps

    func testACreatedAccountCanOnlyContinueToSignIn() async {
        let signup = signup()
        signup.open()
        XCTAssertTrue(signup.isOpen)
        signup.form = filled
        let created = await signup.submit()
        XCTAssertEqual(created, handle)
        XCTAssertEqual(signup.step, .account)
        XCTAssertTrue(signup.certain)
        XCTAssertFalse(signup.isOpen)
        XCTAssertEqual(signup.form, SignupForm())

        // Signing in failed or was interrupted. The account cannot be created again, also not after a relaunch.
        for signup in [signup, self.signup()] {
            signup.tryAgain()
            signup.open()
            signup.isOpen = false
            signup.form = filled
            let again = await signup.submit()
            XCTAssertNil(again)
            XCTAssertEqual(signup.step, .account)
            XCTAssertEqual(signup.handle, handle)
            XCTAssertTrue(signup.certain)
        }
        XCTAssertEqual(StubServer.calls.count, 1)

        signup.close()
        XCTAssertNil(signup.handle)
        XCTAssertEqual(self.signup().step, .closed)
    }

    func testALostAnswerOffersSignInOrANewAttemptAndExplainsTheNextRefusal() async {
        StubServer.answer = { _ in throw URLError(.networkConnectionLost) }
        let signup = signup()
        signup.open()
        signup.form = filled
        let created = await signup.submit()
        XCTAssertNil(created, "It must not sign in by itself")
        XCTAssertEqual(signup.problem, .lost)
        XCTAssertEqual(signup.handle, handle)
        XCTAssertFalse(signup.certain)
        XCTAssertTrue(signup.isOpen)
        XCTAssertEqual(self.signup().step, .closed, "An unconfirmed handle is not stored")

        // Going back does not hide that the account may exist.
        signup.isOpen = false
        XCTAssertEqual(signup.step, .account)
        XCTAssertEqual(signup.handle, handle)
        signup.tryAgain()
        XCTAssertTrue(signup.isOpen)
        XCTAssertNil(signup.problem)
        XCTAssertEqual(signup.form.label, "maple-street")
        for (code, problem) in zip(refusals, [SignupProblem.takenMaybeYours, .codeMaybeUsed]) {
            refuse(400, code)
            signup.form = filled
            _ = await signup.submit()
            XCTAssertEqual(signup.problem, problem)
            XCTAssertEqual(signup.handle, handle)
        }
        XCTAssertEqual(SignupProblem(code: refusals[0], handle: "oak.subcult.tv", unanswered: handle), .taken)
        XCTAssertEqual(SignupProblem(code: refusals[1], handle: handle, unanswered: nil), .invalidCode)
    }

    func testLeavingTheFormForgetsItAndAnAnswerOpensItAgain() async {
        let signup = signup()
        signup.open()
        signup.form = filled
        signup.isOpen = false
        XCTAssertEqual(signup.step, .closed)
        XCTAssertEqual(signup.form, SignupForm())

        signup.open()
        signup.form = filled
        StubServer.answer = { _ in
            // Tapping the tab closes the screen even while the request is under way.
            signup.isOpen = false
            XCTAssertEqual(signup.step, .sending)
            return (429, #"{"error":{"code":"RATE_LIMITED","message":"Fixture"}}"#)
        }
        _ = await signup.submit()
        XCTAssertTrue(signup.isOpen)
        XCTAssertEqual(signup.problem, .rateLimited)
    }

    // MARK: Private values

    func testEveryAttemptEmptiesThePasswordFields() async {
        let signup = signup()
        signup.open()
        let attempts: [(SignupProblem, (inout SignupForm) -> Void)] = [
            (.invalid, { $0.repeated = "different" }),
            (.invalidLink, { $0.invite = "https://patchwork.example.test/signup?invite=short" }),
            (.invalidPassword, { _ in })
        ]
        for (problem, change) in attempts {
            refuse(400, "INVALID_PASSWORD")
            signup.form = filled
            change(&signup.form)
            _ = await signup.submit()
            XCTAssertEqual(signup.problem, problem)
            XCTAssertEqual(signup.form.password + signup.form.repeated, "")
            XCTAssertEqual(signup.form.label, "maple-street")
        }
        StubServer.answer = { _ in
            XCTAssertEqual(signup.form.password + signup.form.repeated, "", "Kept in the form while sending")
            return (400, "{}")
        }
        signup.form = filled
        _ = await signup.submit()
        XCTAssertEqual(StubServer.calls.count, 2)
    }

    func testNothingTypedIsStoredOrPrinted() async throws {
        let signup = signup()
        signup.open()
        signup.form = filled
        var printed = "\(filled) \(String(reflecting: filled)) \(Invite(canaries[2])!) "
        dump(signup, to: &printed)
        dump(SignupRequest(handle: handle, email: canaries[1], password: canaries[0], invite: .code(canaries[2])), to: &printed)
        for (status, code) in [(503, "PDS_UNAVAILABLE"), (400, "PDS_SIGNUP_FAILED")] {
            refuse(status, code)
            signup.form = filled
            _ = await signup.submit()
            assertClean("\(defaults.persistentDomain(forName: suite) ?? [:])")
            dump(signup, to: &printed)
        }
        answer(201, try StubServer.fixture("signup-created"))
        signup.form = filled
        _ = await signup.submit()
        dump(signup, to: &printed)
        assertClean(printed)
        XCTAssertEqual(defaults.persistentDomain(forName: suite) as? [String: String], [Signup.storageKey: handle])
        // Otherwise the checks above would prove nothing.
        XCTAssertEqual(StubServer.calls.last?.body["password"] as? String, canaries[0])
    }

    private func assertClean(_ text: String, line: UInt = #line) {
        for canary in canaries { XCTAssertFalse(text.contains(canary), "Holds a private value", line: line) }
    }
}
