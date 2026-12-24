import XCTest
@testable import PatchworkCore

@MainActor
final class TravelTests: XCTestCase {
    /// 14:47:30 in Chicago.
    private let now = ISO8601DateFormatter().date(from: "2026-11-17T20:47:30Z")!
    private let here = GeoPoint.coarse(latitude: 41.87811, longitude: -87.62977)
    private let phone = StandInLocation()
    private var answers: [(Int, String)] = []
    private var requests: [String: Any] = [:]
    private var uri = ""

    override func setUp() async throws {
        StubServer.calls = []
        answers = []
        StubServer.answer = { _ in
            guard !self.answers.isEmpty else { throw URLError(.networkConnectionLost) }
            return self.answers.removeFirst()
        }
        phone.answer = .success(here)
        requests = try json("travel-requests")
        uri = try XCTUnwrap(try sample("departAt")["resourceUri"] as? String)
    }

    private func json(_ name: String) throws -> [String: Any] {
        let data = Data(try StubServer.fixture(name).utf8)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    private func sample(_ name: String) throws -> [String: Any] {
        try XCTUnwrap(requests[name] as? [String: Any])
    }

    private func planner() -> TripPlanner {
        TripPlanner(api: TravelAPI(http: StubServer.http()), position: phone, now: now)
    }

    private func planned(_ planner: TripPlanner) async {
        planner.plan(to: uri)
        await planner.settle()
    }

    func testTheRequestsAndTheAnswerMatchTheSharedFixtures() async throws {
        let api = TravelAPI(http: StubServer.http())
        for name in ["departAt", "arriveBy"] {
            let expected = try sample(name)
            let origin = try XCTUnwrap(expected["origin"] as? [String: Double])
            let time = try XCTUnwrap((expected["dateTime"] as? String).flatMap(PublicTime.date))
            let choices = TripChoices(time: time, walkOnly: expected["mode"] as? String == "walk",
                                      arriveBy: expected["arriveBy"] as? Bool == true,
                                      wheelchair: expected["wheelchair"] as? Bool == true)
            answers.append((200, try StubServer.fixture("travel-plan")))
            let trips = try await api.plan(
                resourceURI: uri,
                origin: GeoPoint(latitude: try XCTUnwrap(origin["latitude"]), longitude: try XCTUnwrap(origin["longitude"])),
                choices: choices)
            let call = try XCTUnwrap(StubServer.calls.last)
            XCTAssertEqual(call.method, "POST")
            XCTAssertEqual(call.path, "/api/travel/plan")
            XCTAssertNil(call.headers["Authorization"])
            XCTAssertEqual(call.body as NSDictionary, expected as NSDictionary)
            XCTAssertEqual(trips.map(\.durationSeconds), [1500, 3600])
            XCTAssertEqual(trips[0].legs.map(\.mode), ["WALK", "BUS", "WALK"])
            XCTAssertEqual(trips[0].legs.map(\.route), ["", "22", ""])
            XCTAssertEqual(trips[0].legs[1].to, "Example Avenue & 9th Street")
            XCTAssertEqual(trips[0].start, PublicTime.date("2026-11-17T21:08:00Z"))
        }
    }

    func testTheCoveredAreaIsTheServers() throws {
        let area = try XCTUnwrap(requests["coveredArea"] as? [String: [Double]])
        XCTAssertEqual(area["latitude"], [CoveredArea.latitude.lowerBound, CoveredArea.latitude.upperBound])
        XCTAssertEqual(area["longitude"], [CoveredArea.longitude.lowerBound, CoveredArea.longitude.upperBound])
    }

    func testTheFirstTimeIsAQuarterOfAnHourAheadOnAFiveMinuteMark() {
        XCTAssertEqual(planner().choices.time, PublicTime.date("2026-11-17T21:05:00Z"))
        XCTAssertEqual(TripChoices.first(now: PublicTime.date("2026-11-17T20:50:40Z")!).time,
                       PublicTime.date("2026-11-17T21:05:00Z"))
        XCTAssertEqual(travelZone.identifier, "America/Chicago")
    }

    func testATripStartsAtTheRoundedPositionAndNeverPrintsItself() async throws {
        let planner = planner()
        answers = [(200, try StubServer.fixture("travel-plan"))]
        await planned(planner)
        XCTAssertEqual(StubServer.calls.first?.body["origin"] as? [String: Double], ["latitude": 41.88, "longitude": -87.63])
        XCTAssertEqual(planner.trips.count, 2)
        XCTAssertNil(planner.problem)
        XCTAssertEqual(planner.step, .idle)
        XCTAssertTrue(planner.showsPosition)
        var printed = "\(planner.trips) \(String(reflecting: planner.trips))"
        dump(planner.trips, to: &printed)
        XCTAssertFalse(printed.contains("Example"))

        // Other choices are another question.
        planner.choices.walkOnly = true
        XCTAssertTrue(planner.trips.isEmpty)
        XCTAssertFalse(planner.showsPosition)
    }

    func testEveryAnswerWithoutATripSaysWhy() async throws {
        let refusals = try json("travel-refusals")
        let said = ["invalidRequest": "travel.invalid", "destinationUnavailable": "travel.noDestination",
                    "invalidResponse": "travel.noAnswer", "busy": "travel.busy",
                    "unavailable": "travel.unavailable", "timeout": "travel.timeout"]
        XCTAssertEqual(Set(refusals.keys), Set(said.keys))
        let planner = planner()
        for (name, copy) in said {
            let refusal = try XCTUnwrap(refusals[name] as? [String: Any])
            answers = [(try XCTUnwrap(refusal["status"] as? Int),
                        "{\"error\":{\"code\":\"\(refusal["code"] as? String ?? "")\",\"message\":\"x\"}}")]
            await planned(planner)
            XCTAssertEqual(planner.problem?.copy, copy, name)
        }
        let others = [((429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"x\"}}"), "travel.rateLimited"),
                      ((200, "{\"itineraries\":[]}"), "travel.noTrips"),
                      ((200, "{}"), "travel.failed"),
                      ((500, "not JSON"), "travel.failed")]
        for (answer, copy) in others {
            answers = [answer]
            await planned(planner)
            XCTAssertEqual(planner.problem?.copy, copy)
            XCTAssertTrue(planner.trips.isEmpty)
        }
        await planned(planner)
        XCTAssertEqual(planner.problem?.copy, "travel.offline")
    }

    func testNothingIsSentWithoutAPositionInTheArea() async {
        let planner = planner()
        for problem in LocationProblem.allCases {
            phone.answer = .failure(problem)
            await planned(planner)
            XCTAssertEqual(planner.problem, .location(problem))
        }
        phone.answer = .success(GeoPoint.coarse(latitude: 45, longitude: -93))
        await planned(planner)
        XCTAssertEqual(planner.problem, .outsideArea)
        XCTAssertTrue(planner.showsPosition)
        XCTAssertTrue(StubServer.calls.isEmpty)
    }

    func testAPositionThatArrivesAfterTheScreenWasLeftIsNotSent() async throws {
        let planner = planner()
        phone.delay = .milliseconds(100)
        planner.plan(to: uri)
        XCTAssertEqual(planner.step, .locating)
        planner.cancel()
        XCTAssertEqual(planner.step, .idle)
        try await Task.sleep(for: .milliseconds(300))
        XCTAssertTrue(StubServer.calls.isEmpty)
        XCTAssertNil(planner.problem)
    }
}
