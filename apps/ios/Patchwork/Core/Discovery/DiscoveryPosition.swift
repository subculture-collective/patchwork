import Foundation

/// A point to measure from. It never prints its coordinates, so that they cannot reach a log or
/// an error by accident.
struct GeoPoint: Equatable, CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let latitude, longitude: Double

    /// The web app's rounding: two decimals, about 1 km. Nothing finer of the phone's position is kept or sent.
    static func coarse(latitude: Double, longitude: Double) -> GeoPoint {
        GeoPoint(latitude: (latitude * 100).rounded() / 100, longitude: (longitude * 100).rounded() / 100)
    }

    /// Great-circle distance, with the same radius and formula as the web app.
    func kilometers(to other: GeoPoint) -> Double {
        func half(_ degrees: Double) -> Double { sin(degrees * .pi / 180 / 2) }
        let a = half(other.latitude - latitude), b = half(other.longitude - longitude)
        let h = a * a + cos(latitude * .pi / 180) * cos(other.latitude * .pi / 180) * b * b
        return 2 * 6371 * atan2(h.squareRoot(), (1 - h).squareRoot())
    }

    var description: String { "GeoPoint" }
    var debugDescription: String { "GeoPoint" }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// Why the phone's position could not be used. ZIP search works after every one of them.
enum LocationProblem: String, Error, CaseIterable {
    /// The person has not allowed this app to use it.
    case denied
    /// The phone does not let the person allow it, for example under parental controls.
    case restricted
    /// Location Services are off for the whole phone.
    case off
    case unavailable, timedOut

    /// The person can change these in Settings.
    var canChangeInSettings: Bool { self == .denied || self == .off }
}

@MainActor
protocol PositionProvider {
    /// One approximate reading, rounded before anything else sees it. Called only because the
    /// person asked, and may ask them for permission. Throws `LocationProblem`.
    func position() async throws -> GeoPoint
}
