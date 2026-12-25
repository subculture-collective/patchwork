import Foundation
import XCTest
@testable import PatchworkCore

/// Answers the app's real URLSession in place of the network. Unanswered requests fail as offline.
final class StubServer: URLProtocol {
    struct Call {
        let method, path: String
        let headers: [String: String]
        let body: [String: Any]
        let bytes: Data
    }
    static var calls: [Call] = []
    static var answer: (Call) async throws -> (Int, String) = { _ in throw URLError(.notConnectedToInternet) }

    static func http(_ base: String = "https://api.example.test/api") -> PrivateHTTP {
        let configuration = PrivateHTTP.configuration
        configuration.protocolClasses = [StubServer.self]
        return PrivateHTTP(baseURL: URL(string: base)!, configuration: configuration)
    }

    static func fixture(_ name: String) throws -> String {
        let directory = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        return try String(contentsOf: directory.appendingPathComponent(
            "../../../packages/mobile-contracts/fixtures/\(name).json"), encoding: .utf8)
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let url = request.url!
        let bytes = Self.read(request.httpBodyStream)
        let sent = Call(method: request.httpMethod ?? "", path: url.path + (url.query(percentEncoded: true).map { "?" + $0 } ?? ""),
                        headers: request.allHTTPHeaderFields ?? [:],
                        body: (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any] ?? [:], bytes: bytes)
        Task { @MainActor in
            Self.calls.append(sent)
            do {
                let (status, body) = try await Self.answer(sent)
                let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: nil,
                    headerFields: status == 302 ? ["Location": body] : ["Content-Type": "application/json"])!
                if status == 302 {
                    client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: URL(string: body)!), redirectResponse: response)
                }
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .allowed)
                client?.urlProtocol(self, didLoad: Data(body.utf8))
                client?.urlProtocolDidFinishLoading(self)
            } catch { client?.urlProtocol(self, didFailWithError: error) }
        }
    }

    private static func read(_ stream: InputStream?) -> Data {
        guard let stream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data(), buffer = [UInt8](repeating: 0, count: 65_536)
        while case let count = stream.read(&buffer, maxLength: buffer.count), count > 0 { data.append(contentsOf: buffer[..<count]) }
        return data
    }
}
