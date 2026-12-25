import Foundation
import Observation

/// Why there is no trip.
enum TripProblem: Equatable {
    case location(LocationProblem)
    /// The phone is outside the area the server plans in, so nothing was sent.
    case outsideArea
    case noTrips
    /// The server's stable code, or the client's own.
    case failed(String)

    /// The catalog key that says it.
    var copy: String {
        switch self {
        case .location(.denied): "travel.locationDenied"
        case .location(.restricted): "travel.locationRestricted"
        case .location(.off): "travel.locationOff"
        case .location(.unavailable), .location(.timedOut): "travel.locationUnavailable"
        case .outsideArea: "travel.outsideArea"
        case .noTrips: "travel.noTrips"
        case .failed("OFFLINE"): "travel.offline"
        case .failed("RATE_LIMITED"): "travel.rateLimited"
        case .failed("ROUTING_BUSY"): "travel.busy"
        case .failed("ROUTING_TIMEOUT"): "travel.timeout"
        case .failed("ROUTING_UNAVAILABLE"): "travel.unavailable"
        // The server's one answer for every routing error, so no reason is given.
        case .failed("ROUTING_INVALID_RESPONSE"): "travel.noAnswer"
        case .failed("ROUTING_DESTINATION_UNAVAILABLE"): "travel.noDestination"
        case .failed("INVALID_TRAVEL_REQUEST"): "travel.invalid"
        case .failed: "travel.failed"
        }
    }
}

/// The trip planner of one listing. The starting point is not kept here or anywhere else: it lives for
/// the one request that uses it.
@MainActor @Observable
final class TripPlanner {
    enum Step: Equatable { case idle, locating, planning }

    /// Changed choices make the trips on screen answers to another question.
    var choices: TripChoices {
        didSet { if choices != oldValue { reset() } }
    }
    private(set) var step = Step.idle
    private(set) var trips: [Trip] = []
    private(set) var problem: TripProblem?
    private let api: TravelAPI
    private let position: PositionProvider
    @ObservationIgnored private var request: Task<Void, Never>?

    init(api: TravelAPI, position: PositionProvider, now: Date = Date()) {
        self.api = api
        self.position = position
        choices = .first(now: now)
    }

    /// True while the screen shows something that depends on where the person is.
    var showsPosition: Bool { !trips.isEmpty || problem == .outsideArea }

    /// Finds the phone once and asks for trips from there. Call only because the person asked.
    func plan(to resourceURI: String) {
        reset()
        step = .locating
        let choices = choices
        request = Task {
            do {
                let origin = try await position.position()
                // The screen may have been left while the phone was looking.
                guard !Task.isCancelled else { return }
                guard CoveredArea.covers(latitude: origin.latitude, longitude: origin.longitude) else {
                    return finish(problem: .outsideArea)
                }
                step = .planning
                let found = try await api.plan(resourceURI: resourceURI, origin: origin, choices: choices)
                guard !Task.isCancelled else { return }
                finish(trips: found, problem: found.isEmpty ? .noTrips : nil)
            } catch {
                guard !Task.isCancelled, !(error is CancellationError) else { return }
                let problem = (error as? LocationProblem).map(TripProblem.location)
                    ?? .failed((error as? RequestFailure)?.code ?? "")
                finish(problem: problem)
            }
        }
    }

    /// Drops a request that is still running. What is already on screen stays.
    func cancel() {
        request?.cancel()
        request = nil
        step = .idle
    }

    /// Returns when the request that is running now has ended.
    func settle() async {
        await request?.value
    }

    private func finish(trips: [Trip] = [], problem: TripProblem?) {
        self.trips = trips
        self.problem = problem
        step = .idle
    }

    private func reset() {
        cancel()
        trips = []
        problem = nil
    }
}
