import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")
private let site = URL(string: "https://web.example.test")!
private let catalog = "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource"
private let kitchen = "\(catalog)/fictional-community-kitchen"
private let clinic = "\(catalog)/fictional-clinic"
private let library = "\(catalog)/fictional-library"
private let view = MapBox(west: -89, south: 41, east: -86, north: 43)

private func fixture(_ name: String) throws -> Data {
    try Data(contentsOf: packages.appendingPathComponent("mobile-contracts/fixtures/\(name).json"))
}

final class PlaceMapTests: XCTestCase {
    private static let geography = Result { try PublicGeography(directory: geographyDirectory) }
    private var directory: URL!

    override func setUp() {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        PublicStub.requests = []
        PublicStub.answer = { _ in PublicStub.Answer() }
    }

    override func tearDown() { try? FileManager.default.removeItem(at: directory) }

    private func repository() -> DiscoveryRepository {
        DiscoveryRepository(baseURL: URL(string: "https://api.example.test/api")!, geographyDirectory: geographyDirectory,
                            api: PublicStub.api(), cache: DiscoveryCache(directory: directory))
    }

    private func query(_ change: (inout DiscoveryQuery) -> Void = { _ in }) -> DiscoveryQuery {
        var query = DiscoveryQuery(.resources)
        change(&query)
        return query
    }

    /// The fixture with its first cell, or the whole answer, changed.
    private func answer(cell change: (inout [String: Any]) -> Void = { _ in },
                        all: (inout [String: Any]) -> Void = { _ in }) throws -> Data {
        var answer = try XCTUnwrap(JSONSerialization.jsonObject(with: fixture("resource-map")) as? [String: Any])
        var cells = try XCTUnwrap(answer["cells"] as? [[String: Any]])
        change(&cells[0])
        answer["cells"] = cells
        all(&answer)
        return try JSONSerialization.data(withJSONObject: answer)
    }

    /// The server after the kitchen's approval has ended.
    private func withdrawn() throws -> Data {
        try answer(all: { answer in
            answer["mapped"] = 5
            answer["cells"] = (answer["cells"] as? [[String: Any]]).map { Array($0.dropFirst()) }
        })
    }

    private func asked(_ path: String) -> [[String: String]] {
        PublicStub.requests.compactMap { $0.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) } }
            .filter { $0.path == path }
            .map { Dictionary(uniqueKeysWithValues: ($0.queryItems ?? []).map { ($0.name, $0.value ?? "") }) }
    }

    // MARK: The answer

    func testAnAnswerHasPlacesSharedAddressesAndGroups() throws {
        let map = try PlaceMap.decode(fixture("resource-map"))
        XCTAssertEqual([map.total, map.mapped, map.others], [8, 6, 2])
        XCTAssertEqual(map.cells.map(\.count), [3, 2, 1])
        XCTAssertTrue(map.cells[0].members.isEmpty)
        XCTAssertEqual(map.cells[1].members.map(\.name), ["Fictional Clinic", "Fictional Library"])
        XCTAssertEqual(map.cells[2].id, kitchen)
        XCTAssertEqual(map.pins.last, MapPin(id: kitchen, latitude: 41.5, longitude: -87, count: 1))
        XCTAssertEqual(Set(map.pins.map(\.id)).count, 3)
    }

    func testAMalformedAnswerIsRefusedAndAnAdditionIsNot() throws {
        XCTAssertEqual(try PlaceMap.decode(answer(cell: { $0["future"] = true })).cells.count, 3)
        let changes: [(inout [String: Any]) -> Void] = [
            { $0["latitude"] = 91 }, { $0["longitude"] = -181 }, { $0["count"] = 0 }, { $0["members"] = nil },
            { $0["members"] = [[String: Any]]() }, { $0["west"] = nil },
        ]
        for change in changes { XCTAssertThrowsError(try PlaceMap.decode(answer(cell: change))) }
        let many = (1...30).map { ["uri": "\(catalog)/\($0)", "name": "Fictional \($0)"] }
        let crowded = try PlaceMap.decode(answer(cell: {
            $0["count"] = 30
            $0["members"] = many
        }))
        XCTAssertEqual(crowded.cells[0].members.count, PlaceMap.memberLimit)
    }

    // MARK: The request

    func testTheMapAsksWithTheListsFiltersAndAreaAndStoresNothing() async throws {
        let body = try fixture("resource-map")
        PublicStub.answer = { _ in PublicStub.Answer(body: body) }
        let map = try await repository().placeMap(query {
            ($0.search, $0.postalCode, $0.category, $0.program, $0.radiusKm) = ("bread", "60608", "food-bank", "wic", 10)
        }, in: view)
        let zip = try XCTUnwrap(Self.geography.get().postalPoint("60608"))
        XCTAssertEqual(asked("/api/query/resource-map"), [[
            "searchText": "bread", "page": "1", "pageSize": "1", "dataset": "all", "program": "wic", "category": "food-bank",
            "latitude": "\(zip.latitude)", "longitude": "\(zip.longitude)", "radiusKm": "10.0",
            "mapZoom": "8", "west": "-89.0", "east": "-86.0", "south": "41.0", "north": "43.0",
        ]])
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path), "an answer with addresses is not stored")
        XCTAssertFalse(map.cells[0].near.isEmpty, "a group is told apart by its county")
    }

    func testEveryViewFitsWhatTheServerAccepts() {
        func sent(_ west: Double, _ east: Double) -> [String: String] {
            Dictionary(uniqueKeysWithValues: MapBox(west: west, south: -95, east: east, north: 95).viewport)
        }
        XCTAssertEqual([sent(-300, 100)["west"], sent(-300, 100)["east"]], ["-180.0", "180.0"])
        // Across the date line the west is the greater one.
        for (west, east) in [(170.0, 190.0), (-190.0, -170.0)] {
            XCTAssertEqual([sent(west, east)["west"], sent(west, east)["east"]], ["170.0", "-170.0"])
        }
        XCTAssertEqual([sent(0, 1)["south"], sent(0, 1)["north"]], ["-90.0", "90.0"])
        XCTAssertEqual([sent(-300, 300), sent(-124.8, -66.9), sent(0, 0.00001)].map { $0["mapZoom"] }, ["0", "4", "20"])
    }

    // MARK: Search this area

    func testAnAreaIsARoundedMiddleAndAReach() {
        let area = MapBox(west: -87.71234, south: 41.81234, east: -87.61234, north: 41.91234)
        XCTAssertEqual(area.circle, MapCircle(center: GeoPoint(latitude: 41.86, longitude: -87.66), radiusKm: 8))
        XCTAssertNil(MapMove.start.box?.circle, "wider than the API searches")
        XCTAssertEqual(MapBox(west: 179.5, south: 51, east: 180.5, north: 52).circle?.center.longitude, -180)
    }

    @MainActor func testTheAreaReplacesTheZIPAndIsNotCached() async throws {
        let body = try fixture("discovery-resources-nearby")
        PublicStub.answer = { _ in PublicStub.Answer(body: body) }
        let circle = MapCircle(center: GeoPoint(latitude: 41.86, longitude: -87.66), radiusKm: 8)
        let found = try await repository().load(query { $0.mapCircle = circle })
        XCTAssertNil(found.savedBecause)
        let sent = try XCTUnwrap(asked("/api/query/directory").first)
        XCTAssertEqual([sent["latitude"], sent["longitude"], sent["radiusKm"]], ["41.86", "-87.66", "8.0"])
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.path))
        XCTAssertThrowsError(try query { ($0.mapCircle, $0.postalCode) = (circle, "60608") }
            .url(base: site) { try Self.geography.get() })
    }

    // MARK: The map beside the list

    /// What the server answers for the map and for one listing.
    private func serve(_ map: Data?, listing: @escaping (String) -> PublicStub.Answer = { _ in PublicStub.Answer(status: 500) }) throws {
        let files = try fixture("map-files")
        PublicStub.answer = { request in
            switch request.url?.path {
            case "/map-files.json": PublicStub.Answer(body: files)
            case "/api/query/directory-resource": listing(request.url?.absoluteString ?? "")
            default: map.map { PublicStub.Answer(body: $0) } ?? PublicStub.Answer(status: 503)
            }
        }
    }

    @MainActor private func model() -> PlaceMapModel {
        PlaceMapModel(repository: repository(), site: site, api: PublicStub.api())
    }

    @MainActor private func settle(_ model: PlaceMapModel) async {
        await model.finding?.value
        await model.placing?.value
        await model.reading?.value
        await model.opening?.value
    }

    /// A model whose map stands still over `view`.
    @MainActor private func shown(_ query: DiscoveryQuery) async -> PlaceMapModel {
        let model = model()
        model.show(query)
        model.moved(MapCamera(latitude: 42, longitude: -87.5, zoom: 8), view)
        model.arrived(.start)
        await settle(model)
        return model
    }

    @MainActor private func ids(_ model: PlaceMapModel) -> [String] {
        guard case .pins(let pins)? = model.overlay else { return ["no pins at all"] }
        return pins.map(\.id)
    }

    @MainActor func testAnEndedApprovalRemovesItsPinWithTheNextRead() async throws {
        try serve(fixture("resource-map"))
        let model = await shown(query())
        XCTAssertEqual(asked("/api/query/resource-map").count, 1, "a map that comes to rest is read once")
        XCTAssertTrue(ids(model).contains(kitchen))
        XCTAssertEqual(ids(model).count, 3)

        try serve(withdrawn())
        // Leaving the map removes everything at once.
        model.hide()
        XCTAssertEqual(ids(model), [])
        XCTAssertNil(model.found)
        model.show(query())
        await settle(model)
        XCTAssertEqual(ids(model).count, 2)
        XCTAssertFalse(ids(model).contains(kitchen))
        XCTAssertEqual(model.found?.others, 3)
    }

    @MainActor func testAFailedReadOrAnotherSearchLeavesNoOldPins() async throws {
        try serve(fixture("resource-map"))
        let model = await shown(query())
        try serve(nil)
        model.moved(MapCamera(latitude: 42, longitude: -87.5, zoom: 9), MapBox(west: -88, south: 41.5, east: -87, north: 42.5))
        await settle(model)
        XCTAssertTrue(model.placesFailed && model.hasProblem)
        XCTAssertEqual(ids(model), [])
        try serve(fixture("resource-map"))
        model.retry()
        await settle(model)
        XCTAssertFalse(model.hasProblem)
        XCTAssertEqual(ids(model).count, 3)
        XCTAssertEqual(model.attempt, 0, "the map itself did not fail")

        model.show(query { $0.category = "clinic" })
        XCTAssertEqual(ids(model), [])
        await settle(model)
        XCTAssertEqual(asked("/api/query/resource-map").last?["category"], "clinic")
        // An answer that comes after the map was left is dropped.
        model.show(query())
        model.hide()
        await settle(model)
        XCTAssertNil(model.found)
    }

    @MainActor func testAZIPSearchIsReadWhereItLooks() async throws {
        try serve(fixture("resource-map"))
        let model = model()
        model.show(query { ($0.postalCode, $0.radiusKm) = ("60608", 111) })
        await model.placing?.value
        let box = try XCTUnwrap(model.move?.box)
        XCTAssertEqual(box.north - box.south, 2, accuracy: 0.001)
        // Without a drawn map the places of that area are listed all the same.
        model.unavailable()
        await settle(model)
        XCTAssertEqual(model.view, box)
        XCTAssertEqual(asked("/api/query/resource-map").map { $0["west"] }, ["\(box.west)"], "never the whole country first")
        XCTAssertEqual(model.found?.mapped, 6)
        let county = try await repository().searchedBox(query { $0.county = "Cook County, Illinois" })
        XCTAssertTrue(try XCTUnwrap(county).meets(box))
    }

    @MainActor func testASharedAddressIsReadAgainWithoutThePlacesThatAreGone() async throws {
        let listing = String(decoding: try fixture("listing-detail"), as: UTF8.self)
        try serve(fixture("resource-map")) { url in
            url.contains("fictional-library") ? PublicStub.Answer(status: 404)
                : PublicStub.Answer(body: Data(listing.replacingOccurrences(of: kitchen, with: clinic).utf8))
        }
        let model = await shown(query())
        let cell = try XCTUnwrap(model.found?.cells.first { $0.count == 2 })
        model.open(cell)
        XCTAssertEqual(model.address?.places.map(\.id), [clinic, library])
        await settle(model)
        XCTAssertEqual(model.address?.places.map(\.id), [clinic])
        XCTAssertEqual(model.address?.places.first?.listing?.source?.name, "Fictional source")
        XCTAssertEqual(model.address?.count, 1)
        XCTAssertFalse(try XCTUnwrap(model.address).hasMore)

        // Back from one of its listings the address is open again, unless it is gone.
        model.hide()
        XCTAssertNil(model.address)
        model.show(query())
        await settle(model)
        XCTAssertEqual(model.address?.cell, cell)
        try serve(answer(all: { $0["cells"] = [[String: Any]]() }))
        model.hide()
        model.show(query())
        await settle(model)
        XCTAssertNil(model.address)
        model.open(cell)
        await settle(model)
        XCTAssertEqual(model.address?.places.map(\.failed), [true, true], "a failed read is said, not hidden")
    }

    @MainActor func testAGroupZoomsInUntilTheMapCannot() async throws {
        try serve(fixture("resource-map"))
        let model = await shown(query())
        let group = try XCTUnwrap(model.found?.cells.first { $0.members.isEmpty })
        XCTAssertFalse(model.isTooClose(group))
        model.zoom(to: group)
        XCTAssertEqual(model.move, MapMove(box: group.box.roomy, zoom: 9))
        for _ in 0..<20 { model.zoom(by: 1) }
        XCTAssertEqual(model.move, MapMove(zoom: 18))
        model.moved(MapCamera(latitude: 42.3, longitude: -87, zoom: 18), view)
        XCTAssertTrue(model.isTooClose(group))
        XCTAssertFalse(model.isTooClose(try XCTUnwrap(model.found?.cells.last)))
        model.hide()
    }
}
