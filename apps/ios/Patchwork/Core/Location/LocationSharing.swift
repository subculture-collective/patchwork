import Foundation
import Observation

struct PhoneClock: LocationClock {
    private let start = ContinuousClock.now
    var now: Duration { ContinuousClock.now - start }
    func pause(_ time: Duration) async throws { try await Task.sleep(for: time, clock: .continuous) }
}

/// The one exact-location exchange a member can have at a time. It is only in memory, and starts nothing by itself.
@MainActor @Observable
final class LocationSharing: CustomReflectable {
    private(set) var state = LocationState()
    @ObservationIgnored private var attempt: LocationAttempt?
    /// The sessions this phone has taken part in. Each is good for one attempt.
    @ObservationIgnored private var used: Set<String> = []
    private let clock: LocationClock

    init(clock: LocationClock? = nil) { self.clock = clock ?? PhoneClock() }

    /// A dump of this object shows nothing of the exchange.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// The person agrees, once, for this attempt.
    func start(on server: LocationServer, with peers: PeerFactory, positions: PositionSource) {
        guard !state.running else { return }
        let earlier = attempt
        let next = LocationAttempt(server: server, peers: peers, positions: positions, clock: clock, isNew: { [weak self] in
            self?.used.insert($0).inserted == true
        }, show: { [weak self] in self?.state = $0 })
        attempt = next
        next.begin(after: earlier)
    }

    func stop() { attempt?.end(.stopped) }

    /// Starts to send this person's own position over the connection there is.
    func share() { attempt?.share() }

    /// Stops sending and keeps the connection.
    func stopSharing() { attempt?.stopSharing() }

    /// The app is no longer in front.
    func leave() { attempt?.end(.left) }

    /// The screen is gone, or the person is.
    func close() {
        leave()
        state = LocationState()
    }

    /// Returns when the server knows the end of the last attempt, or cannot be told.
    func settled() async { await attempt?.settled() }
}
