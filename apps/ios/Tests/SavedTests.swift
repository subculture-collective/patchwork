import XCTest
@testable import PatchworkCore

private let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
    .appendingPathComponent("../../../packages").standardizedFileURL
private let geographyDirectory = packages.appendingPathComponent("at-lexicons/src")

/// The list, the inputs and the refusals are the ones the server's own test produced.
@MainActor
final class SavedTests: XCTestCase {
    /// What the server answers, in order. Nil, and an empty queue, is a connection that drops.
    private var queue: [(Int, String)?] = []
    private var places: PublicGeography!

    override func setUp() async throws {
        places = try PublicGeography(directory: geographyDirectory)
        queue = []
        StubServer.calls = []
        StubServer.answer = { _ in
            guard !self.queue.isEmpty, let answer = self.queue.removeFirst() else { throw URLError(.notConnectedToInternet) }
            return answer
        }
    }

    private var api: SavedAPI {
        SavedAPI(member: MemberAPI(http: StubServer.http(), token: { "session" }, refused: {}))
    }

    private func list() -> SavedList {
        let places = places
        return SavedList(api: api) { places }
    }

    private func fixture(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(StubServer.fixture(name).utf8)) as? [String: Any])
    }

    private func answer(_ object: Any, _ status: Int = 200) throws {
        queue.append((status, String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)))
    }

    private func answerList() throws { queue.append((200, try StubServer.fixture("saved-discovery"))) }

    private func answer(change name: String) throws {
        try answer(XCTUnwrap(fixture("saved-discovery-changes")[name]))
    }

    private func refuse(_ name: String) throws {
        let refusals = try XCTUnwrap(fixture("saved-discovery-changes")["refusals"] as? [String: [String: Any]])
        let refusal = try XCTUnwrap(refusals[name])
        try answer(["error": ["code": XCTUnwrap(refusal["code"]), "message": "fictional"]],
                   XCTUnwrap(refusal["status"] as? Int))
    }

    private func drop() { queue.append(nil) }

    private func opened(_ json: String) throws -> OpenedSearch? {
        try JSONDecoder().decode(SavedSearch.self, from: Data(json.utf8)).opened(places)
    }

    private func json(_ input: some Encodable) throws -> NSDictionary {
        try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(input)) as? NSDictionary)
    }

    // MARK: The list

    func testReadsTheListAndOpensWhatWasSavedOnTheWebWithTheSameFilters() async throws {
        try answerList()
        let list = list()
        list.reload()
        await list.working?.value

        let rows = try XCTUnwrap(list.rows)
        XCTAssertEqual(StubServer.calls.map { "\($0.method) \($0.path)" }, ["GET /api/account/saved-discovery"])
        XCTAssertEqual(rows.map(\.item.name), ["Fictional Community Kitchen", "", "", "", ""])
        XCTAssertEqual(rows.map(\.item.alertsEnabled), [true, false, false, true, false])
        XCTAssertNil(rows[0].search)

        var postal = DiscoveryQuery(.resources)
        postal.search = "fictional pantry"
        postal.postalCode = "60601"
        postal.radiusKm = 50
        postal.service = "food"
        postal.program = "wic"
        postal.includeLibraries = true
        XCTAssertEqual(rows[2].search, OpenedSearch(query: postal))

        // Saved on the web: a status changes nothing for resources there either.
        var point = DiscoveryQuery(.resources)
        point.savedCenter = GeoPoint(latitude: 41.89, longitude: -87.62)
        point.radiusKm = 17
        point.category = "food-bank"
        XCTAssertEqual(rows[3].search, OpenedSearch(query: point, rounded: true))

        var requests = DiscoveryQuery(.requests)
        requests.category = "food"
        requests.status = "open"
        requests.urgency = 3
        XCTAssertEqual(rows[4].search, OpenedSearch(query: requests))
    }

    func testNamesWhatItCannotUseAndRefusesAnUnknownSearch() throws {
        let search = try XCTUnwrap(opened("""
            {"resourceService": "pet-care", "sortedBy": "name", "center": {"lat": 999, "lng": 0},
             "includeLibraries": "yes", "text": "\(String(repeating: "a", count: 121))"}
            """))
        XCTAssertEqual(search.leftOut, [
            LeftOut(field: "center"), LeftOut(field: "includeLibraries"), LeftOut(field: "sortedBy"),
            LeftOut(field: "text"), LeftOut(field: "resourceService", value: "pet-care")
        ])
        XCTAssertEqual(search.query.search.count, 120)
        XCTAssertEqual(search.query.service, "")
        XCTAssertNil(search.query.savedCenter)
        // Every status, as on the web, when none was saved.
        XCTAssertEqual(try opened(#"{"nearbyIntent": "requests"}"#)?.query.status, "")
        XCTAssertNil(try opened(#"{"nearbyIntent": "volunteers"}"#))
    }

    // MARK: Saving

    func testSavesThePublicAreaAndNeverAnExactPosition() throws {
        let inputs = try fixture("saved-discovery-inputs")
        func expect(_ name: String, _ input: SaveInput) throws {
            XCTAssertEqual(try json(input), try XCTUnwrap(inputs[name] as? NSDictionary), name)
        }
        func search(_ position: GeoPoint? = nil, _ change: (inout DiscoveryQuery) -> Void) throws -> SaveInput {
            var query = DiscoveryQuery(.resources)
            change(&query)
            return .search(try query.savedSearch(position: position) { places })
        }

        try expect("resource", .resource(
            "at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen"))
        try expect("postalSearch", search {
            $0.postalCode = "60601"
            $0.radiusKm = 50
            $0.search = " fictional pantry "
            $0.category = "food-bank"
            $0.service = "food"
            $0.program = "wic"
            $0.includeLibraries = true
        })
        try expect("countySearch", search { $0.county = "Cook County, Illinois" })
        // A made-up reading: only its rounding is stored.
        let position = GeoPoint(latitude: 41.88123, longitude: -87.62999)
        try expect("positionSearch", search(position) { _ in })
        let onMap = try search { $0.mapCircle = MapCircle(center: .coarse(latitude: 41.86, longitude: -87.66), radiusKm: 8) }
        XCTAssertEqual((try json(onMap)["search"] as? NSDictionary)?["radiusMeters"] as? Int, 8000)

        // A county this app saved opens as that county again.
        let county = try XCTUnwrap(inputs["countySearch"] as? [String: Any])["search"] as Any
        let data = try JSONSerialization.data(withJSONObject: county)
        let again = try XCTUnwrap(JSONDecoder().decode(SavedSearch.self, from: data).opened(places))
        XCTAssertEqual(again.query.county, "Cook County, Illinois")
        XCTAssertNil(again.query.savedCenter)

        XCTAssertThrowsError(try search { $0.search = String(repeating: "a", count: 121) }) {
            XCTAssertEqual($0 as? SaveRefusal, .textTooLong)
        }
    }

    func testASearchAroundASavedPointIsSentAndNeverCached() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let body = Data(try StubServer.fixture("discovery-resources-nearby").utf8)
        PublicStub.requests = []
        PublicStub.answer = { _ in PublicStub.Answer(body: body) }
        let repository = DiscoveryRepository(baseURL: URL(string: "https://api.example.test")!,
                                             geographyDirectory: geographyDirectory, api: PublicStub.api(),
                                             cache: DiscoveryCache(directory: directory))
        var query = DiscoveryQuery(.resources)
        query.savedCenter = GeoPoint(latitude: 41.89, longitude: -87.62)
        _ = try await repository.load(query)

        let sent = PublicStub.requests.last?.url?.query ?? ""
        XCTAssertTrue(sent.contains("latitude=41.89&longitude=-87.62&radiusKm=20.0"), sent)
        XCTAssertEqual((try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? [], [])
    }

    func testARefusedSaveIsSaidAndALostAnswerRepeatsItsKey() async throws {
        let control = SaveControl()
        func save() async {
            control.save({ .resource("at://did:plc:fictional/app.patchwork.directory.resource/kitchen") }, with: api)
            await control.working?.value
        }
        drop()
        await save()
        XCTAssertEqual(control.message, "member.offline")
        try refuse("limit")
        await save()
        XCTAssertEqual(control.message, "saved.limit")
        XCTAssertFalse(control.saved)
        try answer(change: "saved")
        await save()
        XCTAssertEqual(control.message, "saved.confirmed")
        XCTAssertTrue(control.saved)
        await save()

        let keys = StubServer.calls.compactMap { $0.headers["Idempotency-Key"] }
        XCTAssertEqual(keys.count, 3)
        XCTAssertEqual(keys[0], keys[1])
        XCTAssertNotEqual(keys[1], keys[2])
        XCTAssertEqual(StubServer.calls.map(\.method), ["PUT", "PUT", "PUT"])
    }

    // MARK: Changes

    func testEveryChangeIsReadBackAndARetryRepeatsItsKey() async throws {
        let list = list()
        let id = "5a0c1f7e-9b1d-4f0a-8a11-000000000002"
        func turnOn() async {
            list.setAlerts(id, true)
            await list.working?.value
        }
        try answerList()
        list.reload()
        await list.working?.value

        // No answer: the list is read again, and shows what the server has.
        drop()
        try answerList()
        await turnOn()
        XCTAssertEqual(list.notice, "member.offline")
        XCTAssertEqual(list.rows?[1].item.alertsEnabled, false)

        try answer(change: "alerts")
        try answerList()
        await turnOn()
        XCTAssertNil(list.notice)

        try refuse("itemGone")
        try answerList()
        list.remove(id)
        await list.working?.value
        XCTAssertEqual(list.notice, "saved.itemGone")

        // What could not be read again is not left on the screen as current.
        try answer(change: "removed")
        list.remove(id)
        await list.working?.value
        XCTAssertNil(list.rows)
        XCTAssertEqual(list.loadFailure, "member.offline")

        let changes = StubServer.calls.filter { $0.method != "GET" }
        XCTAssertEqual(changes.map { "\($0.method) \($0.path)" },
                       ["PUT /api/account/saved-discovery/alerts", "PUT /api/account/saved-discovery/alerts",
                        "DELETE /api/account/saved-discovery", "DELETE /api/account/saved-discovery"])
        XCTAssertEqual(changes[0].headers["Idempotency-Key"], changes[1].headers["Idempotency-Key"])
        XCTAssertNotEqual(changes[2].headers["Idempotency-Key"], changes[3].headers["Idempotency-Key"])
        XCTAssertEqual(changes[0].body as NSDictionary, ["id": id, "enabled": true])
        XCTAssertEqual(changes[2].body as NSDictionary, ["id": id])
    }
}
