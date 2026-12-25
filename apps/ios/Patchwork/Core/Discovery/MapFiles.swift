import Foundation

/// Where the site keeps the base map and the boundary files today. An installed app outlives both names.
struct MapFiles: Equatable, Sendable {
    let archive, boundaries: URL

    /// `states`, or `17-county` and `17-zip` for one state.
    func boundary(_ file: String) -> URL { boundaries.appendingPathComponent("\(file).json") }

    func isBoundary(_ url: URL) -> Bool { url == boundary(url.deletingPathExtension().lastPathComponent) }

    /// Reads `/map-files.json` from the web app's own site and accepts only paths on that site.
    static func load(from site: URL, api: PublicAPI = PublicAPI()) async throws -> MapFiles {
        struct Paths: Decodable { let archive, boundaries: String }
        var root = site.absoluteString
        while root.hasSuffix("/") { root.removeLast() }
        func file(_ path: String) throws -> URL {
            guard isPath(path), let url = URL(string: root + path) else { throw DiscoveryFailure.failed }
            return url
        }
        let answer = try await api.get(file("/map-files.json"))
        guard let paths = try? JSONDecoder().decode(Paths.self, from: answer) else { throw DiscoveryFailure.failed }
        return try MapFiles(archive: file(paths.archive), boundaries: file(paths.boundaries))
    }

    /// `/tiles/us.pmtiles`, and never an address of another site such as `//host/file`.
    private static func isPath(_ path: String) -> Bool {
        let parts = path.utf8.split(separator: UInt8(ascii: "/"), omittingEmptySubsequences: false)
        return parts.count > 1 && parts[0].isEmpty && parts.dropFirst().allSatisfy { part in
            !part.isEmpty && part.first != UInt8(ascii: ".") && part.allSatisfy {
                switch $0 {
                case UInt8(ascii: "a")...UInt8(ascii: "z"), UInt8(ascii: "A")...UInt8(ascii: "Z"),
                     UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "_"), UInt8(ascii: "-"), UInt8(ascii: "."): true
                default: false
                }
            }
        }
    }
}

/// The map SDK's only way to the network. It sends no cookies and nothing the SDK says about the app or the
/// phone, follows no redirect, and reads only the map's own files.
final class MapRequests: URLProtocol {
    struct Access {
        let files: MapFiles
        /// Hears whether each file could be read. Not called on the main thread.
        let result: (_ file: URL, _ read: Bool) -> Void
    }

    private static let lock = NSLock()
    private static var current: Access?
    /// The map on screen. Without one, nothing can be read.
    static var access: Access? {
        get { lock.withLock { current } }
        set { lock.withLock { current = newValue } }
    }
    /// Tests answer in place of the network here.
    static var session = PublicAPI.anonymous

    /// For the SDK's own session.
    static var configuration: URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [MapRequests.self]
        return configuration
    }

    private var work: Task<Void, Never>?
    private var stopped = false

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let isArchive = request.url == Self.access?.files.archive
        guard let url = request.url, let access = Self.access, isArchive || access.files.isBoundary(url) else {
            return refuse()
        }
        var sent = URLRequest(url: url)
        for name in ["Range", "If-None-Match", "If-Modified-Since"] {
            sent.setValue(request.value(forHTTPHeaderField: name), forHTTPHeaderField: name)
        }
        sent.setValue("Patchwork", forHTTPHeaderField: "User-Agent")
        let loop = CFRunLoopGetCurrent()
        work = Task { [self] in
            do {
                let (bytes, response) = try await Self.session.bytes(for: sent)
                guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
                let read = http.statusCode == 304 || http.statusCode == (isArchive ? 206 : 200)
                // A server that ignores ranges would send the whole country, and the SDK would download all of it.
                guard read || http.statusCode >= 400 else {
                    bytes.task.cancel()
                    access.result(url, false)
                    return answer(on: loop) { $0.refuse() }
                }
                var body = Data()
                for try await byte in bytes { body.append(byte) }
                access.result(url, read)
                answer(on: loop) { [body] in $0.send(http, body) }
            } catch {
                guard !Task.isCancelled else { return }
                access.result(url, false)
                answer(on: loop) { $0.client?.urlProtocol($0, didFailWithError: error) }
            }
        }
    }

    override func stopLoading() {
        stopped = true
        work?.cancel()
    }

    /// URLProtocol wants its client called on the thread that started it.
    private func answer(on loop: CFRunLoop?, _ send: @escaping (MapRequests) -> Void) {
        CFRunLoopPerformBlock(loop, CFRunLoopMode.commonModes.rawValue) { [self] in
            if !stopped { send(self) }
        }
        CFRunLoopWakeUp(loop)
    }

    private func refuse() {
        guard let url = request.url,
              let response = HTTPURLResponse(url: url, statusCode: 404, httpVersion: "HTTP/1.1", headerFields: nil) else { return }
        send(response, Data())
    }

    private func send(_ response: HTTPURLResponse, _ body: Data) {
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: body)
        client?.urlProtocolDidFinishLoading(self)
    }
}
