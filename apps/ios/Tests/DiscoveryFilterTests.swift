import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")
private let base = URL(string: "https://api.example.test")!
private let start = Date(timeIntervalSince1970: 1_800_000_000)
/// A made-up reading, already rounded.
private let nearby = GeoPoint.coarse(latitude: 41.87811, longitude: -87.62977)

private func fixture(_ name: String) throws -> Data {
    try Data(contentsOf: packages.appendingPathComponent("mobile-contracts/fixtures/\(name).json"))
}

/// Stands in for the phone's location service.
@MainActor
final class StandInLocation: PositionProvider {
    var answer: Result<GeoPoint, LocationProblem> = .failure(.unavailable)
    var delay = Duration.zero

    func position() async throws -> GeoPoint {
        if delay > .zero { try await Task.sleep(for: delay) }
        return try answer.get()
    }
}

final class DiscoveryFilterTests: XCTestCase {
    private var directory: URL!

    override func setUp() {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        PublicStub.requests = []
        PublicStub.answer = { _ in PublicStub.Answer() }
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: directory)
    }

    private func items(_ url: URL?) -> [String: String] {
        let items = url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        return Dictionary(uniqueKeysWithValues: items.map { ($0.name, $0.value ?? "") })
    }

    private func sent(_ kind: DiscoveryKind, position: GeoPoint? = nil,
                      _ change: (inout DiscoveryQuery) -> Void = { _ in }) throws -> [String: String] {
        var query = DiscoveryQuery(kind)
        change(&query)
        return items(try query.url(base: base, position: position) {
            try PublicGeography(directory: geographyDirectory)
        })
    }

    // MARK: Searches

    func testResourceFiltersAreSent() throws {
        let items = try sent(.resources) {
            $0.service = "food"
            $0.program = "snap"
            $0.includeLibraries = true
            $0.category = "food-bank"
            $0.status = "unverified"
            $0.postalCode = "60601"
            $0.radiusKm = 50
            $0.urgency = 4
        }
        XCTAssertEqual(items["service"], "food")
        XCTAssertEqual(items["program"], "snap")
        XCTAssertEqual(items["includeLibraries"], "true")
        XCTAssertEqual(items["category"], "food-bank")
        XCTAssertEqual(items["status"], "unverified")
        XCTAssertEqual(items["radiusKm"], "50.0")
        XCTAssertNil(items["minimumUrgency"])

        let plain = try sent(.resources)
        XCTAssertNil(plain["includeLibraries"])
        XCTAssertNil(plain["latitude"])
        // A county reaches at least across itself, whatever distance was chosen for a ZIP.
        let county = try sent(.resources) { $0.county = "17031"; $0.radiusKm = 5 }
        XCTAssertGreaterThanOrEqual(Double(county["radiusKm"] ?? "") ?? 0, 25)
    }

    func testPostFiltersAreSent() throws {
        let levels = try (1...5).map { level in try sent(.requests) { $0.urgency = level }["minimumUrgency"] }
        XCTAssertEqual(levels, ["low", "low", "medium", "high", "critical"])
        let both = try sent(.posts) { $0.maxAgeHours = 168; $0.service = "food" }
        XCTAssertEqual(both["freshnessHours"], "168")
        XCTAssertEqual(both["status"], "open")
        XCTAssertNil(both["postType"])
        XCTAssertNil(both["minimumUrgency"])
        XCTAssertNil(both["service"])
    }

    func testFiltersOutsideTheServersLimitsAreNotSent() {
        let changes: [(inout DiscoveryQuery) -> Void] = [
            { $0.urgency = 6 }, { $0.maxAgeHours = 8761 }, { $0.radiusKm = 251 }
        ]
        for change in changes {
            XCTAssertThrowsError(try sent(.requests, change))
        }
    }

    func testListsMatchTheWebApp() throws {
        let source = try String(contentsOf: packages.appendingPathComponent("shared/src/resource-services.ts"),
                                encoding: .utf8)
        func list(_ name: String) throws -> [String] {
            let line = try XCTUnwrap(source.split(separator: "\n").first { $0.hasPrefix("export const \(name) = [") })
            return line.split(separator: "'").enumerated().filter { $0.offset % 2 == 1 }.map { String($0.element) }
        }
        XCTAssertEqual(DiscoveryQuery.services, try list("resourceServices"))
        XCTAssertEqual(DiscoveryQuery.programs, try list("resourcePrograms"))
    }

    // MARK: Active filters

    func testFiltersComeOffOneAtATimeAndTogether() {
        var query = DiscoveryQuery(.offers)
        query.search = "soup"
        query.category = "food"
        query.urgency = 4
        query.maxAgeHours = 24
        query.dataset = .demo
        query.page = 3
        XCTAssertEqual(query.activeFilters, [.type, .category, .urgency, .age, .status, .dataset])

        for filter in query.activeFilters {
            let rest = query.without(filter)
            XCTAssertEqual(rest.activeFilters, query.activeFilters.filter { $0 != filter }, filter.rawValue)
            XCTAssertEqual(rest.page, 1)
        }
        XCTAssertEqual(query.without(.type).kind, .posts)
        XCTAssertEqual(query.cleared().activeFilters, [])
        XCTAssertEqual(query.cleared().search, "soup")

        var resources = DiscoveryQuery(.resources)
        resources.search = "soup"
        resources.service = "food"
        resources.program = "wic"
        resources.includeLibraries = true
        resources.radiusKm = 50
        XCTAssertEqual(resources.activeFilters, [.service, .program, .libraries, .distance])
        XCTAssertEqual(resources.cleared(), DiscoveryQuery(.resources))
    }

    // MARK: Position

    func testThePhonesPositionIsRoundedAndNeverPrinted() throws {
        XCTAssertEqual(nearby, GeoPoint(latitude: 41.88, longitude: -87.63))
        for text in ["\(nearby)", String(reflecting: [nearby]), String(describing: Optional(nearby))] {
            XCTAssertFalse(text.contains("41"), text)
            XCTAssertFalse(text.contains("87"), text)
        }
        for kind in [DiscoveryKind.requests, .resources] {
            let items = try sent(kind, position: nearby)
            XCTAssertEqual(items["latitude"], "41.88")
            XCTAssertEqual(items["longitude"], "-87.63")
            XCTAssertEqual(items["radiusKm"], "20.0")
        }
        XCTAssertNil(try sent(.volunteers, position: nearby)["latitude"])
        XCTAssertThrowsError(try sent(.resources, position: nearby) { $0.postalCode = "60601" })
    }

    func testDistancesComeFromTheAnswer() throws {
        func distance(_ name: String, _ kind: DiscoveryKind, origin: GeoPoint? = nil) throws -> Double? {
            try PublicDiscoveryDecoder.page(fixture(name), for: DiscoveryQuery(kind), fetchedAt: start, origin: origin)
                .listings.first?.distanceKm
        }
        XCTAssertEqual(try distance("feed-area", .requests), 3)
        XCTAssertNil(try distance("feed-global", .requests))
        // The directory sends none, so it is measured to the rounded place the server gives.
        XCTAssertNil(try distance("discovery-resources-nearby", .resources))
        XCTAssertEqual(try XCTUnwrap(distance("discovery-resources-nearby", .resources, origin: nearby)), 6.2, accuracy: 0.5)
        XCTAssertNil(try distance("discovery-resources", .resources, origin: nearby))
    }

    private func repository() -> DiscoveryRepository {
        DiscoveryRepository(baseURL: base, geographyDirectory: geographyDirectory, api: PublicStub.api(),
                            cache: DiscoveryCache(directory: directory, now: { start }))
    }

    private func serve(_ name: String, status: Int = 200) throws {
        let body = try fixture(name)
        PublicStub.answer = { _ in PublicStub.Answer(status: status, body: body) }
    }

    private func savedCount() -> Int {
        (try? FileManager.default.contentsOfDirectory(atPath: directory.path).count) ?? 0
    }

    func testAPositionSearchIsNeverSavedAndEachFilterSetHasItsOwnCopy() async throws {
        try serve("feed-area")
        let found = try await repository().load(DiscoveryQuery(), position: nearby)
        XCTAssertEqual(found.page.listings.first?.distanceKm, 3)
        XCTAssertEqual(savedCount(), 0)

        _ = try await repository().load(DiscoveryQuery())
        XCTAssertEqual(savedCount(), 1)

        try serve("error-internal", status: 500)
        var urgent = DiscoveryQuery()
        urgent.urgency = 4
        let others: [(DiscoveryQuery, GeoPoint?)] = [(DiscoveryQuery(), nearby), (urgent, nil)]
        for (query, position) in others {
            do {
                _ = try await repository().load(query, position: position)
                XCTFail("A list saved for another search was shown")
            } catch {
                XCTAssertEqual(error as? DiscoveryFailure, .failed)
            }
        }
    }

    // MARK: Screen state

    @MainActor
    private func browser(_ location: StandInLocation) throws -> DiscoveryBrowser {
        try serve("feed-global")
        return DiscoveryBrowser(repository: repository(), location: location)
    }

    @MainActor
    private func locate(_ browser: DiscoveryBrowser) async {
        browser.searchNearby()
        await browser.locating?.value
        await browser.loading?.value
    }

    private var lastSent: [String: String] { items(PublicStub.requests.last?.url) }

    @MainActor
    func testSearchingNearThePhoneAndLeavingIt() async throws {
        let location = StandInLocation()
        location.answer = .success(nearby)
        let browser = try browser(location)
        browser.draft.postalCode = "60601"

        await locate(browser)
        XCTAssertEqual(browser.position, nearby)
        XCTAssertEqual(browser.draft.postalCode, "")
        XCTAssertEqual(lastSent["latitude"], "41.88")
        XCTAssertTrue(browser.hasArea)

        // Turning the page keeps the area.
        browser.show(page: 1)
        await browser.loading?.value
        XCTAssertEqual(lastSent["latitude"], "41.88")

        // Another area replaces it.
        browser.draft.postalCode = "60601"
        browser.search()
        await browser.loading?.value
        XCTAssertNil(browser.position)
        XCTAssertNil(lastSent["latitude"])
        XCTAssertEqual(lastSent["postalCode"], "60601")

        await locate(browser)
        browser.clearArea()
        await browser.loading?.value
        XCTAssertNil(browser.position)
        XCTAssertNil(lastSent["latitude"])
        XCTAssertFalse(browser.hasArea)

        await locate(browser)
        browser.choose(.resources)
        await browser.loading?.value
        XCTAssertNil(browser.position)
        XCTAssertNil(lastSent["latitude"])
    }

    @MainActor
    func testAnOldOrLateReadingIsNotUsed() async throws {
        let location = StandInLocation()
        location.answer = .success(nearby)
        let browser = try browser(location)

        await locate(browser)
        browser.refreshIfExpired(now: start.addingTimeInterval(DiscoveryCache.lifetime))
        await browser.loading?.value
        XCTAssertNil(browser.position)
        XCTAssertNil(lastSent["latitude"])

        // A search started while the phone is still looking wins.
        location.delay = .milliseconds(200)
        browser.searchNearby()
        XCTAssertTrue(browser.isLocating)
        let reading = browser.locating
        browser.search()
        await reading?.value
        await browser.loading?.value
        XCTAssertFalse(browser.isLocating)
        XCTAssertNil(browser.position)
        XCTAssertNil(browser.locationProblem)
    }

    @MainActor
    func testARefusedPositionLeavesZIPSearchWorking() async throws {
        for problem in LocationProblem.allCases {
            let location = StandInLocation()
            location.answer = .failure(problem)
            let browser = try browser(location)
            browser.draft.postalCode = "60601"
            browser.search()
            await browser.loading?.value
            let before = browser.phase

            await locate(browser)
            XCTAssertEqual(browser.locationProblem, problem)
            XCTAssertNil(browser.position)
            XCTAssertEqual(browser.draft.postalCode, "60601")
            XCTAssertEqual(browser.phase, before)

            browser.search()
            await browser.loading?.value
            XCTAssertNil(browser.locationProblem)
            XCTAssertEqual(lastSent["postalCode"], "60601")
        }
    }

    @MainActor
    func testRemovingAFilterKeepsWhatIsBeingTyped() async throws {
        let browser = try browser(StandInLocation())
        browser.draft.category = "food"
        browser.draft.urgency = 5
        browser.search()
        await browser.loading?.value
        browser.draft.search = "not yet searched"

        browser.remove(.category)
        await browser.loading?.value
        XCTAssertEqual(browser.applied.category, "")
        XCTAssertEqual(browser.draft.category, "")
        XCTAssertEqual(browser.draft.search, "not yet searched")
        XCTAssertNil(lastSent["category"])
        XCTAssertEqual(lastSent["minimumUrgency"], "critical")

        browser.clearFilters()
        await browser.loading?.value
        XCTAssertEqual(browser.applied.activeFilters, [])
        XCTAssertNil(lastSent["minimumUrgency"])
        XCTAssertNil(lastSent["status"])
    }

    @MainActor
    func testSearchTextStopsAtTheServersLimit() throws {
        XCTAssertEqual(DiscoveryQuery.clipped(String(repeating: "a", count: 130)).count, 120)
        // The server counts an emoji as two, and half of one is not text.
        XCTAssertEqual(DiscoveryQuery.clipped(String(repeating: "a", count: 119) + "🍲").count, 119)

        let browser = try browser(StandInLocation())
        browser.draft.search = String(repeating: "a", count: 130)
        browser.limitSearch()
        XCTAssertEqual(browser.draft.search.count, 120)
        XCTAssertTrue(browser.searchWasCut)
        browser.limitSearch()
        XCTAssertTrue(browser.searchWasCut)
        browser.draft.search = "a"
        XCTAssertFalse(browser.searchWasCut)
    }
}
