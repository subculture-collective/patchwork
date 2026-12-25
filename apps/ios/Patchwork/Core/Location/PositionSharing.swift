import Foundation

/// A position from the phone. `age` is how long ago the phone was there, and `time` when that was.
struct Position: Unprinted {
    let latitude, longitude: Double
    /// The radius in metres in which the phone is fairly sure to be, or nil when it does not know.
    let accuracy: Double?
    let age: Duration
    let time: Date
}

/// What the person lets the app know at this moment.
enum PositionPermission { case undecided, refused, approximate, exact }

/// The phone's position. It answers on the main thread.
@MainActor
protocol PositionSource: AnyObject {
    var allowed: PositionPermission { get }
    /// The phone's question about the permission, "while using the app".
    func askForPermission(_ answered: @escaping @MainActor () -> Void)
    /// The phone's question about the exact position, which counts until the person has left the app for a while.
    func askForExactness(_ answered: @escaping @MainActor () -> Void)
    /// Location switched off for the whole phone looks like a refusal otherwise.
    func isSwitchedOff(_ answer: @escaping @MainActor (Bool) -> Void)
    /// Listens until the function it returns is called. `changed` says that the permission may be another one now.
    func listen(found: @escaping @MainActor (Position) -> Void, changed: @escaping @MainActor () -> Void) -> @MainActor () -> Void
}

/// What the screen shows of this person's own position. The position itself is not in it.
struct OwnPosition: Equatable {
    enum Phase { case off, looking, sending }
    /// Why nothing is being sent. None of these ends the connection.
    enum Trouble { case refused, approximate, takenAway, switchedOff, notFound, enough }
    struct Sent: Equatable {
        let capturedAt: Date
        let accuracyMeters, secondsAgo: Int
    }
    var phase = Phase.off
    var sent: Sent?
    var trouble: Trouble?
}

/// The rules for sending this person's own position during one `LocationAttempt`. It keeps no position: one that may
/// be sent goes out at once, and any other is dropped. The limits are the Android app's.
@MainActor
final class PositionSharing: CustomReflectable {
    /// Enough to find a person who walks, about 14 metres on.
    static let sendTime = Duration.seconds(10)
    /// What a session of five minutes has room for. It counts for the attempt, however often sending starts again.
    static let sendsAtMost = 30
    /// How old a position may be when it is sent.
    static let freshTime = Duration.seconds(10)
    /// It still means a certain building. The message has no place for the accuracy, so a worse position, such as an
    /// approximate one, must not be sent at all.
    static let accurateMeters = 50.0
    /// Satellites can take most of a minute to be found. After that, the phone stops looking.
    static let lookTime = Duration.seconds(60)

    private let source: PositionSource
    private let clock: LocationClock
    /// Whether the connection still allows sending. Asked again for every single position.
    private let authorized: () -> Bool
    private let send: (SharedLocation) -> Void
    private let changed: () -> Void

    /// Stands for one press on the button. What the phone says for an earlier one counts for nothing.
    private var press: UUID?
    private var listening = false
    private var remove: (() -> Void)?
    private var trouble: OwnPosition.Trouble?
    /// Only a position taken after this may be sent.
    private var after = Duration.zero, lookUntil = Duration.zero
    /// Whether this press has led to a position that was sent.
    private var found = false
    private var count = 0
    private var last: (sentAt: Duration, capturedAt: Date, accuracyMeters: Int)?

    init(source: PositionSource, clock: LocationClock, authorized: @escaping () -> Bool,
         send: @escaping (SharedLocation) -> Void, changed: @escaping () -> Void) {
        self.source = source
        self.clock = clock
        self.authorized = authorized
        self.send = send
        self.changed = changed
    }

    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    var state: OwnPosition {
        let ago = last.map { clock.now - $0.sentAt }
        // When one is due and has not come, the phone is looking again.
        let phase: OwnPosition.Phase = if !listening { .off } else if let ago, found, ago < Self.sendTime * 2 { .sending } else { .looking }
        return OwnPosition(phase: phase, sent: last.map {
            .init(capturedAt: $0.capturedAt, accuracyMeters: $0.accuracyMeters, secondsAgo: Int((ago ?? .zero) / .seconds(1)))
        }, trouble: trouble)
    }

    /// The person wants to send. The phone asks for what is missing, each thing once.
    func start() {
        guard !listening, authorized() else { return }
        guard count < Self.sendsAtMost else { return stop(.enough) }
        trouble = nil
        let mine = UUID()
        press = mine
        changed()
        goOn(mine)
    }

    private func goOn(_ mine: UUID, askedPermission: Bool = false, askedExactness: Bool = false) {
        guard press == mine, !listening, authorized() else { return }
        switch source.allowed {
        case .exact: listen(mine)
        case .undecided where !askedPermission:
            source.askForPermission { [weak self] in self?.goOn(mine, askedPermission: true) }
        case .approximate where !askedExactness:
            source.askForExactness { [weak self] in self?.goOn(mine, askedPermission: true, askedExactness: true) }
        case .approximate: stop(.approximate)
        case .undecided, .refused:
            source.isSwitchedOff { [weak self] off in
                if let self, press == mine { stop(off ? .switchedOff : .refused) }
            }
        }
    }

    private func listen(_ mine: UUID) {
        listening = true
        after = clock.now
        lookUntil = after + Self.lookTime
        found = false
        let made = source.listen(found: { [weak self] in
            if let self, press == mine { take($0) }
        }, changed: { [weak self] in
            if let self, press == mine { _ = permitted() }
        })
        // The phone can have answered already.
        guard press == mine else { return made() }
        remove = made
        changed()
    }

    private func take(_ position: Position) {
        guard authorized(), permitted() else { return }
        let now = clock.now, taken = now - position.age
        guard taken > after, position.age >= .zero, position.age <= Self.freshTime,
              let accuracy = position.accuracy, accuracy > 0, accuracy <= Self.accurateMeters,
              abs(position.latitude) <= 90, abs(position.longitude) <= 180 else { return }
        if let last, now - last.sentAt < Self.sendTime { return }
        send(SharedLocation(latitude: position.latitude, longitude: position.longitude, capturedAt: position.time))
        last = (now, position.time, Int(accuracy.rounded(.up)))
        after = taken
        lookUntil = now + Self.lookTime
        found = true
        count += 1
        if count >= Self.sendsAtMost { stop(.enough) } else { changed() }
    }

    /// Whether the app may still know the exact position. If not, it stops at once.
    private func permitted() -> Bool {
        switch source.allowed {
        case .exact: return true
        case .approximate: stop(.approximate)
        case .undecided, .refused: stop(.takenAway)
        }
        return false
    }

    /// Called at least once a second.
    func tick() {
        if listening, permitted(), clock.now >= lookUntil { stop(.notFound) }
    }

    /// Takes the listener away from the phone and keeps the connection.
    func stop(_ why: OwnPosition.Trouble? = nil) {
        clear()
        trouble = why
        changed()
    }

    /// As `stop`, when the attempt itself is over and shows nothing any more.
    func clear() {
        press = nil
        listening = false
        let listener = remove
        remove = nil
        listener?()
    }
}
