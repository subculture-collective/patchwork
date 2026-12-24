import Foundation

/// Why a request or a sign-in failed. It carries a stable code, never the server's message or body.
struct RequestFailure: Error, Equatable {
    let code: String
    var status = 0

    /// The server no longer accepts the session, or this account may not use it.
    var endsSession: Bool {
        status == 401 || ["SESSION_EXPIRED", "UNAUTHORIZED", "ACCOUNT_DEACTIVATED", "FORBIDDEN"].contains(code)
    }
}

/// The answer to a request whose body does not matter.
struct NoAnswer: Decodable {}

/// JSON requests to the Patchwork API. Nothing about them is shared with a browser or kept on the phone.
struct PrivateHTTP {
    let baseURL: URL
    private let session: URLSession
    /// For answers that can take longer than a screen's.
    private let downloads: URLSession

    init(baseURL: URL, configuration: URLSessionConfiguration = PrivateHTTP.configuration) {
        self.baseURL = baseURL
        session = URLSession(configuration: configuration, delegate: RedirectRefusal(), delegateQueue: nil)
        let patient = configuration.copy() as! URLSessionConfiguration
        patient.timeoutIntervalForRequest = 30
        patient.timeoutIntervalForResource = 180
        downloads = URLSession(configuration: patient, delegate: RedirectRefusal(), delegateQueue: nil)
    }

    static var configuration: URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 20
        configuration.timeoutIntervalForResource = 20
        return configuration
    }

    func call<Answer: Decodable>(_ method: String, _ path: String, query: [URLQueryItem] = [], token: String? = nil,
                                 idempotencyKey: String? = nil, body: (any Encodable)? = nil) async throws -> Answer {
        let (data, status) = try await exchange(method, path, query: query, token: token, idempotencyKey: idempotencyKey,
                                                body: body, over: session)
        guard let answer = try? Readback.decode(Answer.self, from: data.isEmpty ? Data("{}".utf8) : data) else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: status)
        }
        return answer
    }

    /// The answer exactly as the server sent it. It is held in memory and written nowhere.
    func download(_ path: String, token: String) async throws -> Data {
        try await exchange("GET", path, token: token, over: downloads).0
    }

    private func exchange(_ method: String, _ path: String, query: [URLQueryItem] = [], token: String?,
                          idempotencyKey: String? = nil, body: (any Encodable)? = nil,
                          over session: URLSession) async throws -> (Data, Int) {
        var request = URLRequest(url: try url(path, query))
        request.httpMethod = method
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-store", forHTTPHeaderField: "Cache-Control")
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let idempotencyKey { request.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key") }
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONEncoder().encode(body)
        }
        let data: Data, status: Int
        do {
            let (content, response) = try await session.data(for: request)
            (data, status) = (content, (response as? HTTPURLResponse)?.statusCode ?? 0)
        } catch {
            // A screen that closed is not a connection problem.
            try Task.checkCancellation()
            throw RequestFailure(code: "OFFLINE")
        }
        guard 200..<300 ~= status else {
            let code = (try? Readback.decode(ErrorResponse.self, from: data))?.error.code ?? ""
            let known = code.wholeMatch(of: #/[A-Z0-9_]{1,80}/#) != nil
            throw RequestFailure(code: known ? code : "REQUEST_FAILED", status: status)
        }
        return (data, status)
    }

    private func url(_ path: String, _ query: [URLQueryItem]) throws -> URL {
        let base = baseURL.absoluteString
        guard var parts = URLComponents(string: (base.hasSuffix("/") ? String(base.dropLast()) : base) + path) else {
            throw RequestFailure(code: "REQUEST_FAILED")
        }
        if !query.isEmpty {
            parts.queryItems = query
            // URLComponents leaves "+" as it is, and the server reads that as a space.
            parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        guard let url = parts.url else { throw RequestFailure(code: "REQUEST_FAILED") }
        return url
    }
}

/// Never forwards a request, and with it the session, to another address.
private final class RedirectRefusal: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
