import Security
import XCTest
@testable import PatchworkCore

private let person = "did:plc:fixture"
private let canary = "FICTIONAL-CANARY-302"

/// The export and the closure of an account, with the app's real stores on throwaway places.
@MainActor
final class AccountPrivacyTests: XCTestCase {
    private var root: URL!
    private var defaults: UserDefaults!
    private var keychain: Data?
    private var drafts: PostDraftStore!
    private var exported: AccountExportFile!
    private var listings: DiscoveryCache!
    /// What the server answers to a path, when it is not the usual answer.
    private var answers: [String: (Int, String)] = [:]
    /// Paths whose answers get lost on the way.
    private var lost: Set<String> = []
    private var did = person
    private var token = String(repeating: "s", count: 43)
    private var state = ""
    private var draft: PostingDraft {
        var draft = PostingDraft()
        draft.title = canary
        return draft
    }
    private let suite = "AccountPrivacyTests"
    private let time = Date(server: "2026-11-16T12:00:00.000Z")!

    override func setUp() async throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defaults = UserDefaults(suiteName: suite)
        defaults.removePersistentDomain(forName: suite)
        drafts = PostDraftStore(file: ProtectedFile(directory: root.appendingPathComponent("draft")), now: { [time] in time })
        exported = AccountExportFile(file: exportPlace())
        listings = DiscoveryCache(directory: root.appendingPathComponent("lists"), now: { [time] in time })
        StubServer.calls = []
        StubServer.answer = { [unowned self] in try self.respond(to: $0) }
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: root)
        defaults.removePersistentDomain(forName: suite)
    }

    // MARK: Export

    func testTheExportIsAProtectedFileOnlyWhileItIsShared() async throws {
        var options: Data.WritingOptions = []
        exported = AccountExportFile(file: exportPlace(FileCalls(write: {
            options = $2
            try $0.write(to: $1, options: .atomic)
        })))
        let auth = await signedIn()
        let model = try screen(auth)
        await model.export()
        let file = try XCTUnwrap(model.sharing)
        XCTAssertEqual(file.lastPathComponent, "patchwork-account-export.json")
        XCTAssertEqual(try String(contentsOf: file, encoding: .utf8), try export())
        XCTAssertTrue(options.contains(.completeFileProtection))
        let folder = try file.deletingLastPathComponent().resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(folder.isExcludedFromBackup, true)
        XCTAssertNil(model.exportMessage)

        model.endSharing()
        XCTAssertNil(model.sharing)
        XCTAssertEqual(model.exportMessage, "privacy.exportEnded")
        XCTAssertFalse(exists(file))

        await model.export()
        model.endSharing(failed: true)
        XCTAssertEqual(model.exportMessage, "privacy.exportNotShared")
        XCTAssertFalse(exists(file))

        await model.export()
        model.closed()
        XCTAssertFalse(exists(file))
    }

    func testTheExportIsDeletedWhateverEndsTheSessionAndAtTheNextStart() async throws {
        let place = exportPlace().file
        for end in ["sign-out", "ended session", "next start"] {
            answers = [:]
            let auth = await signedIn()
            let model = try screen(auth)
            await model.export()
            XCTAssertTrue(exists(place), end)
            switch end {
            case "sign-out": await auth.signOut()
            case "ended session":
                answers["/auth/session"] = refusal(401, "SESSION_EXPIRED")
                await auth.recheck()
            // As `PatchworkApp` does, with an object that does not know about the file.
            default: AccountExportFile(file: exportPlace()).remove()
            }
            XCTAssertFalse(exists(place), end)
            await auth.signOut()
        }
        // Left by someone else, for example when the phone refused to delete it before.
        _ = try exported.write(Data(canary.utf8), for: "did:plc:other")
        exported.keepOnly(person)
        XCTAssertFalse(exists(place))
    }

    func testAnExportThatNobodyWaitsForIsNotWritten() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        let usual = StubServer.answer
        StubServer.answer = { call in
            if call.path == "/api/account/export" { await MainActor.run { model.closed() } }
            return try await usual(call)
        }
        await model.export()
        XCTAssertNil(model.sharing)
        XCTAssertEqual(model.exportMessage, "privacy.exportInterrupted")
        XCTAssertFalse(exists(exportPlace().file))
    }

    func testEachFailedExportHasItsOwnMessageAndLeavesNoFile() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        let other = try StubServer.fixture("account-export")
        let failures: [(String, (Int, String))] = [
            ("member.maintenance", (503, try StubServer.fixture("error-maintenance"))),
            ("privacy.exportFailed", (502, "<html>\(canary)</html>")),
            ("privacy.exportIncomplete", (200, "<html>\(canary)</html>")),
            ("privacy.exportIncomplete", (200, String(try export().dropLast(20)))),
            // Another person's data.
            ("privacy.exportIncomplete", (200, other))
        ]
        for (message, answer) in failures {
            answers["/account/export"] = answer
            await model.export()
            XCTAssertEqual(model.exportMessage, message)
            XCTAssertNil(model.sharing)
        }
        lost = ["/account/export"]
        await model.export()
        XCTAssertEqual(model.exportMessage, "member.offline")
        lost = []
        answers["/account/export"] = refusal(401, "SESSION_EXPIRED")
        await model.export()
        XCTAssertEqual(model.exportMessage, "auth.expired")
        XCTAssertFalse(exists(exportPlace().file))
        XCTAssertNil(model.work)
    }

    func testAPhoneThatRefusesTheFileIsNotCalledAServerFailure() async throws {
        exported = AccountExportFile(file: exportPlace(FileCalls(write: { _, _, _ in throw CocoaError(.fileWriteNoPermission) })))
        let auth = await signedIn()
        let model = try screen(auth)
        await model.export()
        XCTAssertNil(model.sharing)
        XCTAssertEqual(model.exportMessage, "privacy.exportNotPrepared")
        XCTAssertFalse(exists(exportPlace().directory))
    }

    // MARK: Closing

    func testDeletionNeedsItsOwnConsentAndEachChoiceSendsItsOwnRequest() async throws {
        for choice in CloseAccount.allCases {
            let auth = await signedIn()
            let model = try screen(auth)
            await model.confirm()
            model.choose(choice)
            if choice == .delete { await model.confirm() }
            XCTAssertEqual(closures(), [], "Nothing is sent before the person confirms")
            model.understood = true
            await model.confirm()
            let sent = try XCTUnwrap(StubServer.calls.first { $0.method == "POST" && $0.path == path(choice) })
            XCTAssertNotNil(sent.headers["Idempotency-Key"])
            XCTAssertEqual(sent.body["confirmDeletion"] as? Bool, choice == .delete ? true : nil)
            XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: choice.notice))
            StubServer.calls = []
        }
    }

    func testChangingTheChoiceTakesTheConsentBack() async throws {
        let model = try screen(await signedIn())
        model.choose(.delete)
        model.understood = true
        model.choose(nil)
        model.choose(.delete)
        XCTAssertFalse(model.understood)
        await model.confirm()
        XCTAssertEqual(closures(), [])
    }

    /// Each place the app writes private data to holds a canary first, and nothing afterwards.
    func testNothingPrivateStaysAfterAClosureASignOutOrAnotherPersonsSignIn() async throws {
        for ending in ["deactivated", "deleted", "sign-out", "another person", "closed elsewhere"] {
            answers = [:]
            did = person
            token = canary + String(repeating: "s", count: 43 - canary.count)
            let auth = await signedIn()
            let member = try XCTUnwrap(auth.member)
            let model = try screen(auth)
            XCTAssertTrue(drafts.save(draft, for: person))
            let page = PublicPage(listings: [PublicListing(id: "one", title: canary)], page: 1, total: 1,
                                  hasNextPage: false, fetchedAt: time, projectedAt: nil)
            listings.write(page, for: URL(string: "https://api.example.test/one")!)
            answers["/account/export"] = (200, try export().replacingOccurrences(of: "Fictional soup request", with: canary))
            await model.export()
            XCTAssertEqual(try leftovers(), ["draft", "export", "keychain", "lists"], ending)

            switch ending {
            case "deactivated", "deleted":
                model.choose(ending == "deleted" ? .delete : .deactivate)
                model.understood = true
                await model.confirm()
            case "sign-out": await auth.signOut()
            case "closed elsewhere":
                answers["/auth/session"] = refusal(403, "ACCOUNT_DEACTIVATED")
                await auth.recheck()
            default:
                // The session only ended, so the draft waits. Then someone else signs in.
                answers["/auth/session"] = refusal(401, "SESSION_EXPIRED")
                await auth.recheck()
                XCTAssertEqual(try leftovers(), ["draft", "lists"])
                answers = [:]
                did = "did:plc:other"
                token = String(repeating: "t", count: 43)
                await auth.signIn(handle: "other.example.test")
                XCTAssertEqual(auth.member?.did, "did:plc:other")
            }
            XCTAssertEqual(try leftovers(), [], ending)
            XCTAssertFalse(auth.member === member, ending)
            XCTAssertNil(member.api.token(), ending)
            await auth.signOut()
        }
    }

    func testARefusalSaysWhyAndKeepsTheAccountOpen() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        let refusals = try JSONSerialization.jsonObject(
            with: Data(StubServer.fixture("account-closure-refusals").utf8)) as? [String: [String: Any]]
        let messages: [(String, String?)] = [("confirmationMissing", "member.failed"), ("keyReused", "member.failed"),
                                             ("signInNotRecent", nil)]
        for (name, message) in messages {
            let refused = try XCTUnwrap(refusals?[name])
            let code = try XCTUnwrap(refused["code"] as? String)
            answers["/account/delete"] = refusal(try XCTUnwrap(refused["status"] as? Int), code)
            model.choose(.delete)
            model.understood = true
            await model.confirm()
            XCTAssertEqual(model.step, .refused(code), name)
            XCTAssertEqual(model.refusalMessage, message, name)
            XCTAssertNil(try stored()?.closing, name)
        }
        answers["/account/delete"] = (503, try StubServer.fixture("error-maintenance"))
        await model.confirm()
        XCTAssertEqual(model.refusalMessage, "member.maintenance")
        await settled(auth)
        XCTAssertEqual(auth.state.phase, .ready)
    }

    func testSigningInAgainToDeleteKeepsTheDraft() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        XCTAssertTrue(drafts.save(draft, for: person))
        await model.signInAgain()
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "SIGN_IN_AGAIN"))
        XCTAssertNil(try stored())
        XCTAssertEqual(drafts.load(person), .found(draft))
    }

    func testAnUnclearAnswerClaimsNeitherSuccessNorFailure() async throws {
        let unclear: [(Int, String)?] = [nil, (200, "{}"), (200, #"{"status":"new"}"#), (200, "<html>"), (502, "<html>"),
                                         refusal(500, "INTERNAL_ERROR"), (404, "<html>")]
        for (index, answer) in unclear.enumerated() {
            (answers, lost) = ([:], [])
            let auth = await signedIn()
            let model = try screen(auth)
            if let answer { answers["/account/deactivate"] = answer } else { lost = ["/account/deactivate"] }
            model.choose(.deactivate)
            await model.confirm()
            XCTAssertEqual(model.step, .unknown, "\(index)")
            XCTAssertEqual(auth.state.phase, .ready, "\(index)")
            XCTAssertEqual(try stored()?.closing, true, "\(index)")
            await auth.signOut()
        }
    }

    func testALostAnswerRepeatsTheSameRequestAndCannotBeSwapped() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        lost = ["/account/delete"]
        model.choose(.delete)
        model.understood = true
        await model.confirm()
        model.choose(nil)
        model.choose(.deactivate)
        XCTAssertEqual(model.choice, .delete)
        lost = []
        await model.confirm()
        XCTAssertEqual(auth.state.code, CloseAccount.delete.notice)
        let keys = StubServer.calls.filter { $0.path == path(.delete) }.map { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 2)
        XCTAssertEqual(Set(keys).count, 1)
        XCTAssertEqual(closures(), [path(.delete), path(.delete)])
    }

    func testCheckingAfterALostAnswerFindsOutWhetherTheAccountIsOpen() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        XCTAssertTrue(drafts.save(draft, for: person))
        lost = ["/account/deactivate"]
        model.choose(.deactivate)
        await model.confirm()
        await model.check()
        XCTAssertEqual(model.step, .stillOpen)
        XCTAssertNil(try stored()?.closing)
        XCTAssertEqual(drafts.load(person), .found(draft))

        await model.confirm()
        answers["/auth/session"] = refusal(401, "SESSION_EXPIRED")
        await model.check()
        XCTAssertNotEqual(model.step, .stillOpen)
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "CLOSURE_UNCONFIRMED"))
        XCTAssertEqual(try leftovers(), [])
    }

    func testAnAppThatStoppedBeforeTheAnswerStillCleansUp() async throws {
        let first = await signedIn()
        let model = try screen(first)
        XCTAssertTrue(drafts.save(draft, for: person))
        lost = ["/account/delete"]
        model.choose(.delete)
        model.understood = true
        await model.confirm()

        // Without a connection nothing is known, so nothing is deleted.
        lost = ["/auth/refresh"]
        let offline = app()
        await offline.restore()
        XCTAssertEqual(offline.state, AuthState(phase: .unavailable, code: "CLOSURE_UNCONFIRMED"))
        XCTAssertEqual(drafts.load(person), .found(draft))

        lost = []
        answers["/auth/refresh"] = refusal(401, "SESSION_EXPIRED")
        let relaunched = app()
        await relaunched.restore()
        XCTAssertEqual(relaunched.state, AuthState(phase: .signedOut, code: "CLOSURE_UNCONFIRMED"))
        XCTAssertEqual(try leftovers(), [])
        XCTAssertNil(keychain)
    }

    func testASessionThatEndedBeforeTheRequestClosedNothing() async throws {
        let auth = await signedIn()
        let model = try screen(auth)
        XCTAssertTrue(drafts.save(draft, for: person))
        for path in ["/account/deactivate", "/auth/session"] { answers[path] = refusal(401, "SESSION_EXPIRED") }
        model.choose(.deactivate)
        await model.confirm()
        await settled(auth)
        XCTAssertEqual(auth.state, AuthState(phase: .signedOut, code: "SESSION_EXPIRED"))
        XCTAssertEqual(drafts.load(person), .found(draft))
    }

    // MARK: Steps

    private func exportPlace(_ calls: FileCalls = FileCalls()) -> ProtectedFile {
        ProtectedFile(directory: root.appendingPathComponent("export"), name: "patchwork-account-export.json", calls: calls)
    }

    private func app() -> NativeAuth {
        let store = KeychainSessionStore(keychain: Keychain(
            add: { [unowned self] in self.keychain = $0[kSecValueData] as? Data; return errSecSuccess },
            delete: { [unowned self] _ in self.keychain = nil; return errSecSuccess },
            copy: { [unowned self] _ in (self.keychain == nil ? errSecItemNotFound : errSecSuccess, self.keychain) }), defaults: defaults)
        return NativeAuth(http: StubServer.http(), store: store, browser: Provider { [unowned self] in self.state },
                          bundleIdentifier: "org.example.patchwork.shell.Development",
                          data: [drafts, exported, SavedListings(cache: listings)], now: { [time] in time })
    }

    private func signedIn() async -> NativeAuth {
        let auth = app()
        await auth.signIn(handle: "member.example.test")
        XCTAssertEqual(auth.state.phase, .ready)
        return auth
    }

    private func screen(_ auth: NativeAuth) throws -> AccountPrivacyModel {
        let model = AccountPrivacyModel(member: try XCTUnwrap(auth.member), auth: auth, file: exported)
        model.opened()
        return model
    }

    /// Waits for the session check that a refused request starts.
    private func settled(_ auth: NativeAuth) async {
        for _ in 0..<50 { await Task.yield() }
        while auth.busy { await Task.yield() }
    }

    private func respond(to call: StubServer.Call) throws -> (Int, String) {
        let path = String(call.path.dropFirst(4))
        if lost.contains(path) { throw URLError(.networkConnectionLost) }
        if call.method != "DELETE", let answer = answers[path] { return answer }
        switch path {
        case "/auth/native/start":
            state = call.body["state"] as? String ?? ""
            return (200, #"{"authorizationUrl":"https://provider.example.test/authorize"}"#)
        case "/auth/native/exchange":
            return (200, try StubServer.fixture("native-auth-session")
                .replacingOccurrences(of: String(repeating: "s", count: 43), with: token))
        case "/auth/session" where call.method == "DELETE": return (200, #"{"deleted":true}"#)
        case "/auth/session", "/auth/refresh":
            return (200, try StubServer.fixture("native-auth-current").replacingOccurrences(of: person, with: did))
        case "/account/onboarding":
            return (200, try StubServer.fixture("native-auth-policy").replacingOccurrences(of: "true", with: "false"))
        case "/account/export": return (200, try export())
        case "/account/deactivate", "/account/delete": return (200, try StubServer.fixture("account-closed"))
        default:
            XCTFail("Unexpected request: \(path)")
            return (404, "{}")
        }
    }

    private func export() throws -> String {
        try StubServer.fixture("account-export").replacingOccurrences(of: "did:plc:fictional-export", with: person)
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, String) {
        (status, #"{"error":{"code":"\#(code)","message":"\#(canary)"}}"#)
    }

    private func path(_ choice: CloseAccount) -> String { choice == .delete ? "/api/account/delete" : "/api/account/deactivate" }
    private func closures() -> [String] {
        StubServer.calls.map(\.path).filter { $0 == path(.delete) || $0 == path(.deactivate) }
    }

    private func exists(_ url: URL) -> Bool { FileManager.default.fileExists(atPath: url.path) }
    private func stored() throws -> NativeSession? { try keychain.map { try JSONDecoder().decode(NativeSession.self, from: $0) } }

    /// The places that still hold the canary.
    private func leftovers() throws -> Set<String> {
        var found: Set<String> = []
        let files = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil)?.compactMap { $0 as? URL } ?? []
        for file in files where (try? String(contentsOf: file, encoding: .utf8))?.contains(canary) == true {
            found.insert(file.deletingLastPathComponent().lastPathComponent)
        }
        if keychain.map({ String(decoding: $0, as: UTF8.self) })?.contains(canary) == true { found.insert("keychain") }
        if String(describing: defaults.persistentDomain(forName: suite)).contains(canary) { found.insert("defaults") }
        return found
    }
}

/// A provider that always approves.
@MainActor
private struct Provider: SignInBrowser {
    let state: () -> String
    func open(_ page: URL, callbackScheme: String) async throws -> URL {
        URL(string: "\(callbackScheme)://callback?code=\(String(repeating: "c", count: 43))&state=\(state())")!
    }
}
