import Foundation

/// Anonymous, bounded public reads: no session, no cookies, no redirects and nothing stored.
struct PublicAPI {
    static let responseLimit = 512 * 1024

    static let anonymous = makeSession(.ephemeral)

    private let session: URLSession

    init(session: URLSession = anonymous) {
        self.session = session
    }

    /// A session that sends and keeps nothing of the person's. Tests give it a configuration that answers itself.
    static func makeSession(_ configuration: URLSessionConfiguration) -> URLSession {
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 20
        configuration.timeoutIntervalForResource = 20
        return URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil)
    }

    func get(_ url: URL, limit: Int = responseLimit) async throws -> Data {
        var request = URLRequest(url: url)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let body: Data
        let status: Int
        do {
            let (bytes, response) = try await session.bytes(for: request)
            guard let http = response as? HTTPURLResponse,
                  http.expectedContentLength <= Int64(limit) else { throw DiscoveryFailure.failed }
            var read = Data()
            for try await byte in bytes {
                read.append(byte)
                if read.count > limit { throw DiscoveryFailure.failed }
            }
            (body, status) = (read, http.statusCode)
        } catch {
            throw DiscoveryFailure.failed
        }
        switch status {
        case 200..<300: return body
        case 400: throw DiscoveryFailure.invalidQuery
        case 404: throw DiscoveryFailure.notFound
        case 503 where (try? Readback.decode(ErrorResponse.self, from: body))?.error.code == "MAINTENANCE_MODE_ACTIVE":
            throw DiscoveryFailure.maintenance
        default: throw DiscoveryFailure.failed
        }
    }

    private final class NoRedirects: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }
}
