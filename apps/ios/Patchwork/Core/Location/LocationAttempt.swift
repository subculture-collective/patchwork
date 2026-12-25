import Foundation

/// What the clock says never depends on the time of day, and it also runs while the phone sleeps.
@MainActor
protocol LocationClock {
    var now: Duration { get }
    func pause(_ time: Duration) async throws
}

/// One connection to the other person. After `close` it reports nothing.
protocol LocationPeer: AnyObject {
    /// Sets the other side's description and, when it is an offer, answers it.
    func accept(_ description: PeerDescription)
    func add(_ candidate: PeerCandidate)
    func send(_ text: String)
    func close()
}

/// What a `LocationPeer` reports.
enum PeerEvent: Unprinted {
    case described(PeerDescription)
    case found(PeerCandidate)
    case gathered
    /// The other side's description is set, so its candidates can be added.
    case accepted
    case opened
    /// Nil for a message that was not text or was far too long.
    case said(String?)
    /// The other side opened a channel that does not belong to this exchange.
    case unexpected
    case closed, lost, failed
}

@MainActor
protocol PeerFactory {
    /// Starts to connect through `relays` and by no other way. The side that `offers` speaks first.
    func connect(relays: [RelayServer], offers: Bool, report: @escaping @MainActor (PeerEvent) -> Void) -> LocationPeer
}

/// What the screen shows. It holds nothing about the session, and a dump shows no position.
struct LocationState: Equatable {
    enum Phase { case idle, agreeing, waiting, connecting, confirmed, ended }
    enum Ending {
        case stopped
        /// The screen was left, the app went to the background or the phone was locked.
        case left
        /// There is no relay.
        case unavailable
        /// Patchwork is paused.
        case paused
        /// The server does not allow this connection to share. It does not say why, and neither does the app.
        case notAllowed
        case offline, nobodyCame, sessionOver, expired, timedOut, interrupted, failed, invalidData
    }
    var phase = Phase.idle
    var secondsLeft: Int?
    /// The other person's last position, and how many seconds old it is.
    var received: SharedLocation?
    var receivedAge = 0
    var own = OwnPosition()
    var ending: Ending?

    var running: Bool { phase != .idle && phase != .ended }
}

/// One attempt to connect, from the press on the button until it ends, by the rules in ADR-0007. It ends once and
/// for good: another press makes another attempt, so nothing that arrives late can touch a later one.
@MainActor
final class LocationAttempt: CustomReflectable {
    /// Both people must agree within two minutes. The server then gives them five.
    static let consentTime = Duration.seconds(120), sessionTime = Duration.seconds(300)
    /// A relay that is down or refuses the credentials reports nothing, so waiting must end.
    static let connectTime = Duration.seconds(25)
    /// The server allows 120 reads a minute for one network address, and two people can share one.
    static let pollTime = Duration.seconds(2), connectingPollTime = Duration.seconds(1)
    nonisolated static let messageLength = 2048

    /// What the server knows of this person's agreement. While it is open, `begin` is still waiting to find out.
    private enum Agreement { case open, none, given }
    private let server: LocationServer
    private let peers: PeerFactory
    private let clock: LocationClock
    /// Says whether this phone uses a session for the first time.
    private let isNew: (String) -> Bool
    private let show: (LocationState) -> Void

    private var agreement = Agreement.open
    private var phase = LocationState.Phase.agreeing
    private var agreedUntil: Duration?, connectUntil: Duration?, sessionUntil: Duration?
    private var session: LocationSession?
    private var peer: LocationPeer?
    private var received: SharedLocation?
    private var receivedAt = Duration.zero
    /// The server's time of day when `clock` was at zero, by the answer that took the least time.
    private var serverStart: Date?
    private var own: PositionSharing!
    private let outgoing: AsyncStream<LocationSignal>
    private let queue: AsyncStream<LocationSignal>.Continuation
    private var early: [PeerCandidate] = []
    private var lastSignal = 0
    private var described = false, accepted = false, proofSent = false, peerProved = false
    private var work: [Task<Void, Never>] = []
    private var isSettled = false
    private var waiting: [CheckedContinuation<Void, Never>] = []

    private var over: Bool { phase == .ended }

    init(server: LocationServer, peers: PeerFactory, positions: PositionSource, clock: LocationClock,
         isNew: @escaping (String) -> Bool, show: @escaping (LocationState) -> Void) {
        self.server = server
        self.peers = peers
        self.clock = clock
        self.isNew = isNew
        self.show = show
        (outgoing, queue) = AsyncStream.makeStream()
        own = PositionSharing(source: positions, clock: clock, authorized: { [weak self] in
            guard let self else { return false }
            return !late() && phase == .confirmed
        }, send: { [weak self] in self?.send($0) }, changed: { [weak self] in self?.report() })
    }

    /// A dump of this object shows nothing of the session.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// Gives this person's agreement and waits for the other's. The end of an `earlier` attempt reaches the server
    /// first, because the server ends whatever the connection has at that moment.
    func begin(after earlier: LocationAttempt?) {
        report()
        // Not cancelled by an end: an agreement can only be taken back once it is known whether it arrived.
        Task {
            await earlier?.settled()
            guard !over else { return settle() }
            let asked = clock.now
            let answer: LocationAnswer
            do { answer = try await server.agree() } catch {
                let failure = Self.failure(error), ending = failure.locationEnding ?? .failed
                // Without a clear no, the server may have stored the agreement.
                agreement = failure.isClearNo || ending == .unavailable || ending == .paused ? .none : .given
                if over { takeBack() } else { end(ending) }
                return
            }
            agreement = .given
            guard !over else { return takeBack() }
            agreedUntil = asked + min(answer.fresh, Self.consentTime)
            phase = .waiting
            take(answer, asked: asked)
            guard !over else { return }
            work.append(Task { await countDown() })
            work.append(Task { await poll() })
        }
    }

    /// Ends this attempt and forgets everything it held.
    func end(_ why: LocationState.Ending) { end(why, telling: true) }

    /// Returns when the server knows the end, or cannot be told.
    func settled() async {
        if !isSettled { await withCheckedContinuation { waiting.append($0) } }
    }

    private func end(_ why: LocationState.Ending, telling: Bool) {
        guard !over else { return }
        phase = .ended
        own.clear()
        received = nil
        peer?.close()
        peer = nil
        session = nil
        early = []
        queue.finish()
        work.forEach { $0.cancel() }
        work = []
        show(LocationState(phase: .ended, ending: why))
        // Without an answer yet, `begin` goes on and does this.
        if agreement == .open { return }
        if telling { takeBack() } else { settle() }
    }

    private func takeBack() {
        guard agreement == .given else { return settle() }
        let revoking = server.revoking()
        Task {
            await revoking.value
            settle()
        }
    }

    private func settle() {
        isSettled = true
        waiting.forEach { $0.resume() }
        waiting = []
    }

    // MARK: Positions

    /// Starts to send this person's own position, which agreeing to the connection does not do.
    func share() { own.start() }

    /// Stops sending and keeps the connection.
    func stopSharing() { if !over { own.stop() } }

    /// Only `own` calls this, right after it has asked whether both proofs are in place and time is left.
    private func send(_ location: SharedLocation) {
        guard let message = try? JSONEncoder().encode(LocationMessage(location)) else { return }
        peer?.send(String(decoding: message, as: UTF8.self))
    }

    /// By the other person's clock or by how long it has been here, whichever says that it is older.
    private var receivedAge: Int {
        guard let received else { return 0 }
        let here = (clock.now - receivedAt) / .seconds(1)
        let there = serverStart.map { $0.addingTimeInterval(clock.now / .seconds(1)).timeIntervalSince(received.capturedAt) }
        return Int(max(here, there ?? 0))
    }

    // MARK: Time

    private func report() {
        guard !over else { return }
        let until: Duration? = switch phase {
        case .waiting: agreedUntil
        case .connecting, .confirmed: sessionUntil
        case .idle, .agreeing, .ended: nil
        }
        let left = until.map { max(0, Int((($0 - clock.now) / .seconds(1)).rounded(.up))) }
        show(LocationState(phase: phase, secondsLeft: left, received: received,
                           receivedAge: receivedAge, own: own.state))
    }

    /// Ends the attempt if its time is up. Says whether it is over, for whatever reason.
    private func late() -> Bool {
        let now = clock.now
        if phase == .waiting, let agreedUntil, now >= agreedUntil { end(.nobodyCame) }
        if let sessionUntil, now >= sessionUntil { end(.expired) }
        if phase == .connecting, let connectUntil, now >= connectUntil { end(.timedOut) }
        return over
    }

    private func countDown() async {
        while !late() {
            own.tick()
            report()
            let ends = [phase == .waiting ? agreedUntil : nil, phase == .connecting ? connectUntil : nil, sessionUntil]
            let next = ends.compactMap { $0 }.min().map { $0 - clock.now } ?? .seconds(1)
            do { try await clock.pause(min(next, .seconds(1))) } catch { return }
        }
    }

    // MARK: The server

    /// Goes on while connected too, because this is how the app learns that sharing is no longer allowed.
    private func poll() async {
        while true {
            do { try await clock.pause(phase == .connecting ? Self.connectingPollTime : Self.pollTime) } catch { return }
            if late() { return }
            let asked = clock.now
            do {
                let answer = try await server.read(after: lastSignal)
                if late() { return }
                take(answer, asked: asked)
            } catch { return refused(error) }
            if over { return }
        }
    }

    private func post(in session: String) async {
        for await signal in outgoing {
            do { try await server.send(signal, in: session) } catch { return refused(error) }
        }
    }

    /// A clear no means that the server has already ended the session.
    private func refused(_ error: Error) {
        let failure = Self.failure(error)
        end(failure.locationEnding ?? .failed, telling: !failure.isClearNo)
    }

    private static func failure(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    /// `asked` is when the request left, so a slow answer never makes the session longer.
    private func take(_ answer: LocationAnswer, asked: Duration) {
        guard let next = answer.session else {
            if session != nil || !answer.agreed { end(.sessionOver, telling: false) }
            return
        }
        if let session, session.id != next.id { return end(.invalidData) }
        let until = asked + min(next.life, Self.sessionTime)
        sessionUntil = min(sessionUntil ?? until, until)
        let start = next.serverTime.addingTimeInterval(-(asked / .seconds(1)))
        serverStart = min(serverStart ?? start, start)
        if session == nil { connect(next) }
        for (sequence, signal) in next.signals where sequence > lastSignal {
            if late() { return }
            lastSignal = sequence
            take(signal)
        }
    }

    private func connect(_ next: LocationSession) {
        // One this phone has used already cannot be used again. Ending it lets the next press get a new one.
        guard isNew(next.id) else { return end(.sessionOver) }
        guard !next.relays.isEmpty else { return end(.unavailable) }
        if late() { return }
        session = next
        connectUntil = clock.now + Self.connectTime
        phase = .connecting
        report()
        work.append(Task { await post(in: next.id) })
        peer = peers.connect(relays: next.relays, offers: next.offers) { [weak self] in self?.hear($0) }
    }

    private func take(_ signal: LocationSignal) {
        guard let session else { return }
        switch signal {
        case .description(let description):
            // One description from the other side, of the kind its role sends, for data and nothing else.
            guard !described, description.offer != session.offers, description.dataOnly else { return end(.invalidData) }
            described = true
            peer?.accept(description)
        case .candidate(let candidate):
            // Firefox can send an empty one, which the library does not accept.
            if candidate.text.allSatisfy(\.isWhitespace) { return }
            if accepted { peer?.add(candidate) } else { early.append(candidate) }
        case .candidatesDone: break
        }
    }

    // MARK: The other person

    private func hear(_ event: PeerEvent) {
        if late() { return }
        switch event {
        case .described(let description): queue.yield(.description(description))
        // The library was told to use the relay only. Any other candidate would show this phone's address.
        case .found(let candidate): if candidate.relayed { queue.yield(.candidate(candidate)) }
        case .gathered: queue.yield(.candidatesDone)
        case .accepted:
            accepted = true
            early.forEach { peer?.add($0) }
            early = []
        case .opened:
            guard !proofSent, let session else { return }
            proofSent = true
            // 43 letters, digits, "-" and "_", so there is nothing to escape.
            peer?.send(#"{"kind":"auth","proof":"\#(session.ownProof)"}"#)
            confirm()
        case .said(let text): read(text)
        case .unexpected: end(.invalidData)
        // The other person stopped, or never got as far as starting.
        case .closed: end(phase == .confirmed ? .stopped : .interrupted)
        case .lost: end(.interrupted)
        case .failed: end(.failed)
        }
    }

    private func confirm() {
        guard proofSent, peerProved else { return }
        phase = .confirmed
        report()
    }

    /// The proof first and once, then locations. Anything else ends the attempt.
    private func read(_ text: String?) {
        guard let text, text.utf16.count <= Self.messageLength,
              let message = try? Readback.decode(PeerMessage.self, from: Data(text.utf8)) else { return end(.invalidData) }
        switch message {
        case .proof(let proof) where !peerProved && proof == session?.peerProof:
            peerProved = true
            confirm()
        case .location(let location) where phase == .confirmed:
            received = location
            receivedAt = clock.now
            report()
        default: end(.invalidData)
        }
    }
}

/// This person's position as the other side reads it. ADR-0007 has the form.
private struct LocationMessage: Encodable {
    var kind = "location"
    let latitude, longitude: Double
    let capturedAt: String

    init(_ location: SharedLocation) {
        latitude = location.latitude
        longitude = location.longitude
        capturedAt = location.capturedAt.formatted(Date.ISO8601FormatStyle(includingFractionalSeconds: true))
    }
}

/// A message from the other person.
private enum PeerMessage: Decodable, Unprinted {
    case proof(String)
    case location(SharedLocation)

    private struct Field: CodingKey {
        let stringValue: String
        var intValue: Int? { nil }
        init(stringValue: String) { self.stringValue = stringValue }
        init?(intValue: Int) { nil }
    }

    init(from decoder: Decoder) throws {
        let fields = try decoder.container(keyedBy: Field.self)
        let names = Set(fields.allKeys.map(\.stringValue))
        func text(_ name: String) throws -> String { try fields.decode(String.self, forKey: Field(stringValue: name)) }
        func number(_ name: String) throws -> Double { try fields.decode(Double.self, forKey: Field(stringValue: name)) }
        switch try text("kind") {
        case "auth" where names == ["kind", "proof"]:
            self = .proof(try text("proof"))
        case "location" where names == ["kind", "latitude", "longitude", "capturedAt"]:
            let latitude = try number("latitude"), longitude = try number("longitude")
            guard abs(latitude) <= 90, abs(longitude) <= 180, let capturedAt = try PublicTime.date(text("capturedAt"))
            else { throw TransportError.invalidResponse }
            self = .location(SharedLocation(latitude: latitude, longitude: longitude, capturedAt: capturedAt))
        default: throw TransportError.invalidResponse
        }
    }
}

private extension RequestFailure {
    /// The server said no and stored nothing. "Too many requests" says nothing about the session.
    var isClearNo: Bool { 400..<500 ~= status && status != 429 }

    /// The end that a refusal means, or nil when it does not say.
    var locationEnding: LocationState.Ending? {
        switch code {
        case "LOCATION_RELAY_UNAVAILABLE": .unavailable
        case "LOCATION_EXCHANGE_DISABLED", "MAINTENANCE_MODE_ACTIVE": .paused
        case "LOCATION_SESSION_UNAVAILABLE", "LOCATION_SESSION_ALREADY_USED": .sessionOver
        case "OFFLINE": .offline
        default: isClearNo ? .notAllowed : nil
        }
    }
}
