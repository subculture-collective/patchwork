import CryptoKit
import Foundation
import Observation

struct SessionIdentity: Equatable {
    let did: String
    let handle: String?
    let expiresAt: Date
}

struct PolicyStatus: Decodable, Equatable {
    let policyVersion: String
    let requiredDocuments: [String]
    let consentRequired: Bool
}

struct AuthState: Equatable {
    enum Phase { case checking, signedOut, signingIn, consent, ready, unavailable }
    var phase: Phase
    var identity: SessionIdentity?
    var policy: PolicyStatus?
    /// Why the last step failed.
    var code: String?
}

/// Shows the provider's page and returns the address it ended on. Throws `SIGN_IN_CANCELLED` or
/// `SIGN_IN_INTERRUPTED` when there is none.
@MainActor
protocol SignInBrowser {
    func open(_ page: URL, callbackScheme: String) async throws -> URL
}

/// What the app keeps on this phone for one account, besides its session.
@MainActor
protocol AccountData {
    /// This account is signed in: delete anything that belongs to someone else.
    func keepOnly(_ did: String)
    /// The person signed out, or the account is deactivated: delete it.
    func forget()
}

/// Signs one person in and out. Steps run one after another, in the order they were asked for.
@MainActor
@Observable
final class NativeAuth {
    private(set) var state = AuthState(phase: .checking)
    private(set) var busy = false
    /// The person whose policies are accepted. Kept while their session cannot be checked.
    private(set) var member: Member?
    /// Goes up when the server refuses this person's change because Patchwork is paused.
    private(set) var pauses = 0

    private let http: PrivateHTTP
    private let api: AuthAPI
    private let store: SessionStore
    private let browser: SignInBrowser
    private let data: AccountData?
    /// The exact address in the server's `API_NATIVE_CALLBACK_URLS`.
    private let callback: String
    private let callbackScheme: String
    private let now: () -> Date
    @ObservationIgnored private var session: NativeSession?
    @ObservationIgnored private var consentKey = ""
    @ObservationIgnored private var lastStep: Task<Void, Never>?

    init(http: PrivateHTTP, store: SessionStore, browser: SignInBrowser, bundleIdentifier: String,
         data: AccountData? = nil, now: @escaping () -> Date = { Date() }) {
        self.http = http
        api = AuthAPI(http: http)
        self.store = store
        self.browser = browser
        self.data = data
        // Addresses come back with a lower-case scheme.
        callbackScheme = bundleIdentifier.lowercased() + ".oauth"
        callback = callbackScheme + "://callback"
        self.now = now
    }

    // MARK: Steps

    /// Checks the stored session, at launch and when the person asks. The server also asks the provider.
    func restore() async {
        await perform { try await $0.check(refresh: true) }
    }

    /// Checks again after the app was in the background. This does not involve the provider, because
    /// the server ends the session when the provider cannot be reached.
    func recheck() async {
        guard !busy, [.consent, .ready, .unavailable].contains(state.phase) else { return }
        await perform { try await $0.check(refresh: false) }
    }

    func signIn(handle: String) async {
        await perform { try await $0.obtainSession(handle: handle.trimmingCharacters(in: .whitespacesAndNewlines)) }
    }

    func accept(adult: Bool, documents: Set<String>) async {
        await perform { auth in
            guard let session = auth.session, let policy = auth.state.policy, auth.state.phase == .consent else { return }
            guard adult, documents == Set(policy.requiredDocuments) else {
                auth.state.code = "CURRENT_POLICY_CONSENT_REQUIRED"
                return
            }
            do {
                try await auth.api.accept(policy, token: session.token, idempotencyKey: auth.consentKey)
            } catch let failure as RequestFailure where !failure.endsSession && failure.code != "INVALID_POLICY_CONSENT" {
                // Keeps the choices, so that a retry sends the same change with the same key.
                auth.state.code = failure.code
                return
            } catch let failure as RequestFailure where failure.code == "INVALID_POLICY_CONSENT" {
                // The policies changed while they were on the screen. The check below reads the new ones.
            }
            try await auth.validate(session, refresh: false)
        }
    }

    /// Forgets the session on this phone first, whatever the server answers.
    func signOut() async {
        await perform { auth in
            let token = auth.session?.token, unreadable = auth.state.phase == .unavailable
            auth.clear()
            auth.data?.forget()
            guard let token else {
                if unreadable { auth.state.code = "LOCAL_LOGOUT_ONLY" }
                return
            }
            do { try await auth.api.revoke(token: token) } catch let failure as RequestFailure where failure.status == 401 {
                // It had already ended.
            } catch { auth.state.code = "LOCAL_LOGOUT_ONLY" }
        }
    }

    private func perform(_ step: @escaping @MainActor (NativeAuth) async throws -> Void) async {
        let previous = lastStep
        busy = true
        let task = Task {
            await previous?.value
            busy = true
            do { try await step(self) } catch { failed(error) }
            settle()
            busy = false
        }
        lastStep = task
        await task.value
    }

    // MARK: Rules

    private func obtainSession(handle: String) async throws {
        guard session == nil else { return }
        state = AuthState(phase: .signingIn)
        guard !handle.isEmpty, handle.count <= 253 else { throw RequestFailure(code: "INVALID_HANDLE") }
        // These live only in this call. When the app stops, an unfinished sign-in is gone with them.
        let verifier = try Self.random(), appState = try Self.random(), started = now()
        let challenge = Self.base64URL(Data(SHA256.hash(data: Data(verifier.utf8))))
        let page = try await api.start(handle: handle, callback: callback, state: appState, challenge: challenge)
        guard isSafe(page) else { throw RequestFailure(code: "NATIVE_HANDOFF_INVALID") }
        let answer = try await browser.open(page, callbackScheme: callbackScheme)
        guard now() < started.addingTimeInterval(600), let code = singleUseCode(in: answer, state: appState) else {
            throw RequestFailure(code: "NATIVE_HANDOFF_INVALID")
        }
        let obtained = try await api.exchange(code: code, verifier: verifier, callback: callback, state: appState)
        // Allows for a phone clock that is up to five minutes behind.
        guard now() < obtained.expiresAt, obtained.expiresAt <= now().addingTimeInterval(3600 + 300) else {
            try? await api.revoke(token: obtained.token)
            throw RequestFailure(code: "NATIVE_HANDOFF_INVALID")
        }
        do { try store.write(obtained) } catch {
            try? await api.revoke(token: obtained.token)
            throw RequestFailure(code: "SESSION_STORAGE_UNAVAILABLE")
        }
        session = obtained
        try await validate(obtained, refresh: false)
    }

    private func check(refresh: Bool) async throws {
        if session == nil {
            do { session = try store.read() } catch {
                state = AuthState(phase: .unavailable, code: "SESSION_STORAGE_UNAVAILABLE")
                return
            }
        }
        guard let session else {
            state = AuthState(phase: .signedOut)
            return
        }
        guard session.apiBase == http.baseURL.absoluteString, now() < session.expiresAt else {
            throw RequestFailure(code: "SESSION_EXPIRED", status: 401)
        }
        try await validate(session, refresh: refresh)
    }

    private func validate(_ session: NativeSession, refresh: Bool) async throws {
        let identity = try await api.identity(token: session.token, refresh: refresh)
        guard abs(identity.expiresAt.timeIntervalSince(session.expiresAt)) < 1, now() < identity.expiresAt else {
            throw RequestFailure(code: "SESSION_EXPIRED", status: 401)
        }
        data?.keepOnly(identity.did)
        let policy = try await api.policy(token: session.token)
        if policy != state.policy { consentKey = UUID().uuidString }
        state = AuthState(phase: policy.consentRequired ? .consent : .ready, identity: identity, policy: policy)
    }

    private func failed(_ error: Error) {
        let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
        // At sign-in the server says this only after the provider confirmed who it is, so the draft here is
        // this account's or the last person's. A session that only ended keeps it for the next sign-in.
        if failure.code == "ACCOUNT_DEACTIVATED" { data?.forget() }
        if session != nil, failure.endsSession {
            clear()
            state.code = failure.code == "ACCOUNT_DEACTIVATED" ? failure.code : "SESSION_EXPIRED"
        } else {
            // A session that could not be checked stays stored, but shows no account and allows nothing.
            state = AuthState(phase: session == nil ? .signedOut : .unavailable, code: failure.code)
        }
    }

    private func clear() {
        session = nil
        member = nil
        state = AuthState(phase: .signedOut)
        store.clear()
    }

    // MARK: The signed-in person

    private func settle() {
        if state.phase == .unavailable || (member != nil && member?.did == state.identity?.did) { return }
        guard state.phase == .ready, let did = state.identity?.did, let token = session?.token else {
            member = nil
            return
        }
        member = Member(did: did, api: MemberAPI(http: http, token: { [weak self] in self?.current(token) },
                                                 refused: { [weak self] in self?.refused(token) },
                                                 paused: { [weak self] in self?.pauses += 1 }),
                        startOver: { [weak self] in self?.startOver(token) })
    }

    /// Reports and blocks, while this person's session is ready.
    var safety: SafetyModel? { state.phase == .ready ? member?.safety : nil }

    /// Closes every screen of the signed-in person and what it held, without ending the session.
    private func startOver(_ token: String) {
        guard let member, session?.token == token else { return }
        self.member = Member(did: member.did, api: member.api, safety: member.safety)
    }

    /// `token` while it is still the active session, so work begun by one person never continues as the next.
    private func current(_ token: String) -> String? {
        guard let session, session.token == token, now() < session.expiresAt else { return nil }
        return token
    }

    private func refused(_ token: String) {
        Task {
            await perform { auth in
                // Several requests can be refused at once. The first check settles it for all of them.
                guard auth.session?.token == token, auth.state.phase == .ready else { return }
                try await auth.check(refresh: false)
            }
        }
    }

    // MARK: The provider's page and its answer

    private func isSafe(_ page: URL) -> Bool {
        guard page.host() != nil, page.user() == nil, page.password() == nil else { return false }
        // Only a development build has a plain loopback server, and its provider is one too.
        let development = http.baseURL.scheme == "http" && http.baseURL.host() == "127.0.0.1"
        return page.scheme == "https" || (development && page.scheme == "http" && page.host() == "127.0.0.1")
    }

    /// The single-use code, when `answer` is exactly the callback with one matching state and one code.
    private func singleUseCode(in answer: URL, state: String) -> String? {
        let parts = answer.absoluteString.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        guard parts.count == 2, parts[0] == callback else { return nil }
        let items = parts[1].split(separator: "&", omittingEmptySubsequences: false)
        guard items.count == 2, items.contains("state=\(state)"),
              let code = items.first(where: { $0.hasPrefix("code=") })?.dropFirst(5),
              code.wholeMatch(of: #/[A-Za-z0-9_-]{43}/#) != nil else { return nil }
        return String(code)
    }

    private static func random() throws -> String {
        var bytes = Data(count: 32)
        let status = bytes.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }
        guard status == errSecSuccess else { throw RequestFailure(code: "REQUEST_FAILED") }
        return base64URL(bytes)
    }

    private static func base64URL(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}
