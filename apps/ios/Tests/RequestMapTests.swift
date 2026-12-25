import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")
private let boundsFile = packages.appendingPathComponent("mobile-map/assets/map/state-bounds.json")
private let site = URL(string: "https://web.example.test")!
private let everywhere = MapBox(west: -180, south: -90, east: 180, north: 90)

private func fixture(_ name: String) throws -> Data {
    try Data(contentsOf: packages.appendingPathComponent("mobile-contracts/fixtures/\(name).json"))
}

final class RequestMapTests: XCTestCase {
    private static let geography = Result { try PublicGeography(directory: geographyDirectory) }
    private static let known = Result { try MapPlaces(geography.get(), bounds: MapBox.states(boundsFile)) }

    override func setUp() {
        PublicStub.requests = []
        PublicStub.answer = { _ in PublicStub.Answer() }
    }

    override func tearDown() {
        MapRequests.access = nil
        MapRequests.session = PublicAPI.anonymous
    }

    private func areas() throws -> MapAreas { try Self.known.get().areas(MapCounts.decode(fixture("request-map"))) }

    private func counted(_ areas: MapAreas, _ level: MapLevel) -> [String: Int] {
        Dictionary(uniqueKeysWithValues: areas[level].map { ($0.id, $0.count) })
    }

    // MARK: Areas

    func testCountsAddUpFromZIPsAndCountiesToStates() throws {
        let areas = try areas()
        XCTAssertEqual(counted(areas, .states), ["17": 17, "55": 5, "15": 2])
        XCTAssertEqual(counted(areas, .counties), ["17031": 16, "17097": 1, "55079": 5, "15003": 2])
        XCTAssertEqual(counted(areas, .zips), ["60608": 4, "60622": 2, "60647": 7, "53202": 5, "96813": 2])
        XCTAssertEqual(areas.countyOnly, 4)
        XCTAssertEqual([areas.total, areas.located], [26, 24])
        XCTAssertEqual(areas[.states].first?.label, "Illinois")
        XCTAssertEqual(areas[.zips].first?.label, "60647, Cook County, Illinois")
    }

    func testEveryAreaStandsAtItsPublishedReferencePoint() throws {
        // The cells' own points are rounded; none of them is drawn.
        for area in try areas()[.zips] {
            let published = try XCTUnwrap(Self.geography.get().postalPoint(area.id))
            XCTAssertEqual([area.latitude, area.longitude], [published.latitude, published.longitude])
        }
    }

    func testUnknownPlacesAreLeftOutAndMalformedCountsAreRefused() throws {
        func decode(_ change: (inout [String: Any]) -> Void) throws -> MapCounts {
            var answer = try XCTUnwrap(JSONSerialization.jsonObject(with: fixture("request-map")) as? [String: Any])
            var aggregates = try XCTUnwrap(answer["aggregates"] as? [String: Any])
            change(&aggregates)
            answer["aggregates"] = aggregates
            return try MapCounts.decode(JSONSerialization.data(withJSONObject: answer))
        }
        let cell: [String: Any] = ["latitude": 1, "longitude": 1, "radiusKm": 2, "future": true]
        let unknown = try decode { $0["cells"] = [
            cell.merging(["count": 3, "postalCode": "00000", "countyId": NSNull()]) { $1 },
            cell.merging(["count": 3, "postalCode": NSNull(), "countyId": "99999"]) { $1 },
        ] }
        XCTAssertEqual(counted(try Self.known.get().areas(unknown), .states), [:])
        XCTAssertThrowsError(try decode { $0["locatedRequestCount"] = 27 })
        XCTAssertThrowsError(try decode { $0["cells"] = [cell.merging(["count": -1]) { $1 }] })
        XCTAssertThrowsError(try decode { $0["cells"] = nil })
    }

    func testLevelsStartOneZoomLowerThanOnTheWeb() {
        XCTAssertEqual([0, 5.99, 6, 8.99, 9].map(MapLevel.at), [.states, .states, .counties, .counties, .zips])
    }

    func testOnlyStatesOnScreenNeedBoundaryFiles() throws {
        let places = try Self.known.get()
        func states(_ west: Double, _ south: Double, _ east: Double, _ north: Double) -> Set<String> {
            places.states(in: MapBox(west: west, south: south, east: east, north: north))
        }
        XCTAssertEqual(states(-88.5, 41.5, -87, 42.6), ["17", "18", "26", "55"])
        // Alaska reaches over the date line, whichever way the map counts its degrees.
        XCTAssertEqual(states(172, 52, 174, 53), ["02"])
        XCTAssertEqual(states(-188, 52, -186, 53), ["02"])
        XCTAssertEqual(states(-40, 30, -39, 31), [])
    }

    func testEveryStateHasAPointInsideItsOwnBounds() throws {
        let bounds = try MapBox.states(boundsFile)
        XCTAssertEqual(bounds.count, 56)
        for (id, box) in bounds {
            let state = try XCTUnwrap(Self.known.get().area(.states, id))
            XCTAssertTrue(box.meets(MapBox(west: state.longitude, south: state.latitude,
                                           east: state.longitude, north: state.latitude)), state.label)
        }
    }

    func testTheListOffersWhatIsInsideTheOpenAreaOrOnScreen() throws {
        let (areas, places) = (try areas(), try Self.known.get())
        func ids(_ level: MapLevel, _ focus: MapArea?, _ view: MapBox?) -> Set<String> {
            Set(areas.listed(level, in: focus, view: view).map(\.id))
        }
        let elsewhere = MapBox(west: 0, south: 0, east: 1, north: 1)
        XCTAssertEqual(ids(.states, nil, elsewhere), ["17", "55", "15"])
        XCTAssertEqual(ids(.counties, places.area(.states, "17"), nil), ["17031", "17097"])
        XCTAssertEqual(ids(.zips, places.area(.counties, "17031"), elsewhere), ["60608", "60622", "60647"])
        XCTAssertEqual(ids(.zips, nil, MapBox(west: -88.2, south: 42.9, east: -87.8, north: 43.2)), ["53202"])
        // With no map there is no screen to compare with, so everything is offered.
        XCTAssertEqual(ids(.zips, nil, nil).count, 5)
    }

    // MARK: Files

    private func files(_ archive: Any, _ boundaries: Any = "/geography/census2020") async throws -> MapFiles {
        let body = try JSONSerialization.data(withJSONObject: ["archive": archive, "boundaries": boundaries])
        PublicStub.answer = { _ in PublicStub.Answer(body: body) }
        return try await MapFiles.load(from: site, api: PublicStub.api())
    }

    func testMapFilesAreReadFromTheWebAppsOwnSite() async throws {
        let answer = try fixture("map-files")
        PublicStub.answer = { _ in PublicStub.Answer(body: answer) }
        let files = try await MapFiles.load(from: XCTUnwrap(URL(string: "https://web.example.test/")), api: PublicStub.api())
        XCTAssertEqual(PublicStub.requests.map(\.url?.absoluteString), ["https://web.example.test/map-files.json"])
        XCTAssertTrue(files.archive.absoluteString.hasPrefix("https://web.example.test/tiles/us."))
        XCTAssertEqual(files.boundary("17-zip").absoluteString, "https://web.example.test/geography/census2020/17-zip.json")
    }

    func testMapFilesOnAnotherSiteAreRefused() async throws {
        let paths: [Any] = ["//tiles.example/us.pmtiles", "https://tiles.example/us.pmtiles", "/\\tiles.example/us.pmtiles",
                            "tiles/us.pmtiles", "/", "", "/tiles/../us.pmtiles", "/tiles//us.pmtiles", "/tiles/us.pmtiles?x=1",
                            "/tiles/us.pmtiles#x", "/%2F/tiles.example", " /tiles/us.pmtiles", "/tiles/us.pmtiles\n",
                            "/@tiles.example/us", "/tiles/ús.pmtiles", NSNull(), 7]
        for path in paths {
            for (archive, boundaries) in [(path, "/geography"), ("/tiles/us.pmtiles", path)] as [(Any, Any)] {
                let refused = try? await files(archive, boundaries)
                XCTAssertNil(refused, "\(path)")
            }
        }
        for status in [302, 404, 500] {
            PublicStub.answer = { _ in PublicStub.Answer(status: status) }
            let refused = try? await MapFiles.load(from: site, api: PublicStub.api())
            XCTAssertNil(refused, "\(status)")
        }
    }

    /// What the SDK gets for a request, and what the map hears about it.
    private func sdk(_ url: URL, _ files: MapFiles, _ answer: PublicStub.Answer) async throws -> (Int, String, Bool?) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [PublicStub.self]
        MapRequests.session = PublicAPI.makeSession(configuration)
        PublicStub.answer = { _ in answer }
        var heard: Bool?
        MapRequests.access = MapRequests.Access(files: files) { file, read in
            XCTAssertEqual(file, url)
            heard = read
        }
        var request = URLRequest(url: url)
        request.setValue("Fictional phone", forHTTPHeaderField: "User-Agent")
        request.setValue("bytes=0-9", forHTTPHeaderField: "Range")
        request.setValue("a=b", forHTTPHeaderField: "Cookie")
        let (data, response) = try await URLSession(configuration: MapRequests.configuration).data(for: request)
        return ((response as? HTTPURLResponse)?.statusCode ?? 0, String(decoding: data, as: UTF8.self), heard)
    }

    func testTheMapReadsItsOwnFilesOnlyAndSaysNothingAboutThePhone() async throws {
        let files = try await files("/tiles/us.pmtiles")
        PublicStub.requests = []
        var (status, body, heard) = try await sdk(files.archive, files, .init(status: 206, body: Data("PMTiles".utf8)))
        XCTAssertEqual([status], [206])
        XCTAssertEqual(body, "PMTiles")
        XCTAssertEqual(heard, true)
        let sent = try XCTUnwrap(PublicStub.requests.first)
        XCTAssertEqual(sent.value(forHTTPHeaderField: "Range"), "bytes=0-9")
        XCTAssertEqual(sent.value(forHTTPHeaderField: "User-Agent"), "Patchwork")
        XCTAssertNil(sent.value(forHTTPHeaderField: "Cookie"))

        (status, body, heard) = try await sdk(files.boundary("states"), files, .init(body: Data("{}".utf8)))
        XCTAssertEqual([status], [200])
        XCTAssertEqual(heard, true)

        PublicStub.requests = []
        for path in ["/private", "/geography/census2020/a/b.json", "/geography/census2020/states.json?x=1"] {
            let other = try XCTUnwrap(URL(string: site.absoluteString + path))
            (status, body, heard) = try await sdk(other, files, .init())
            XCTAssertEqual([status], [404], path)
            XCTAssertNil(heard, path)
        }
        XCTAssertTrue(PublicStub.requests.isEmpty)
    }

    func testAServerWithoutRangesCannotSendTheWholeArchive() async throws {
        let files = try await files("/tiles/us.pmtiles")
        var (status, body, heard) = try await sdk(files.archive, files, .init(body: Data("the whole country".utf8)))
        XCTAssertEqual([status], [404])
        XCTAssertEqual(body, "")
        XCTAssertEqual(heard, false)
        for code in [302, 404, 500] {
            (status, body, heard) = try await sdk(files.boundary("states"), files, .init(status: code))
            XCTAssertEqual([status], [code == 302 ? 404 : code])
            XCTAssertEqual(heard, false)
        }
    }

    // MARK: The map beside the list

    @MainActor private func model() -> RequestMapModel {
        let repository = DiscoveryRepository(baseURL: URL(string: "https://api.example.test/api")!,
                                             geographyDirectory: geographyDirectory, api: PublicStub.api())
        return RequestMapModel(repository: repository, site: site, stateBounds: boundsFile, api: PublicStub.api())
    }

    private func answer(map: Int = 200, files: Int = 200) throws {
        let (counts, paths) = (try fixture("request-map"), try fixture("map-files"))
        PublicStub.answer = { request in
            request.url?.path == "/map-files.json"
                ? PublicStub.Answer(status: files, body: paths) : PublicStub.Answer(status: map, body: counts)
        }
    }

    @MainActor private func open(_ model: RequestMapModel, _ query: DiscoveryQuery) async {
        model.open(query)
        await model.finding?.value
        await model.counting?.value
    }

    @MainActor func testTheCountsUseTheListsFilters() async throws {
        try answer()
        let model = model()
        var query = DiscoveryQuery(.offers)
        query.search = "rice"
        query.postalCode = "60608"
        query.category = "food"
        query.page = 3
        query.urgency = 3
        query.maxAgeHours = 24
        await open(model, query)
        let url = try XCTUnwrap(PublicStub.requests.compactMap(\.url).first { $0.path == "/api/query/map" })
        let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
        XCTAssertEqual(Dictionary(uniqueKeysWithValues: items.map { ($0.name, $0.value) }), [
            "searchText": "rice", "page": "1", "pageSize": "1", "dataset": "all", "status": "open", "postType": "offer",
            "postalCode": "60608", "minimumUrgency": "medium", "freshnessHours": "24", "category": "food",
        ])
        XCTAssertEqual(model.areas?.total, 26)

        // Another page of the same search is not counted again.
        let count = PublicStub.requests.count
        query.page = 4
        await open(model, query)
        XCTAssertEqual(PublicStub.requests.count, count)
    }

    @MainActor func testAStateOpensItsCountiesThenTheirZIPs() async throws {
        try answer()
        let model = model()
        await open(model, DiscoveryQuery())
        XCTAssertEqual(model.level, .states)
        XCTAssertNil(model.drawing, "nothing is drawn before the first view")
        model.arrived(.start)
        model.moved(MapCamera(latitude: 38, longitude: -96, zoom: 3), everywhere)
        XCTAssertEqual(model.drawing?.counties, [])
        XCTAssertEqual(model.drawing?.areas.map(\.id), ["17", "55", "15"])

        try model.open(XCTUnwrap(model.area(.states, "17")))
        XCTAssertEqual(model.listed.map(\.id), ["17031", "17097"])
        // The view is still the old one, so no boundary file is asked for by it.
        XCTAssertNil(model.drawing)
        let illinois = MapBox(west: -91.6, south: 36.9, east: -87, north: 42.6)
        model.moved(MapCamera(latitude: 40, longitude: -89, zoom: 6.1), illinois)
        try model.arrived(XCTUnwrap(model.move))
        XCTAssertEqual(model.drawing?.selected, "17")
        XCTAssertEqual(model.drawing?.zips, [])
        XCTAssertTrue(model.drawing?.counties.contains("17") ?? false)
        XCTAssertFalse(model.drawing?.counties.contains("06") ?? true)

        try model.open(XCTUnwrap(model.area(.counties, "17031")))
        model.moved(MapCamera(latitude: 41.8, longitude: -87.7, zoom: 9.1),
                    MapBox(west: -88.2, south: 41.5, east: -87.3, north: 42.1))
        try model.arrived(XCTUnwrap(model.move))
        XCTAssertEqual(model.drawing?.zips, ["17"])
        XCTAssertEqual(Set(model.listed.map(\.id)), ["60608", "60622", "60647"])

        model.show(.counties)
        XCTAssertEqual(model.focus?.id, "17")
        // An open area that is no longer on screen is closed.
        model.moved(MapCamera(latitude: 21, longitude: -157, zoom: 7), MapBox(west: -160, south: 19, east: -155, north: 23))
        XCTAssertNil(model.focus)
        XCTAssertEqual(model.listed.map(\.id), ["15003"])
    }

    @MainActor func testTheMapGoesToTheListsZIPOrCounty() async throws {
        try answer()
        let model = model()
        var query = DiscoveryQuery()
        query.postalCode = "60647"
        await open(model, query)
        XCTAssertEqual(model.zip?.id, "60647")
        XCTAssertEqual(model.focus?.id, "17031")
        XCTAssertEqual(model.level, .zips)
        XCTAssertEqual(model.move, MapMove(box: model.zip?.box, zoom: 9.1))
        query.postalCode = ""
        query.county = "Milwaukee County, Wisconsin"
        await open(model, query)
        XCTAssertNil(model.zip)
        XCTAssertEqual(model.focus?.id, "55079")
    }

    @MainActor func testZoomButtonsStayWithinTheMap() async throws {
        let model = model()
        model.arrived(.start)
        model.zoom(by: 1)
        XCTAssertNil(model.move, "there is no place to zoom from yet")
        model.moved(MapCamera(latitude: 40, longitude: -89, zoom: 13.5), everywhere)
        model.zoom(by: 1)
        XCTAssertEqual(model.move, MapMove(zoom: 14))
        for _ in 0..<20 { model.zoom(by: -1) }
        XCTAssertEqual(model.move, MapMove(zoom: 1))
    }

    @MainActor func testFailuresAreSaidAndCanBeTriedAgain() async throws {
        try answer(map: 500, files: 404)
        let model = model()
        await open(model, DiscoveryQuery())
        XCTAssertTrue(model.isUnavailable && model.countsFailed)
        try answer()
        model.retry()
        await model.finding?.value
        await model.counting?.value
        XCTAssertFalse(model.hasProblem)
        XCTAssertEqual(model.attempt, 1)
        XCTAssertEqual(model.areas?.total, 26)

        let files = try XCTUnwrap(model.files)
        model.read(files.boundary("states"), false)
        XCTAssertTrue(model.boundariesFailed && !model.tilesFailed)
        model.read(files.boundary("states"), true)
        XCTAssertFalse(model.hasProblem)
        // A drawn map stays when a later part of the base map fails; one that never drew is given up.
        model.drawn()
        model.read(files.archive, false)
        XCTAssertTrue(model.tilesFailed && !model.isUnavailable)
        model.started()
        model.read(files.archive, false)
        XCTAssertTrue(model.isUnavailable)
        XCTAssertEqual(model.listed.count, 3, "the areas stay")
    }
}
