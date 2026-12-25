import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")
private let base = URL(string: "https://api.example.test")!
private let start = Date(timeIntervalSince1970: 1_800_000_000)

private func fixture(_ name: String) throws -> Data {
    try Data(contentsOf: packages.appendingPathComponent("mobile-contracts/fixtures/\(name).json"))
}

/// Answers requests in place of the network, and remembers them.
final class PublicStub: URLProtocol {
    struct Answer {
        var status = 200
        var body = Data()
        var delay = 0.0
    }

    static var answer: (URLRequest) -> Answer = { _ in Answer() }
    static var requests: [URLRequest] = []
    private var stopped = false

    static func api() -> PublicAPI {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [PublicStub.self]
        return PublicAPI(session: PublicAPI.makeSession(configuration))
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() { stopped = true }

    override func startLoading() {
        Self.requests.append(request)
        let answer = Self.answer(request)
        let send = { [self] () -> Void in
            guard !stopped, let url = request.url,
                  let response = HTTPURLResponse(url: url, statusCode: answer.status, httpVersion: "HTTP/1.1",
                                                 headerFields: ["Content-Type": "application/json"]) else { return }
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: answer.body)
            client?.urlProtocolDidFinishLoading(self)
        }
        if answer.delay == 0 { return send() }
        // URLProtocol wants its client called on the thread that started it.
        let timer = Timer(timeInterval: answer.delay, repeats: false) { _ in send() }
        RunLoop.current.add(timer, forMode: .common)
    }
}

final class DiscoveryTests: XCTestCase {
    private var directory: URL!

    override func setUp() {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        PublicStub.requests = []
        PublicStub.answer = { _ in PublicStub.Answer() }
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: directory)
    }

    private func decoded(_ name: String, _ kind: DiscoveryKind) throws -> PublicPage {
        try PublicDiscoveryDecoder.page(fixture(name), for: DiscoveryQuery(kind), fetchedAt: start)
    }

    private func query(_ kind: DiscoveryKind = .requests, _ change: (inout DiscoveryQuery) -> Void = { _ in }) throws -> [String: String] {
        var query = DiscoveryQuery(kind)
        change(&query)
        let url = try query.url(base: base) { try PublicGeography(directory: geographyDirectory) }
        XCTAssertEqual(url.path, kind.path)
        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        return Dictionary(uniqueKeysWithValues: items.map { ($0.name, $0.value ?? "") })
    }

    private func assertFailure(_ expected: DiscoveryFailure, _ work: () async throws -> Void,
                               file: StaticString = #filePath, line: UInt = #line) async {
        do {
            try await work()
            XCTFail("Expected \(expected)", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? DiscoveryFailure, expected, file: file, line: line)
        }
    }

    // MARK: Shared answers

    func testFeedAnswers() throws {
        for name in ["feed-global", "feed-area", "feed-legacy", "feed-additive"] {
            let listing = try XCTUnwrap(decoded(name, .requests).listings.first, name)
            XCTAssertEqual(listing.title, "Share spare groceries", name)
            XCTAssertEqual(listing.category, "food", name)
        }
        let legacy = try XCTUnwrap(decoded("feed-legacy", .requests).listings.first)
        XCTAssertEqual(legacy.postType, "request")
        XCTAssertEqual(legacy.origin, "visitor-created")
        // A value this version does not know is kept, and the screen names it as unavailable.
        XCTAssertEqual(try decoded("feed-additive", .requests).listings.first?.status, "future-state")
        let empty = try decoded("feed-empty", .requests)
        XCTAssertTrue(empty.listings.isEmpty)
        XCTAssertNil(empty.projectedAt)
    }

    func testDirectoryVolunteerAndOrganizationAnswers() throws {
        let resource = try XCTUnwrap(decoded("discovery-resources", .resources).listings.first)
        XCTAssertEqual(resource.origin, "sourced-public")
        XCTAssertEqual(resource.phone, "+1-202-555-0100")
        XCTAssertEqual(resource.sourceName, "Fictional source")

        let volunteer = try XCTUnwrap(decoded("discovery-volunteers", .volunteers).listings.first)
        XCTAssertEqual(volunteer.origin, "synthetic")
        XCTAssertEqual(volunteer.status, "scheduled")
        XCTAssertEqual(volunteer.languages, ["en", "es"])
        XCTAssertEqual(volunteer.area, "Cook County, Illinois")

        let organization = try XCTUnwrap(decoded("discovery-organizations-page", .organizations).listings.first)
        XCTAssertEqual(organization.nonEndorsement, "A public listing does not imply participation or endorsement.")
        XCTAssertEqual(organization.phone, "")
        let profile = try PublicDiscoveryDecoder.organizationProfile(fixture("discovery-organization-profile"))
        XCTAssertEqual(profile.resourceURIs, ["at://did:example:mobile-fixture/app.patchwork.directory.resource/demo"])
    }

    func testAnswersThatAreNotThisListAreRefused() throws {
        var second = DiscoveryQuery()
        second.page = 2
        XCTAssertThrowsError(try PublicDiscoveryDecoder.page(fixture("feed-global"), for: second, fetchedAt: start))
        XCTAssertThrowsError(try decoded("error-internal", .requests))
    }

    // MARK: Searches

    func testSearchesFollowThePublicRoutes() throws {
        XCTAssertEqual(try query(), ["searchText": "", "page": "1", "pageSize": "20", "dataset": "all",
                                     "status": "open", "postType": "request"])
        let zip = try query(.offers) { $0.postalCode = " 60601 "; $0.category = "food"; $0.dataset = .demo }
        XCTAssertEqual(zip["postType"], "offer")
        XCTAssertEqual(zip["postalCode"], "60601")
        XCTAssertEqual(zip["category"], "food")
        XCTAssertEqual(zip["dataset"], "demo")
        XCTAssertNil(zip["latitude"])

        let nearby = try query(.resources) { $0.postalCode = "60601" }
        XCTAssertNotNil(nearby["latitude"])
        XCTAssertEqual(nearby["radiusKm"], "20.0")
        XCTAssertNil(nearby["postalCode"])
        XCTAssertNil(nearby["postType"])

        let county = try query { $0.county = "cook county, illinois" }
        XCTAssertEqual(county, try query { $0.county = "17031" })
        XCTAssertGreaterThanOrEqual(Double(county["radiusKm"] ?? "") ?? 0, 25)

        // Volunteers and organizations have no area; their fields are not sent.
        let volunteers = try query(.volunteers) { $0.status = "scheduled"; $0.postalCode = "nonsense" }
        XCTAssertEqual(volunteers["availability"], "scheduled")
        XCTAssertNil(volunteers["status"])
        let organizations = try query(.organizations) { $0.status = "open" }
        XCTAssertNil(organizations["status"])
    }

    func testSearchesTheAppRefusesToSend() {
        let changes: [(inout DiscoveryQuery) -> Void] = [
            { $0.postalCode = "00000" }, { $0.postalCode = "6060" }, { $0.county = "Nowhere County, Illinois" },
            { $0.postalCode = "60601"; $0.county = "17031" }, { $0.search = String(repeating: "a", count: 121) },
            { $0.page = 0 }
        ]
        for change in changes {
            XCTAssertThrowsError(try query(.requests, change)) {
                XCTAssertEqual($0 as? DiscoveryFailure, .invalidQuery)
            }
        }
    }

    func testPlusSignsAreNotReadAsSpaces() throws {
        var search = DiscoveryQuery(.organizations)
        search.search = "a+b c"
        let url = try search.url(base: URL(string: "https://api.example.test/")!) { throw DiscoveryFailure.failed }
        XCTAssertEqual(url.absoluteString,
                       "https://api.example.test/organizations?searchText=a%2Bb%20c&page=1&pageSize=20&dataset=all")
    }

    // MARK: Requests

    func testPublicRequestsCarryNoSessionOrCookies() async throws {
        let configuration = PublicAPI.makeSession(.default).configuration
        XCTAssertNil(configuration.httpCookieStorage)
        XCTAssertFalse(configuration.httpShouldSetCookies)
        XCTAssertNil(configuration.urlCredentialStorage)
        XCTAssertNil(configuration.urlCache)

        _ = try await PublicStub.api().get(base.appendingPathComponent("query/feed"))
        let request = try XCTUnwrap(PublicStub.requests.first)
        XCTAssertNil(request.value(forHTTPHeaderField: "Cookie"))
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
    }

    func testRefusalsFromTheSharedAnswers() async throws {
        let cases: [(Int, String, DiscoveryFailure)] = [
            (400, "error-invalid-query", .invalidQuery), (500, "error-internal", .failed),
            (500, "native-error-fallback", .failed), (503, "error-maintenance", .maintenance),
            (503, "error-internal", .failed), (404, "error-internal", .notFound)
        ]
        for (status, name, expected) in cases {
            let body = try fixture(name)
            PublicStub.answer = { _ in PublicStub.Answer(status: status, body: body) }
            await assertFailure(expected) { _ = try await PublicStub.api().get(base) }
        }
        PublicStub.answer = { _ in PublicStub.Answer(body: Data(count: PublicAPI.responseLimit + 1)) }
        await assertFailure(.failed) { _ = try await PublicStub.api().get(base) }
    }

    // MARK: Saved copies

    private func cache(at time: Date) -> DiscoveryCache {
        DiscoveryCache(directory: directory, now: { time })
    }

    private func saved() throws -> [String] {
        try FileManager.default.contentsOfDirectory(atPath: directory.path)
    }

    func testSavedListLastsOneDay() throws {
        let page = try decoded("feed-global", .requests)
        cache(at: start).write(page, for: base)
        XCTAssertEqual(cache(at: start.addingTimeInterval(DiscoveryCache.lifetime - 1)).read(base), page)
        XCTAssertNil(cache(at: start.addingTimeInterval(DiscoveryCache.lifetime)).read(base))
        XCTAssertEqual(try saved(), [])
    }

    func testSavedListsAreBoundedAndLeftOutOfBackups() throws {
        let page = try decoded("feed-global", .requests)
        for index in 0..<(DiscoveryCache.entryLimit + 3) {
            let fetched = start.addingTimeInterval(Double(index))
            let copy = PublicPage(listings: page.listings, page: 1, total: 1, hasNextPage: false,
                                  fetchedAt: fetched, projectedAt: nil)
            cache(at: fetched).write(copy, for: base.appendingPathComponent(String(index)))
        }
        XCTAssertEqual(try saved().count, DiscoveryCache.entryLimit)
        let now = cache(at: start.addingTimeInterval(100))
        XCTAssertNil(now.read(base.appendingPathComponent("0")))
        XCTAssertNotNil(now.read(base.appendingPathComponent("22")))
        let values = try URL(fileURLWithPath: directory.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(values.isExcludedFromBackup, true)

        var large = PublicListing(id: "large", title: "Large")
        large.summary = String(repeating: "a", count: DiscoveryCache.entryBytes)
        let tooLarge = PublicPage(listings: [large], page: 1, total: 1, hasNextPage: false,
                                  fetchedAt: start.addingTimeInterval(100), projectedAt: nil)
        now.write(tooLarge, for: base.appendingPathComponent("22"))
        XCTAssertNil(now.read(base.appendingPathComponent("22")))
    }

    func testSavedListHoldsOnlyWhatTheScreenShows() throws {
        cache(at: start).write(try decoded("feed-area", .requests), for: base)
        let name = try XCTUnwrap(saved().first)
        let text = String(decoding: try Data(contentsOf: directory.appendingPathComponent(name)), as: UTF8.self)
        for field in ["authorDid", "ranking", "approximateGeo", "latitude", "countyId", "cid"] {
            XCTAssertFalse(text.contains("\"\(field)\""), field)
        }
    }

    // MARK: Repository and screen state

    private func repository(at time: Date = start) -> DiscoveryRepository {
        DiscoveryRepository(baseURL: base, geographyDirectory: geographyDirectory, api: PublicStub.api(),
                            cache: cache(at: time))
    }

    private func serve(_ name: String, status: Int = 200) throws {
        let body = try fixture(name)
        PublicStub.answer = { _ in PublicStub.Answer(status: status, body: body) }
    }

    func testRepositoryFallsBackToASavedList() async throws {
        try serve("feed-global")
        let fresh = try await repository().load(DiscoveryQuery())
        XCTAssertNil(fresh.savedBecause)

        try serve("error-internal", status: 500)
        let saved = try await repository(at: start.addingTimeInterval(60)).load(DiscoveryQuery())
        XCTAssertEqual(saved.savedBecause, .failed)
        XCTAssertEqual(saved.page, fresh.page)

        try serve("error-maintenance", status: 503)
        let during = try await repository().load(DiscoveryQuery())
        XCTAssertEqual(during.savedBecause, .maintenance)

        // Another search has no saved list, and a refused one never shows a saved list.
        await assertFailure(.maintenance) { _ = try await self.repository().load(DiscoveryQuery(.offers)) }
        try serve("error-invalid-query", status: 400)
        await assertFailure(.invalidQuery) { _ = try await self.repository().load(DiscoveryQuery()) }

        try serve("error-internal", status: 500)
        await assertFailure(.failed) {
            _ = try await self.repository(at: start.addingTimeInterval(DiscoveryCache.lifetime)).load(DiscoveryQuery())
        }
    }

    func testRepositoryReadsProfilesAndLinkedResources() async throws {
        try serve("discovery-organization-profile")
        let profile = try await repository().organization(id: "11111111-1111-4111-8111-111111111111")
        XCTAssertEqual(profile.title, "Fictional Community Kitchen")
        try serve("discovery-resources")
        let resource = try await repository().listing(uri: profile.resourceURIs[0], dataset: .all)
        XCTAssertEqual(resource.category, "food-bank")
        XCTAssertEqual(PublicStub.requests.map { $0.url?.path },
                       ["/organizations/profile", "/query/directory-resource"])
    }

    func testRepositoryReadsTheOnePostALinkNames() async throws {
        try serve("feed-global")
        let uri = try firstPost()
        let post = try await repository().post(uri: uri)
        XCTAssertEqual(post.id, uri)
        XCTAssertFalse(post.postType.isEmpty)
        XCTAssertEqual(PublicStub.requests.first?.url?.path, "/query/aid-post")
        do {
            _ = try await repository().post(uri: uri + "x")
            XCTFail("Another post was taken for it")
        } catch { XCTAssertEqual(error as? DiscoveryFailure, .notFound) }
    }

    private func firstPost() throws -> String {
        let feed = try JSONSerialization.jsonObject(with: fixture("feed-global")) as? [String: Any]
        return try XCTUnwrap((feed?["results"] as? [[String: Any]])?.first?["uri"] as? String)
    }

    @MainActor
    func testScreenStatePagesAndDropsReplacedAnswers() async throws {
        let first = String(decoding: try fixture("feed-global"), as: UTF8.self)
            .replacingOccurrences(of: "\"hasNextPage\": false", with: "\"hasNextPage\": true")
        let second = first.replacingOccurrences(of: "\"page\": 1,", with: "\"page\": 2,")
        PublicStub.answer = { request in
            let page2 = request.url?.query?.contains("&page=2&") == true
            return PublicStub.Answer(body: Data((page2 ? second : first).utf8))
        }
        let browser = DiscoveryBrowser(repository: repository(), location: StandInLocation())
        browser.start()
        await browser.loading?.value

        browser.draft.category = "food"
        browser.search()
        await browser.loading?.value
        browser.draft.category = "shelter"
        browser.show(page: 2)
        await browser.loading?.value
        // Paging repeats the search behind the results, not the edited fields.
        XCTAssertEqual(browser.applied.category, "food")
        guard case .loaded(let result) = browser.phase else { return XCTFail("\(browser.phase)") }
        XCTAssertEqual(result.page.page, 2)

        let count = PublicStub.requests.count
        browser.refreshIfExpired(now: start.addingTimeInterval(60))
        XCTAssertEqual(PublicStub.requests.count, count)
        browser.refreshIfExpired(now: start.addingTimeInterval(DiscoveryCache.lifetime))
        XCTAssertEqual(browser.phase, .loading)
        await browser.loading?.value

        // A slower answer to a replaced search never takes the screen.
        let empty = try fixture("feed-empty")
        PublicStub.answer = { request in
            request.url?.query?.contains("searchText=slow") == true
                ? PublicStub.Answer(status: 500, delay: 0.3) : PublicStub.Answer(body: empty)
        }
        browser.draft.search = "slow"
        browser.search()
        browser.draft.search = "quick"
        browser.search()
        await browser.loading?.value
        try await Task.sleep(for: .milliseconds(600))
        guard case .loaded(let latest) = browser.phase else { return XCTFail("\(browser.phase)") }
        XCTAssertTrue(latest.page.listings.isEmpty)

        browser.choose(.volunteers)
        XCTAssertEqual(browser.draft, DiscoveryQuery(.volunteers))
        await browser.loading?.value
    }
}
