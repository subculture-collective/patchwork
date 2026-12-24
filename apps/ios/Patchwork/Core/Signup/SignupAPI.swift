import Foundation

struct SignupRequest: Redacted {
    let handle, email, password: String
    let invite: Invite
}

enum SignupResult: Equatable {
    case created
    /// The server or this app refused, so this attempt created nothing.
    case refused(String)
    /// The request went out and no reliable answer came back. The account may exist.
    case unknown
}

/// `POST /auth/signup`, as `packages/mobile-contracts/README.md` describes it.
struct SignupAPI {
    /// What this version of the app asks people to accept. SignupTests binds it to the server's current version.
    static let policyVersion = "2026-07-28"
    static let policyDocuments = ["terms-of-use", "privacy-notice", "community-guidelines",
                                  "synthetic-data-disclosure", "location-sharing-consent"]
    /// The server gives these 5xx answers before it asks the account server, or because that one refused.
    private static let refusedBeforeCreation: Set = ["SIGNUP_INVITATIONS_UNAVAILABLE", "PDS_INVITE_ISSUANCE_UNAVAILABLE",
                                                     "PDS_RATE_LIMITED", "MAINTENANCE_MODE_ACTIVE"]
    /// The connection was never made, so nothing can have been sent.
    private static let neverConnected: Set<URLError.Code> = [
        .notConnectedToInternet, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed, .dataNotAllowed,
        .internationalRoamingOff, .secureConnectionFailed, .appTransportSecurityRequiresSecureConnection
    ]

    let baseURL: URL
    var configuration = PrivateHTTP.configuration

    private struct Body: Encodable {
        let handle, email, password: String
        var inviteCode, inviteToken: String?
        let policyVersion = SignupAPI.policyVersion
        let asserted18OrOlder = true
        let acceptedDocuments = SignupAPI.policyDocuments

        init(_ signup: SignupRequest) {
            (handle, email, password) = (signup.handle, signup.email, signup.password)
            switch signup.invite {
            case .code(let code): inviteCode = code
            case .token(let token): inviteToken = token
            }
        }
    }

    private struct Created: Decodable { let did, handle: String }

    /// Sends at most once, without cookies, cache or redirects.
    func create(_ signup: SignupRequest) async -> SignupResult {
        guard baseURL.scheme == "https" || baseURL.host() == "127.0.0.1",
              let body = try? JSONEncoder().encode(Body(signup)) else { return .refused("INSECURE_API") }
        var request = URLRequest(url: baseURL.appending(path: "auth/signup"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        request.httpBody = body
        // The account server alone may take 20 seconds.
        request.timeoutInterval = 45
        configuration.timeoutIntervalForResource = 45
        let sending = Sending()
        // A session of its own starts with a new connection. On a reused one that the server had just closed,
        // iOS could send a request again by itself.
        let session = URLSession(configuration: configuration, delegate: sending, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        do {
            let (data, response) = try await session.data(for: request, delegate: sending)
            return Self.result((response as? HTTPURLResponse)?.statusCode ?? 0, data, handle: signup.handle)
        } catch {
            let connected = (error as? URLError).map { !Self.neverConnected.contains($0.code) } ?? true
            return connected || sending.started ? .unknown : .refused("OFFLINE")
        }
    }

    private static func result(_ status: Int, _ data: Data, handle: String) -> SignupResult {
        if 200..<300 ~= status {
            // Any other successful answer is unreadable, which does not prove that nothing was created.
            guard let created = try? Readback.decode(Created.self, from: data), created.did.hasPrefix("did:"),
                  created.handle == handle else { return .unknown }
            return .created
        }
        let code = (try? Readback.decode(ErrorResponse.self, from: data))?.error.code ?? ""
        if !(300..<500 ~= status), !refusedBeforeCreation.contains(code) { return .unknown }
        return .refused(code)
    }
}

/// Never lets the password follow a redirect, and notes when any of it left the phone.
private final class Sending: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var bytes: Int64 = 0

    var started: Bool { lock.withLock { bytes > 0 } }

    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        lock.withLock { bytes = totalBytesSent }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
