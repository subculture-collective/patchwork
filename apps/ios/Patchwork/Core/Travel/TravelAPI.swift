import Foundation

/// The zone of the covered area, and of every time the planner takes or shows, as on the web.
let travelZone = TimeZone(identifier: "America/Chicago")!

/// Where the server takes a starting point (`travel-service.ts`). A test compares the two.
enum CoveredArea {
    static let latitude = 40.5...43.0
    static let longitude = -89.5 ... -86.5

    static func covers(latitude: Double, longitude: Double) -> Bool {
        Self.latitude.contains(latitude) && Self.longitude.contains(longitude)
    }
}

/// What the person chose.
struct TripChoices: Equatable {
    /// When to leave, or to arrive by.
    var time: Date
    var walkOnly = false
    var arriveBy = false
    var wheelchair = false

    /// The web form's first time: a quarter of an hour from `now`, up to the next five minutes.
    static func first(now: Date) -> TripChoices {
        let minute = ((now.timeIntervalSince1970 + 15 * 60) / 60).rounded(.down)
        return TripChoices(time: Date(timeIntervalSince1970: (minute / 5).rounded(.up) * 5 * 60))
    }
}

/// `mode` is the router's own word for it, which may be one this app does not know. The stops of a trip
/// are near where the person is, so neither it nor its legs print themselves.
struct TripLeg: Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let mode, route: String
    let start: Date
    let durationSeconds: Int
    let from, to: String

    var description: String { "TripLeg(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

struct Trip: Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let start, end: Date
    let durationSeconds: Int
    let legs: [TripLeg]

    var description: String { "Trip(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// Anonymous trip planning. `PrivateHTTP` keeps no cookie or copy, follows no redirect and retries nothing,
/// and nothing here is logged.
struct TravelAPI {
    /// Sends no session.
    let http: PrivateHTTP

    /// `origin` goes into the body of this one request and nowhere else.
    func plan(resourceURI: String, origin: GeoPoint, choices: TripChoices) async throws -> [Trip] {
        struct Body: Encodable {
            struct Origin: Encodable { let latitude, longitude: Double }
            let resourceUri: String
            let origin: Origin
            let dateTime: String
            let arriveBy: Bool
            let mode: String
            let wheelchair: Bool
        }
        struct Answer: Decodable {
            struct Itinerary: Decodable {
                struct Leg: Decodable {
                    let mode, startTime, from, to: String
                    let route: String?
                    let durationSeconds: Int
                }
                let startTime, endTime: String
                let durationSeconds: Int
                let legs: [Leg]
            }
            let itineraries: [Itinerary]
        }
        let body = Body(resourceUri: resourceURI, origin: .init(latitude: origin.latitude, longitude: origin.longitude),
                        dateTime: choices.time.ISO8601Format(), arriveBy: choices.arriveBy,
                        mode: choices.walkOnly ? "walk" : "transit", wheelchair: choices.wheelchair)
        let answer: Answer = try await http.call("POST", "/travel/plan", body: body)
        func time(_ text: String) throws -> Date {
            guard let date = PublicTime.date(text) else { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
            return date
        }
        return try answer.itineraries.map { trip in
            Trip(start: try time(trip.startTime), end: try time(trip.endTime), durationSeconds: trip.durationSeconds,
                 legs: try trip.legs.map {
                     TripLeg(mode: $0.mode, route: $0.route ?? "", start: try time($0.startTime),
                             durationSeconds: $0.durationSeconds, from: $0.from, to: $0.to)
                 })
        }
    }
}
