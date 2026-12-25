import Foundation

/// The sign-in, session and policy requests in `docs/operations/native-auth-handoff.md`.
struct AuthAPI {
    let http: PrivateHTTP

    func start(handle: String, callback: String, state: String, challenge: String) async throws -> URL {
        struct Body: Encodable { let handle, redirectUri, state, codeChallenge: String }
        struct Answer: Decodable { let authorizationUrl: URL }
        let answer: Answer = try await http.call("POST", "/auth/native/start",
            body: Body(handle: handle, redirectUri: callback, state: state, codeChallenge: challenge))
        return answer.authorizationUrl
    }

    /// `code` works once, so a failed exchange is never repeated.
    func exchange(code: String, verifier: String, callback: String, state: String) async throws -> NativeSession {
        struct Body: Encodable { let code, codeVerifier, redirectUri, state: String }
        struct Answer: Decodable { let tokenType, sessionToken, expiresAt: String }
        let answer: Answer = try await http.call("POST", "/auth/native/exchange",
            body: Body(code: code, codeVerifier: verifier, redirectUri: callback, state: state))
        guard answer.tokenType == "Bearer", let expiresAt = Date(server: answer.expiresAt),
              answer.sessionToken.wholeMatch(of: #/[A-Za-z0-9_-]{32,256}/#) != nil else {
            throw RequestFailure(code: "NATIVE_HANDOFF_INVALID")
        }
        return NativeSession(token: answer.sessionToken, expiresAt: expiresAt, apiBase: http.baseURL.absoluteString)
    }

    /// Whose session this is. `refresh` also makes the server check with the sign-in provider.
    func identity(token: String, refresh: Bool) async throws -> SessionIdentity {
        struct Session: Decodable { let did, expiresAt: String; let handle, role, authenticatedAt: String? }
        struct Answer: Decodable { let session: Session }
        let answer: Answer = try await refresh ? http.call("POST", "/auth/refresh", token: token)
            : http.call("GET", "/auth/session", token: token)
        guard let expiresAt = Date(server: answer.session.expiresAt) else {
            throw RequestFailure(code: "INVALID_RESPONSE")
        }
        return SessionIdentity(did: answer.session.did, handle: answer.session.handle, expiresAt: expiresAt,
                               role: answer.session.role,
                               signedInAt: answer.session.authenticatedAt.flatMap(Date.init(server:)))
    }

    func policy(token: String) async throws -> PolicyStatus {
        try await http.call("GET", "/account/onboarding", token: token)
    }

    func accept(_ policy: PolicyStatus, token: String, idempotencyKey: String) async throws {
        struct Body: Encodable { let policyVersion: String; let asserted18OrOlder: Bool; let acceptedDocuments: [String] }
        let _: NoAnswer = try await http.call("POST", "/account/consent", token: token, idempotencyKey: idempotencyKey,
            body: Body(policyVersion: policy.policyVersion, asserted18OrOlder: true, acceptedDocuments: policy.requiredDocuments))
    }

    func revoke(token: String) async throws {
        let _: NoAnswer = try await http.call("DELETE", "/auth/session", token: token)
    }
}

extension Date {
    /// A time as the server writes it, for example `2026-11-16T13:00:00.000Z`.
    init?(server text: String) {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        guard let date = formatter.date(from: text) else { return nil }
        self = date
    }
}
