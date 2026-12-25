import CryptoKit
import Foundation
import Network

/// A stand-in for the development API on the port that Debug builds use, with the sign-in, session
/// and policy rules of `docs/operations/native-auth-handoff.md`. The account is fictional.
final class FixtureServer {
    private struct Request {
        let method, path: String
        let query: [String: String]
        let headers: [String: String]
        let body: [String: Any]
    }

    private let queue = DispatchQueue(label: "FixtureServer")
    private var listener: NWListener?
    /// A test that is cut short may not stop its server, and only one can have the port.
    private static var running: FixtureServer?
    private var login: [String: String] = [:]
    private var session: (token: String, expiresAt: String)?
    private var consented = false
    private var problems: [String] = []
    private var closesPage = true
    /// Each try at publishing, with the key it carried.
    private var tries: [(key: String, body: NSDictionary)] = []
    private var post: [String: Any]?
    private var losesAnswer = false
    private var refusesDelete = false
    private var log: [String] = []
    private var startIsOff = false
    private var losesSignup = false
    private let postURI = "at://did:plc:fixture/app.patchwork.aid.post/one"

    /// Answers a feature's own requests from the signed-in member. Set it before `start`.
    var feature: ((_ method: String, _ path: String, _ body: [String: Any]) -> (Int, [String: Any])?)?

    /// The fixture that the public reads answer with. Set it before `start`.
    var listingFixture = "listing-detail"
    /// Names in that fixture to replace, as `fixture(_:replacing:)` does. Set it before `start`.
    var listingReplacing: [String: String] = [:]

    /// The signed-in member's role, as the server names it. Set it before `start`.
    var role = "user"

    /// The fixture that answers `GET /status`. Set it before `start` or inside `feature`.
    var serviceStatus = "service-status-running"

    /// The fixture that answers `GET /support/tiers`. Set it before `start` or between requests.
    var supportTiers = "support-tiers"

    /// A private file's contents by path, for the signed-in member only. Set it before `start`.
    var download: ((_ path: String) -> String?)?

    /// The session of a member who signed in before the test, for `signInAfresh`.
    static let memberSession = "fictional-member-session"
    /// In whole seconds, and after the last test of a run.
    static let memberSessionEnd = (Date().timeIntervalSince1970 + 4 * 3600).rounded()

    /// Has a signed-in member who has answered the policy questions, for journeys that are about something else.
    func skipConsent() { haveMember(consented: true) }

    /// Has a signed-in member, for `signInAfresh`.
    func haveMember(consented answered: Bool) {
        queue.sync {
            consented = answered
            session = (Self.memberSession, Self.time(Date(timeIntervalSince1970: Self.memberSessionEnd)))
        }
    }

    /// Requests that broke a rule, for example by carrying a cookie.
    var violations: [String] { queue.sync { problems } }
    var hasSession: Bool { queue.sync { session != nil } }

    var publications: [(key: String, body: NSDictionary)] { queue.sync { tries } }
    var hasPost: Bool { queue.sync { post != nil } }

    /// The next try at publishing gets no usable answer, as when the account provider is unreachable.
    func loseNextPublishAnswer() { queue.sync { losesAnswer = true } }
    func refuseNextDelete() { queue.sync { refusesDelete = true } }

    /// When false, the provider's page stays open, as when it waits for a password.
    var providerApproves: Bool {
        get { queue.sync { closesPage } }
        set { queue.sync { closesPage = newValue } }
    }

    /// A shared fixture, read from the checkout: the simulator shares this machine's files. The names in
    /// `replacing` become the values beside them, for example to make the signed-in account one of its people.
    static func fixture(_ name: String, replacing: [String: String] = [:]) -> [String: Any] {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        var text = (try? String(contentsOf: file, encoding: .utf8)) ?? ""
        for (old, new) in replacing { text = text.replacingOccurrences(of: old, with: new) }
        return (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any] ?? [:]
    }

    /// Every API request as it arrived, with its headers and body.
    var requests: [String] { queue.sync { log } }

    /// Whether a sign-in can start.
    var nativeSignIn: Bool {
        get { queue.sync { !startIsOff } }
        set { queue.sync { startIsOff = !newValue } }
    }

    /// Creates the account but closes the connection instead of answering.
    var losesSignupAnswer: Bool {
        get { queue.sync { losesSignup } }
        set { queue.sync { losesSignup = newValue } }
    }

    func start() throws {
        Self.running?.stop()
        let parameters = NWParameters.tcp
        parameters.allowLocalEndpointReuse = true
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: 4000)
        let listener = try NWListener(using: parameters)
        let ready = DispatchSemaphore(value: 0)
        var failure: NWError?
        listener.stateUpdateHandler = { state in
            switch state {
            case .ready: ready.signal()
            case .failed(let error), .waiting(let error):
                failure = error
                ready.signal()
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self, queue] connection in
            connection.start(queue: queue)
            self?.receive(on: connection, Data())
        }
        listener.start(queue: queue)
        _ = ready.wait(timeout: .now() + 10)
        if let failure = queue.sync(execute: { failure }) {
            listener.cancel()
            throw failure
        }
        self.listener = listener
        Self.running = self
    }

    /// Returns when the port is free again.
    func stop() {
        guard let listener else { return }
        let ended = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { if case .cancelled = $0 { ended.signal() } }
        listener.cancel()
        _ = ended.wait(timeout: .now() + 10)
        self.listener = nil
        if Self.running === self { Self.running = nil }
    }

    /// Ends the session as the server does when it is revoked elsewhere.
    func revoke() { queue.sync { session = nil } }

    private func receive(on connection: NWConnection, _ received: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, done, error in
            guard let self else { return connection.cancel() }
            let all = received + (data ?? Data())
            if let request = Self.parse(all) {
                log.append(String(decoding: all, as: UTF8.self))
                if losesSignup, request.path == "/auth/signup" { return connection.cancel() }
                let (status, type, extra, body) = answer(request)
                let head = "HTTP/1.1 \(status) Fixture\r\nContent-Type: \(type)\r\nContent-Length: \(body.utf8.count)\r\n"
                    + "Set-Cookie: patchwork_session=fictional; Path=/\r\nConnection: close\r\n\(extra)\r\n"
                connection.send(content: Data((head + body).utf8), completion: .contentProcessed { _ in connection.cancel() })
            } else if done || error != nil {
                connection.cancel()
            } else {
                receive(on: connection, all)
            }
        }
    }

    private static func parse(_ data: Data) -> Request? {
        guard let end = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let lines = String(decoding: data[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count == 3, let url = URLComponents(string: String(first[1])) else { return nil }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            let parts = line.split(separator: ":", maxSplits: 1)
            if parts.count == 2 { headers[parts[0].lowercased()] = parts[1].trimmingCharacters(in: .whitespaces) }
        }
        let body = data[end.upperBound...]
        guard body.count >= Int(headers["content-length"] ?? "0") ?? 0 else { return nil }
        let query = Dictionary((url.queryItems ?? []).map { ($0.name, $0.value ?? "") }) { $1 }
        return Request(method: String(first[0]), path: url.path, query: query, headers: headers,
                       body: (try? JSONSerialization.jsonObject(with: Data(body))) as? [String: Any] ?? [:])
    }

    private func answer(_ request: Request) -> (Int, String, String, String) {
        if request.path == "/authorize" { return providerPage(request) }
        if request.path == "/favicon.ico" { return (404, "text/plain", "", "") }
        if let session, request.headers["authorization"] == "Bearer \(session.token)",
           let file = download?(request.path) {
            return (200, "application/pdf", "", file)
        }
        let (status, answer) = apiAnswer(request)
        let body = (try? JSONSerialization.data(withJSONObject: answer)) ?? Data()
        return (status, "application/json", "", String(decoding: body, as: UTF8.self))
    }

    private func providerPage(_ request: Request) -> (Int, String, String, String) {
        guard closesPage, let callback = login["redirectUri"], let state = login["state"] else {
            return (200, "text/html", "", "<!doctype html><title>Fixture provider</title><h1>Fixture provider</h1>")
        }
        login["code"] = Self.random()
        return (302, "text/html", "Location: \(callback)?code=\(login["code"]!)&state=\(state)\r\n", "")
    }

    private func apiAnswer(_ request: Request) -> (Int, [String: Any]) {
        if request.headers["cookie"] != nil { problems.append("\(request.path) carried a cookie") }
        let bearer = request.headers["authorization"]
        switch (request.method, request.path) {
        case ("GET", "/support/tiers"):
            if bearer != nil { problems.append("the support tiers carried a session") }
            return (200, Self.fixture(supportTiers))
        case ("POST", "/auth/signup"):
            if bearer != nil { problems.append("signup carried a session") }
            return (201, ["did": "did:plc:fixture", "handle": request.body["handle"] as? String ?? ""])
        case ("POST", "/auth/native/start") where startIsOff:
            return refusal(503, "NATIVE_AUTH_UNAVAILABLE")
        case ("POST", "/auth/native/start"):
            if bearer != nil { problems.append("start carried a session") }
            login = request.body.compactMapValues { $0 as? String }
            return (200, ["authorizationUrl": "http://127.0.0.1:4000/authorize"])
        case ("POST", "/auth/native/exchange"):
            if bearer != nil { problems.append("exchange carried a session") }
            let sent = request.body.compactMapValues { $0 as? String }
            let digest = Data(SHA256.hash(data: Data((sent["codeVerifier"] ?? "").utf8))).base64EncodedString()
            let challenge = digest.replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
            let started = login
            login = [:]
            guard let code = started["code"], sent["code"] == code, sent["state"] == started["state"],
                  sent["redirectUri"] == started["redirectUri"], challenge == started["codeChallenge"] else {
                problems.append("exchange did not match its start")
                return refusal(400, "NATIVE_HANDOFF_INVALID")
            }
            session = (Self.random(), Self.time(Date().addingTimeInterval(3600)))
            return (200, ["tokenType": "Bearer", "sessionToken": session!.token, "expiresAt": session!.expiresAt])
        case ("GET", "/status"):
            if bearer != nil { problems.append("the service status carried a session") }
            return (200, Self.fixture(serviceStatus))
        case ("GET", "/query/directory"), ("GET", "/query/directory-resource"):
            if bearer != nil { problems.append("a public read carried a session") }
            return (200, Self.fixture(listingFixture, replacing: listingReplacing))
        default:
            guard let session, bearer == "Bearer \(session.token)" else { return refusal(401, "SESSION_EXPIRED") }
            return memberAnswer(request, expiresAt: session.expiresAt)
        }
    }

    private func memberAnswer(_ request: Request, expiresAt: String) -> (Int, [String: Any]) {
        let documents = ["terms-of-use", "privacy-notice", "community-guidelines", "synthetic-data-disclosure",
                         "location-sharing-consent"]
        switch (request.method, request.path) {
        case ("GET", "/auth/session"), ("POST", "/auth/refresh"):
            return (200, ["session": ["did": "did:plc:fixture", "handle": "member.example.test", "expiresAt": expiresAt,
                                      "authenticatedAt": Self.time(Date()), "role": role]])
        case ("DELETE", "/auth/session"):
            session = nil
            return (200, ["deleted": true])
        case ("POST", "/account/consent"):
            guard request.headers["idempotency-key"] != nil, request.body["asserted18OrOlder"] as? Bool == true,
                  request.body["acceptedDocuments"] as? [String] == documents else {
                return refusal(400, "INVALID_POLICY_CONSENT")
            }
            consented = true
            fallthrough
        case ("GET", "/account/onboarding"):
            return (200, ["policyVersion": "2026-07-28", "requiredDocuments": documents, "consentRequired": !consented])
        default:
            return feature?(request.method, request.path, request.body) ?? postAnswer(request)
        }
    }

    /// The member's one post, which is not yet in the public list.
    private func postAnswer(_ request: Request) -> (Int, [String: Any]) {
        let stored: [String: Any] = ["uri": postURI, "cid": "bafy-fixture", "record": post ?? [:]]
        switch (request.method, request.path) {
        case ("POST", "/at/aid-posts"):
            tries.append((request.headers["idempotency-key"] ?? "", request.body as NSDictionary))
            if losesAnswer {
                losesAnswer = false
                return refusal(503, "PDS_UNAVAILABLE")
            }
            post = request.body
            return (200, ["uri": postURI, "cid": "bafy-fixture", "record": request.body])
        case ("GET", "/account/requests"):
            let rows: [[String: Any]] = post.map {
                [["uri": postURI, "title": $0["title"] ?? "", "status": "open", "postType": "request",
                  "publicationState": "indexing", "publication": "pending"]]
            } ?? []
            return (200, ["page": 1, "pageSize": 20, "total": rows.count, "hasNextPage": false, "requests": rows])
        case ("GET", "/at/aid-posts") where post != nil:
            return (200, stored)
        case ("GET", "/aid/post/lifecycle") where post != nil:
            return (200, ["postUri": postURI, "currentStatus": "open", "validTransitions": ["open", "resolved"],
                          "publicSyncState": "synced"])
        case ("DELETE", "/at/aid-posts") where post != nil:
            if refusesDelete {
                refusesDelete = false
                return refusal(403, "UNAUTHORIZED")
            }
            post = nil
            return (200, ["deleted": true])
        default:
            return refusal(404, "NOT_FOUND")
        }
    }

    private func refusal(_ status: Int, _ code: String) -> (Int, [String: Any]) {
        (status, ["error": ["code": code, "message": "Fixture"]])
    }

    private static func time(_ date: Date) -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return formatter.string(from: date)
    }

    private static func random() -> String {
        Data((0..<32).map { _ in UInt8.random(in: 0...255) }).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}
