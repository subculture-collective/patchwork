import Network
import XCTest

/// The discovery journey against the shared API fixtures, served on this machine in place of the API.
final class DiscoveryJourneyTests: XCTestCase {
    private var server: DiscoveryServer!

    override func setUpWithError() throws {
        continueAfterFailure = false
        server = try DiscoveryServer()
    }

    override func tearDown() {
        server.stop()
    }

    func testBrowsePageAndOpenAListing() {
        let app = launch()
        let card = app.reach("discovery.card")
        XCTAssertTrue(card.label.contains("Share spare groceries"), card.label)
        XCTAssertTrue(card.label.contains("Fictional demo listing"), card.label)
        XCTAssertTrue(app.reach("discovery.next").exists)

        app.reach("discovery.next").tap()
        let second = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == 'Page 2'"), object: find("discovery.page", in: app))
        wait(for: [second], timeout: 10)
        XCTAssertTrue(server.requested("page=2"))
        XCTAssertTrue(app.reach("discovery.previous").exists)

        find("discovery.card", in: app).tap()
        XCTAssertEqual(app.reach("discovery.detailTitle").label, "Share spare groceries")
        XCTAssertTrue(app.reach("discovery.provenance").label.contains("Fictional demo listing"))
    }

    func testZipAndCountySearchesNeedNoLocationPermission() {
        let app = launch()
        app.type("60601\n", into: "discovery.zip")
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(server.requested("postalCode=60601"))

        // A sixth digit is not a ZIP, and the app says so without asking the server.
        _ = find("discovery.zip", in: app)
        app.type("1\n", into: "discovery.zip")
        XCTAssertTrue(app.reach("discovery.error").label.hasPrefix("Check the ZIP code"))
        XCTAssertFalse(server.requested("postalCode=606011"))

        _ = find("discovery.zip", in: app)
        app.type(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 6), into: "discovery.zip")
        app.type("Cook County, Illinois\n", into: "discovery.county")
        XCTAssertTrue(app.reach("discovery.card").exists)
        XCTAssertTrue(server.requested("radiusKm="))
        XCTAssertFalse(XCUIApplication(bundleIdentifier: "com.apple.springboard").alerts.firstMatch.exists)
    }

    func testEmptyErrorMaintenanceAndSavedCopies() {
        let app = launch()
        XCTAssertTrue(app.reach("discovery.card").exists)

        server.mode = .failing
        apply(in: app)
        XCTAssertTrue(app.reach("discovery.stale").label.contains("Could not refresh"))
        XCTAssertTrue(app.reach("discovery.fetched").label.contains("Fetched:"))
        XCTAssertTrue(app.reach("discovery.card").exists)

        server.mode = .maintenance
        apply(in: app)
        XCTAssertTrue(app.reach("discovery.stale").label.contains("under maintenance"))

        // A search that was never made has no saved copy.
        _ = find("discovery.search", in: app)
        app.type("nothing\n", into: "discovery.search")
        XCTAssertTrue(app.reach("discovery.error").label.contains("Try again later"))

        server.mode = .failing
        apply(in: app)
        XCTAssertTrue(app.reach("discovery.error").label.contains("could not be loaded"))

        server.mode = .answering
        apply(in: app)
        XCTAssertTrue(app.reach("discovery.empty").label.hasPrefix("No listings match"))
    }

    func testOrganizationProfileAndLinkedResource() {
        let app = launch()
        app.reach("discovery.kind").tap()
        app.buttons["Organizations"].tap()
        let card = app.reach("discovery.card")
        XCTAssertTrue(card.label.contains("Fictional Community Kitchen"), card.label)
        XCTAssertTrue(card.label.contains("Sourced public information"), card.label)
        XCTAssertTrue(card.label.contains("does not mean"), card.label)

        card.tap()
        app.reach("discovery.linked").tap()
        XCTAssertEqual(app.reach("listing.call").label, "Call +1-202-555-0100")
    }

    func testSpanishListingAndStates() {
        let app = launch(language: "es", region: "es_US")
        let card = app.reach("discovery.card")
        XCTAssertTrue(card.label.contains("Ejemplo de demostración ficticio"), card.label)
        _ = find("discovery.zip", in: app)
        app.type("00000\n", into: "discovery.zip")
        XCTAssertTrue(app.reach("discovery.error").label.hasPrefix("Revisa el código postal"))
    }

    private func launch(language: String = "en", region: String = "en_US") -> XCUIApplication {
        .launched(language: language, region: region,
                  options: ["-appLanguage", "system", "-PatchworkAPIBaseURL", server.address])
    }

    /// Searches again. On a slow simulator a tap can be lost, so the server has to have been asked.
    private func apply(in app: XCUIApplication) {
        let before = server.requestCount
        for _ in 0..<3 {
            find("discovery.apply", in: app).tap()
            let deadline = Date().addingTimeInterval(10)
            while server.requestCount == before, Date() < deadline { Thread.sleep(forTimeInterval: 0.2) }
            if server.requestCount > before { return }
            app.pull("discovery.apply")
        }
        XCTFail("Tapping Search asks the server for nothing: \(app.debugDescription)")
    }

    /// Like `reach`, for something that may be above what is on screen.
    private func find(_ identifier: String, in app: XCUIApplication) -> XCUIElement {
        let element = app.descendants(matching: .any)[identifier].firstMatch
        // A swipe takes about ten seconds on GitHub's Macs, so none is made without need.
        for _ in 0..<4 where !(element.exists && element.isHittable) { app.swipeDown(velocity: .fast) }
        app.pull(identifier)
        return app.reach(identifier)
    }
}

/// A small HTTP server on the loopback address that answers with the shared fixtures.
final class DiscoveryServer {
    /// `silent` takes the request and never answers it.
    enum Mode { case answering, failing, maintenance, silent }

    private let listener: NWListener
    private let queue = DispatchQueue(label: "discovery-fixtures")
    private let lock = NSLock()
    private var current = Mode.answering
    private var paths: [String] = []
    private var replaced: [String: (Int, String)] = [:]
    private var files: [String: (body: Data, ranges: Bool)] = [:]
    private var unanswered: [NWConnection] = []

    var mode: Mode {
        get { lock.withLock { current } }
        set { lock.withLock { current = newValue } }
    }

    var address: String { "http://127.0.0.1:\(listener.port?.rawValue ?? 0)" }

    init() throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: parameters)
        let ready = DispatchSemaphore(value: 0)
        listener.stateUpdateHandler = { if case .ready = $0 { ready.signal() } }
        listener.newConnectionHandler = { [weak self] in self?.accept($0) }
        listener.start(queue: queue)
        guard ready.wait(timeout: .now() + 10) == .success else { throw URLError(.cannotConnectToHost) }
    }

    func stop() {
        listener.cancel()
        lock.withLock { unanswered }.forEach { $0.cancel() }
    }

    /// Answers this path with something else from now on.
    func serve(_ path: String, _ body: String, status: Int = 200) {
        lock.withLock { replaced[path] = (status, body) }
    }

    /// Answers this path with a file, in the parts that are asked for or always whole.
    func serve(_ path: String, _ file: Data, ranges: Bool) {
        lock.withLock { files[path] = (file, ranges) }
    }

    var lastRequest: String { lock.withLock { paths.last ?? "" } }
    var requestCount: Int { lock.withLock { paths.count } }

    func requested(_ part: String, with other: String? = nil) -> Bool {
        lock.withLock { paths.contains { $0.contains(part) && $0.contains(other ?? part) } }
    }

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        read(connection, Data())
    }

    private func read(_ connection: NWConnection, _ received: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, complete, error in
            let request = received + (data ?? Data())
            let text = String(decoding: request, as: UTF8.self)
            // The whole body too: closing on unread bytes can lose the answer.
            let declared = text.firstMatch(of: #/(?i)content-length: ([0-9]+)/#).flatMap { Int($0.1) } ?? 0
            if let end = request.range(of: Data("\r\n\r\n".utf8)), request.count - end.upperBound >= declared {
                self?.answer(connection, path: text.split(separator: " ").dropFirst().first.map(String.init) ?? "", request: text)
            } else if error == nil && !complete {
                self?.read(connection, request)
            } else {
                connection.cancel()
            }
        }
    }

    private func answer(_ connection: NWConnection, path: String, request: String) {
        lock.withLock { paths.append(path) }
        if mode == .silent { return lock.withLock { unanswered.append(connection) } }
        var (status, extra, body) = (200, "", Data())
        if let file = lock.withLock({ files[path] }) {
            body = file.body
            if file.ranges, let range = request.firstMatch(of: #/(?i)range: bytes=(\d+)-(\d+)/#),
               let from = Int(range.1), let to = Int(range.2), from < body.count {
                let last = min(to, body.count - 1)
                (status, extra) = (206, "Content-Range: bytes \(from)-\(last)/\(body.count)\r\n")
                body = body.subdata(in: from..<last + 1)
            }
        } else {
            let answer = response(to: path)
            (status, body) = (answer.0, Data(answer.1.utf8))
        }
        var reply = Data(("HTTP/1.1 \(status) Fixture\r\nContent-Type: application/json\r\n\(extra)"
            + "Content-Length: \(body.count)\r\nConnection: close\r\n\r\n").utf8)
        reply.append(body)
        connection.send(content: reply, isComplete: true, completion: .contentProcessed { _ in connection.cancel() })
    }

    private func response(to path: String) -> (Int, String) {
        switch mode {
        case .failing: return (500, fixture("error-internal"))
        case .maintenance: return (503, fixture("error-maintenance"))
        case .answering, .silent: break
        }
        let route = String(path.prefix { $0 != "?" })
        if let answer = lock.withLock({ replaced[route] }) { return answer }
        switch route {
        case "/query/feed":
            if path.contains("searchText=nothing") { return (200, fixture("feed-empty")) }
            var page = fixture("feed-global").replacingOccurrences(of: "\"hasNextPage\": false",
                                                                  with: "\"hasNextPage\": true")
            if path.contains("&page=2&") { page = page.replacingOccurrences(of: "\"page\": 1,", with: "\"page\": 2,") }
            return (200, page)
        case "/status": return (200, fixture("service-status-running"))
        case "/organizations": return (200, fixture("discovery-organizations-page"))
        case "/organizations/profile": return (200, fixture("discovery-organization-profile"))
        case "/query/directory-resource": return (200, fixture("discovery-resources"))
        case "/query/map": return (200, fixture("request-map"))
        case "/map-files.json": return (200, fixture("map-files"))
        case let file where file.hasPrefix("/geography/"): return (200, #"{"type":"FeatureCollection","features":[]}"#)
        default: return (404, fixture("error-internal"))
        }
    }

    /// Read from the checkout: the simulator shares this machine's files.
    func fixture(_ name: String) -> String {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .appendingPathComponent("../../../packages/mobile-contracts/fixtures/\(name).json").standardizedFileURL
        return (try? String(contentsOf: file, encoding: .utf8)) ?? ""
    }
}
