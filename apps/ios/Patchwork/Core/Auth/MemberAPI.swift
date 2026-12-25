import Foundation

/// The signed-in person. Give a member screen this object and `.id(ObjectIdentifier(member))`, so
/// that everything it loaded or holds goes away when someone else signs in.
@MainActor
final class Member {
    let did: String
    let api: MemberAPI
    /// Outlives this object when a block clears the member's screens.
    let safety: SafetyModel
    /// The one exact-location exchange there can be. It ends when this object is replaced.
    let location: LocationSharing
    let unread = UnreadCount()

    /// `startOver` replaces this object with a new one for the same session.
    init(did: String, api: MemberAPI, safety: SafetyModel? = nil, location: LocationSharing? = nil,
         startOver: @escaping () -> Void = {}) {
        self.did = did
        self.api = api
        self.safety = safety ?? SafetyModel(api: SafetyAPI(api: api), did: did, startOver: startOver)
        self.location = location ?? LocationSharing()
    }
}

/// Requests made as one signed-in person, for every member screen. They throw `RequestFailure`, or
/// `CancellationError` when the screen closed.
struct MemberAPI {
    let http: PrivateHTTP
    /// This person's session, or nil once it ended. It is never the next person's.
    let token: @MainActor () -> String?
    /// The server refused the session, so the app checks who is signed in.
    let refused: @MainActor () -> Void
    /// The server refused a change because Patchwork is paused.
    var paused: @MainActor () -> Void = {}

    func get<Answer: Decodable>(_ path: String, query: [URLQueryItem] = []) async throws -> Answer {
        try await call { try await http.call("GET", path, query: query, token: $0) }
    }

    /// Makes a change. Use the same key when retrying the same change, so the server applies it once.
    func send<Answer: Decodable>(_ method: String, _ path: String, body: some Encodable,
                                 idempotencyKey: String) async throws -> Answer {
        try await call { try await http.call(method, path, token: $0, idempotencyKey: idempotencyKey, body: body) }
    }

    /// Sends a file as the whole body.
    func upload<Answer: Decodable>(_ path: String, file: Data, headers: [String: String]) async throws -> Answer {
        try await call { try await http.upload(path, file: file, headers: headers, token: $0) }
    }

    /// The bytes of a private file or an account's export, exactly as the server sent them.
    func download(_ path: String, query: [URLQueryItem] = []) async throws -> Data {
        try await call { try await http.download(path, query: query, token: $0) }
    }

    /// Verified handles of these accounts. An account without one is left out.
    func handles(of dids: [String]) async throws -> [String: String] {
        struct Answer: Decodable { let handles: [String: String] }
        let wanted = Set(dids).sorted()
        var found: [String: String] = [:]
        // The server takes at most 50 at a time.
        for start in stride(from: 0, to: wanted.count, by: 50) {
            let batch = wanted[start..<min(start + 50, wanted.count)].joined(separator: ",")
            let answer: Answer = try await get("/identity/handles", query: [URLQueryItem(name: "dids", value: batch)])
            found.merge(answer.handles) { $1 }
        }
        return found
    }

    /// The same requests with the session there is now, for one that has to leave while the person signs out.
    @MainActor func withPresentSession() -> MemberAPI {
        let token = token()
        return MemberAPI(http: http, token: { token }, refused: {})
    }

    private func call<Answer>(_ request: (String) async throws -> Answer) async throws -> Answer {
        do {
            guard let token = await self.token() else { throw RequestFailure(code: "SESSION_EXPIRED", status: 401) }
            return try await request(token)
        } catch let failure as RequestFailure {
            // Pausing needs a recent sign-in. The session itself still works.
            let signInTooOld = failure.code == ModerationAPI.signInTooOld
            if (failure.status == 401 && !signInTooOld) || ["ACCOUNT_DEACTIVATED", "CURRENT_POLICY_CONSENT_REQUIRED"].contains(failure.code) {
                await refused()
            }
            if failure.code == "MAINTENANCE_MODE_ACTIVE" { await paused() }
            throw failure
        }
    }
}
