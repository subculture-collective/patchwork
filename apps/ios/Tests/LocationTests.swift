import CoreLocation
import XCTest
@testable import PatchworkCore

private let ownProof = String(repeating: "A", count: 43), peerProof = String(repeating: "B", count: 43)
private let sdp = "v=0\r\nc=IN IP4 192.0.2.77\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
private let relayedCandidate = "candidate:1 1 udp 1 198.51.100.7 4000 typ relay raddr 0.0.0.0 rport 0"
private let secret = "fictional-credential"

/// Lets everything run that can run now.
@MainActor
private func settle() async {
    for _ in 0..<4 {
        for _ in 0..<5 { await Task.yield() }
        await Task.detached {}.value
    }
}

/// Holds whoever waits until the test opens it.
@MainActor
private final class Gate {
    private var waiting: [CheckedContinuation<Void, Never>] = []
    private var isOpen = false
    func wait() async { if !isOpen { await withCheckedContinuation { waiting.append($0) } } }
    func open() {
        isOpen = true
        waiting.forEach { $0.resume() }
        waiting = []
    }
}

/// Time passes only when the test says so.
@MainActor
private final class HandClock: LocationClock {
    private(set) var now = Duration.seconds(1000)
    private var sleepers: [UUID: (until: Duration, wake: CheckedContinuation<Void, Error>)] = [:]

    func pause(_ time: Duration) async throws {
        let id = UUID(), until = now + time
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (wake: CheckedContinuation<Void, Error>) in
                if Task.isCancelled {
                    wake.resume(throwing: CancellationError())
                } else {
                    sleepers[id] = (until: until, wake: wake)
                }
            }
        } onCancel: {
            Task { @MainActor in self.sleepers.removeValue(forKey: id)?.wake.resume(throwing: CancellationError()) }
        }
    }

    /// Without waking anyone, as when the phone sleeps.
    func skip(_ time: Duration) { now += time }

    func advance(_ time: Duration) async {
        let end = now + time
        await settle()
        while let next = sleepers.values.map(\.until).min(), next <= end {
            now = max(now, next)
            for (id, sleeper) in sleepers where sleeper.until <= now {
                sleepers[id] = nil
                sleeper.wake.resume()
            }
            await settle()
        }
        now = end
    }
}

@MainActor
private final class HandServer: LocationServer {
    var answer = answered(nil)
    var failure: RequestFailure?, sendFailure: RequestFailure?
    var agreeing: Gate?, revokes: Gate?
    /// The server's time of day in each answer, when a test cares about it.
    var time: (() -> Date)?
    private(set) var calls: [String] = []
    private(set) var sent: [LocationSignal] = []
    func count(_ call: String) -> Int { calls.filter { $0 == call }.count }

    func agree() async throws -> LocationAnswer {
        calls.append("agree")
        await agreeing?.wait()
        if let failure { throw failure }
        return answer
    }
    func read(after: Int) async throws -> LocationAnswer {
        calls.append("read")
        if let failure { throw failure }
        guard let time, let session = answer.session else { return answer }
        return answered(LocationSession(id: session.id, offers: session.offers, ownProof: ownProof, peerProof: peerProof,
                                        relays: session.relays, life: session.life, serverTime: time(), signals: []))
    }
    func send(_ signal: LocationSignal, in session: String) async throws {
        XCTAssertEqual(session, sessionID)
        sent.append(signal)
        if let sendFailure { throw sendFailure }
    }
    func revoking() -> Task<Void, Never> {
        calls.append("revoke")
        let gate = revokes
        return Task { await gate?.wait() }
    }
}

private final class HandPeer: LocationPeer {
    let relays: [RelayServer], offers: Bool
    let report: @MainActor (PeerEvent) -> Void
    var accepted: [PeerDescription] = [], candidates: [PeerCandidate] = [], said: [String] = [], closed = 0
    init(_ relays: [RelayServer], _ offers: Bool, _ report: @escaping @MainActor (PeerEvent) -> Void) {
        (self.relays, self.offers, self.report) = (relays, offers, report)
    }
    func accept(_ description: PeerDescription) { accepted.append(description) }
    func add(_ candidate: PeerCandidate) { candidates.append(candidate) }
    func send(_ text: String) { said.append(text) }
    func close() { closed += 1 }
}

@MainActor
private final class HandPeers: PeerFactory {
    private(set) var made: [HandPeer] = []
    func connect(relays: [RelayServer], offers: Bool, report: @escaping @MainActor (PeerEvent) -> Void) -> LocationPeer {
        made.append(HandPeer(relays, offers, report))
        return made[made.count - 1]
    }
}

/// The phone's position, set by hand. It also reports to listeners that were taken away, as a late answer would.
@MainActor
private final class HandPositions: PositionSource {
    struct Listener {
        let found: @MainActor (Position) -> Void, changed: @MainActor () -> Void
        var removed = 0
    }
    private(set) var listeners: [Listener] = []
    private(set) var asked: [String] = []
    private(set) var questions: [@MainActor () -> Void] = []
    var allowed = PositionPermission.exact
    var switchedOff = false
    var listening: Int { listeners.filter { $0.removed == 0 }.count }

    func askForPermission(_ answered: @escaping @MainActor () -> Void) {
        asked.append("permission")
        questions.append(answered)
    }
    func askForExactness(_ answered: @escaping @MainActor () -> Void) {
        asked.append("exactness")
        questions.append(answered)
    }
    func isSwitchedOff(_ answer: @escaping @MainActor (Bool) -> Void) { answer(switchedOff) }
    func listen(found: @escaping @MainActor (Position) -> Void, changed: @escaping @MainActor () -> Void) -> @MainActor () -> Void {
        let index = listeners.count
        listeners.append(Listener(found: found, changed: changed))
        return { self.listeners[index].removed += 1 }
    }
    /// The person answers the last question so.
    func answer(_ now: PositionPermission) {
        allowed = now
        questions[questions.count - 1]()
    }
    func find(age: Duration = .zero, accuracy: Double? = 8.2, latitude: Double = 12.3456789, longitude: Double = -98.7654321) {
        for listener in listeners {
            listener.found(Position(latitude: latitude, longitude: longitude, accuracy: accuracy, age: age,
                                    time: serverStart.addingTimeInterval(1.5)))
        }
    }
}

private let serverStart = Date(timeIntervalSince1970: 1_798_113_600)
private let sessionID = "83111111-1111-4111-8111-111111111111"
private let relay = RelayServer(urls: ["turns:relay.example.org:443?transport=tcp"], username: "fictional", credential: secret)

private func session(_ id: String = sessionID, offers: Bool = true, relays: [RelayServer] = [relay],
                     life: Duration = .seconds(300), time: Date = serverStart,
                     signals: [(Int, LocationSignal)] = []) -> LocationSession {
    LocationSession(id: id, offers: offers, ownProof: ownProof, peerProof: peerProof, relays: relays, life: life,
                    serverTime: time, signals: signals.map { (sequence: $0.0, signal: $0.1) })
}
private func answered(_ session: LocationSession?, agreed: Bool = true) -> LocationAnswer {
    LocationAnswer(agreed: agreed, fresh: .seconds(120), session: session)
}
private func told(_ offer: Bool, _ text: String = sdp) -> PeerDescription { PeerDescription(offer: offer, sdp: text) }
private func candidate(_ text: String = relayedCandidate) -> PeerCandidate { PeerCandidate(text: text, mid: "0", line: 0) }
private func proof(_ value: String = peerProof) -> String { #"{"kind":"auth","proof":"\#(value)"}"# }
private func place(_ latitude: String = "1.25", _ longitude: String = "-2.5", at time: String = "2026-12-24T12:00:01.000Z",
                   more: String = "") -> String {
    #"{"kind":"location","latitude":\#(latitude),"longitude":\#(longitude),"capturedAt":"\#(time)"\#(more)}"#
}

/// One phone with a server and another phone that do what the test says.
@MainActor
private final class Rig {
    let clock = HandClock(), server = HandServer(), peers = HandPeers(), positions = HandPositions()
    let sharing: LocationSharing
    var state: LocationState { sharing.state }
    var peer: HandPeer { peers.made[peers.made.count - 1] }

    init() { sharing = LocationSharing(clock: clock) }

    func start() async {
        sharing.start(on: server, with: peers, positions: positions)
        await settle()
    }
    func connecting(offers: Bool = true, life: Duration = .seconds(300), line: UInt = #line) async {
        server.answer = answered(session(offers: offers, life: life))
        await start()
        XCTAssertEqual(state.phase, .connecting, line: line)
    }
    func confirmed(life: Duration = .seconds(300), line: UInt = #line) async {
        await connecting(life: life)
        peer.report(.opened)
        peer.report(.said(proof()))
        XCTAssertEqual(state.phase, .confirmed, line: line)
    }
    /// The attempt ended for this reason, and nothing goes on whatever still arrives.
    func ended(_ why: LocationState.Ending, revokes: Int = 1, _ about: String = "", line: UInt = #line) async {
        await settle()
        XCTAssertTrue(positions.listeners.allSatisfy { $0.removed == 1 }, about, line: line)
        let end = LocationState(phase: .ended, ending: why)
        XCTAssertEqual(state, end, about, line: line)
        XCTAssertEqual(server.count("revoke"), revokes, about, line: line)
        let calls = server.calls, sent = server.sent.count, said = peers.made.map(\.said.count)
        for peer in peers.made {
            XCTAssertEqual(peer.closed, 1, about, line: line)
            for event in [PeerEvent.opened, .said(proof()), .said(place()), .found(candidate()), .accepted, .failed] {
                peer.report(event)
            }
            positions.find()
        }
        await clock.advance(.seconds(30))
        XCTAssertEqual(state, end, about, line: line)
        XCTAssertEqual(server.calls, calls, about, line: line)
        XCTAssertEqual(server.sent.count, sent, about, line: line)
        XCTAssertEqual(peers.made.map(\.said.count), said, about, line: line)
    }
}

/// The rules of ADR-0007 for one attempt, without a phone, a network or WebRTC.
@MainActor
final class LocationSharingTests: XCTestCase {
    func testBothSidesProveThemselvesOverTheRelay() async throws {
        let rig = Rig()
        await rig.start()
        XCTAssertEqual(rig.state, LocationState(phase: .waiting, secondsLeft: 120))
        XCTAssertTrue(rig.peers.made.isEmpty)
        // A second press while it runs changes nothing.
        await rig.start()
        XCTAssertEqual(rig.server.count("agree"), 1)

        rig.server.answer = answered(session())
        await rig.clock.advance(.seconds(2))
        XCTAssertEqual(rig.state, LocationState(phase: .connecting, secondsLeft: 300))
        XCTAssertTrue(rig.peer.offers)
        XCTAssertEqual(rig.peer.relays.map(\.credential), [secret])

        rig.peer.report(.described(told(true)))
        rig.peer.report(.found(candidate()))
        rig.peer.report(.gathered)
        await settle()
        guard rig.server.sent.count == 3, case .description(let offer) = rig.server.sent[0],
              case .candidate(let found) = rig.server.sent[1], case .candidatesDone = rig.server.sent[2]
        else { return XCTFail("Not sent in order") }
        XCTAssertTrue(offer.offer)
        XCTAssertEqual(found.text, relayedCandidate)

        // A candidate waits until the other side's description is in place. An empty one is skipped.
        rig.server.answer = answered(session(signals: [(1, .candidate(candidate())), (2, .description(told(false))),
                                                       (3, .candidate(candidate(""))), (4, .candidatesDone)]))
        await rig.clock.advance(.seconds(1))
        XCTAssertEqual(rig.peer.accepted.map(\.offer), [false])
        XCTAssertTrue(rig.peer.candidates.isEmpty)
        rig.peer.report(.accepted)
        XCTAssertEqual(rig.peer.candidates.count, 1)
        // What the server repeats counts once.
        await rig.clock.advance(.seconds(1))
        XCTAssertEqual(rig.peer.accepted.count, 1)
        XCTAssertEqual(rig.peer.candidates.count, 1)

        XCTAssertTrue(rig.peer.said.isEmpty)
        rig.peer.report(.opened)
        XCTAssertEqual(rig.peer.said, [proof(ownProof)])
        XCTAssertEqual(rig.state.phase, .connecting)
        rig.peer.report(.said(proof()))
        XCTAssertEqual(rig.state.phase, .confirmed)
        XCTAssertNil(rig.state.received)
        rig.peer.report(.said(place()))
        XCTAssertEqual(rig.state.received?.latitude, 1.25)
        XCTAssertEqual(rig.state.received?.longitude, -2.5)
        // It keeps asking whether it is still allowed. Agreeing to the connection sent nothing but the proof.
        XCTAssertTrue(rig.positions.listeners.isEmpty)
        XCTAssertTrue(rig.positions.asked.isEmpty)
        let reads = rig.server.count("read")
        await rig.clock.advance(.seconds(30))
        XCTAssertGreaterThan(rig.server.count("read"), reads)
        XCTAssertEqual(rig.peer.said.count, 1)

        rig.sharing.stop()
        await rig.ended(.stopped)
        rig.sharing.close()
        XCTAssertEqual(rig.state, LocationState())
    }

    func testTheOtherSideAnswersTheOffer() async {
        let rig = Rig()
        rig.server.answer = answered(session(offers: false, signals: [(1, .description(told(true)))]))
        await rig.start()
        XCTAssertFalse(rig.peer.offers)
        XCTAssertEqual(rig.peer.accepted.map(\.offer), [true])
        // The proof may arrive before this side hears that the channel is open.
        rig.peer.report(.said(proof()))
        XCTAssertEqual(rig.state.phase, .connecting)
        rig.peer.report(.opened)
        rig.peer.report(.opened)
        XCTAssertEqual(rig.peer.said.count, 1)
        XCTAssertEqual(rig.state.phase, .confirmed)
    }

    func testNothingConnectsWithoutARelay() async {
        let rig = Rig()
        rig.server.answer = answered(session(relays: []))
        await rig.start()
        XCTAssertTrue(rig.peers.made.isEmpty)
        await rig.ended(.unavailable)
        // The server refused before it stored anything.
        let refused = Rig()
        refused.server.failure = RequestFailure(code: "LOCATION_RELAY_UNAVAILABLE", status: 503)
        await refused.start()
        await refused.ended(.unavailable, revokes: 0)
        XCTAssertEqual(refused.server.calls, ["agree"])
        let later = Rig()
        await later.start()
        later.server.failure = RequestFailure(code: "LOCATION_RELAY_UNAVAILABLE", status: 503)
        await later.clock.advance(.seconds(2))
        XCTAssertTrue(later.peers.made.isEmpty)
        await later.ended(.unavailable)
    }

    func testOnlyRelayedCandidatesLeaveThePhone() async {
        let rig = Rig()
        await rig.connecting()
        for text in ["candidate:1 1 udp 1 192.0.2.7 4000 typ host",
                     "candidate:1 1 udp 1 192.0.2.7 4000 typ srflx raddr 192.0.2.8 rport 1", "", "relay"] {
            rig.peer.report(.found(candidate(text)))
        }
        await settle()
        XCTAssertTrue(rig.server.sent.isEmpty)
    }

    func testAnythingButTheRightProofFirstEndsTheAttempt() async {
        let wrong: [String: String?] = [
            "wrong peer": proof(ownProof), "empty proof": proof(""), "binary": nil, "location first": place(),
            "not JSON": "canary", "no object": "[1]", "empty": "", "two values": proof() + proof(),
            "extra field": #"{"kind":"auth","proof":"\#(peerProof)","more":1}"#, "number": #"{"kind":"auth","proof":1}"#,
            "no proof": #"{"kind":"auth"}"#, "too long": proof().padding(toLength: 2049, withPad: " ", startingAt: 0)]
        for (name, message) in wrong {
            let rig = Rig()
            await rig.connecting()
            rig.peer.report(.opened)
            rig.peer.report(.said(message))
            await rig.ended(.invalidData, name)
        }
    }

    func testAnythingButALocationAfterTheProofEndsTheAttempt() async {
        let wrong: [String: String?] = [
            "replayed proof": proof(), "binary": nil, "too far north": place("90.1"), "too far west": place("1", "-180.1"),
            "text for a number": place(#""1.25""#), "no time": place(at: "noon"), "extra field": place(more: #","more":1"#),
            "unknown kind": place().replacingOccurrences(of: "\"location\"", with: "\"future\""),
            "cut off": String(place().dropLast()), "too long": place().padding(toLength: 2049, withPad: " ", startingAt: 0)]
        for (name, message) in wrong {
            let rig = Rig()
            await rig.confirmed()
            rig.peer.report(.said(place()))
            rig.peer.report(.said(message))
            await rig.ended(.invalidData, name)
        }
        let rig = Rig()
        await rig.confirmed()
        rig.peer.report(.said(place().padding(toLength: 2048, withPad: " ", startingAt: 0)))
        XCTAssertNotNil(rig.state.received)
    }

    func testSignalsThatDoNotBelongEndTheAttempt() async {
        let offer = (1, LocationSignal.description(told(true)))
        let wrong: [String: LocationSession] = [
            "second offer": session(offers: false, signals: [offer, (2, .description(told(true)))]),
            "answer to an answerer": session(offers: false, signals: [(1, .description(told(false)))]),
            "offer to an offerer": session(signals: [offer]),
            "video": session(offers: false, signals: [(1, .description(told(true, sdp + "m=video 9 RTP/SAVPF 96\r\n")))]),
            "no channel": session(offers: false, signals: [(1, .description(told(true, "v=0\r\n")))]),
            "another session": session("84111111-1111-4111-8111-111111111111")]
        for (name, next) in wrong {
            let rig = Rig()
            await rig.connecting(offers: next.offers)
            rig.server.answer = answered(next)
            await rig.clock.advance(.seconds(1))
            await rig.ended(.invalidData, name)
        }
        let rig = Rig()
        await rig.connecting()
        rig.peer.report(.unexpected)
        await rig.ended(.invalidData)
    }

    func testALostConnectionEndsTheAttemptForGood() async {
        for (event, why) in [(PeerEvent.lost, LocationState.Ending.interrupted), (.failed, .failed), (.closed, .stopped)] {
            let rig = Rig()
            await rig.confirmed()
            rig.peer.report(event)
            await rig.ended(why)
        }
        let rig = Rig()
        await rig.connecting()
        rig.peer.report(.closed)
        await rig.ended(.interrupted)
    }

    func testEveryWaitHasAnEnd() async {
        let alone = Rig()
        await alone.start()
        await alone.clock.advance(.milliseconds(119_999))
        XCTAssertEqual(alone.state.phase, .waiting)
        await alone.clock.advance(.milliseconds(1))
        await alone.ended(.nobodyCame)

        let silent = Rig()
        await silent.connecting()
        await silent.clock.advance(.milliseconds(24_999))
        XCTAssertEqual(silent.state.phase, .connecting)
        await silent.clock.advance(.milliseconds(1))
        await silent.ended(.timedOut)

        // By what is left of the server's time.
        let short = Rig()
        await short.confirmed(life: .seconds(10))
        XCTAssertEqual(short.state.secondsLeft, 10)
        await short.clock.advance(.milliseconds(9_999))
        XCTAssertEqual(short.state.phase, .confirmed)
        await short.clock.advance(.milliseconds(1))
        await short.ended(.expired)

        // Never longer than five minutes, even when the server says so.
        let long = Rig()
        await long.confirmed(life: .seconds(3000))
        await long.clock.advance(.seconds(300))
        await long.ended(.expired)
    }

    func testASlowAnswerDoesNotLengthenTheSession() async {
        let rig = Rig(), gate = Gate()
        rig.server.agreeing = gate
        rig.server.answer = answered(session(life: .seconds(10)))
        await rig.start()
        rig.clock.skip(.seconds(4))
        gate.open()
        await settle()
        XCTAssertEqual(rig.state.secondsLeft, 6)
        // What arrives after the end counts for nothing, even before the countdown has noticed.
        rig.clock.skip(.seconds(6))
        rig.peer.report(.opened)
        await rig.ended(.expired)
    }

    func testTheServersRefusalEndsTheAttempt() async {
        let refusals: [(RequestFailure, LocationState.Ending, Int)] = [
            (RequestFailure(code: "LOCATION_SHARING_NOT_AUTHORIZED", status: 403), .notAllowed, 0),
            (RequestFailure(code: "AUTHENTICATION_REQUIRED", status: 401), .notAllowed, 0),
            (RequestFailure(code: "LOCATION_SESSION_UNAVAILABLE", status: 409), .sessionOver, 0),
            (RequestFailure(code: "LOCATION_EXCHANGE_DISABLED", status: 503), .paused, 1),
            (RequestFailure(code: "MAINTENANCE_MODE_ACTIVE", status: 503), .paused, 1),
            (RequestFailure(code: "RATE_LIMITED", status: 429), .failed, 1),
            (RequestFailure(code: "INVALID_RESPONSE", status: 200), .failed, 1),
            (RequestFailure(code: "OFFLINE"), .offline, 1)]
        for (failure, why, revokes) in refusals {
            let reading = Rig()
            await reading.confirmed()
            reading.server.failure = failure
            await reading.clock.advance(.seconds(2))
            await reading.ended(why, revokes: revokes, failure.code)
            let sending = Rig()
            await sending.connecting()
            sending.server.sendFailure = failure
            sending.peer.report(.described(told(true)))
            await sending.ended(why, revokes: revokes, failure.code)
        }
        // The other person stopped, or a block or a decision ended it.
        let rig = Rig()
        await rig.confirmed()
        rig.server.answer = answered(nil, agreed: false)
        await rig.clock.advance(.seconds(2))
        await rig.ended(.sessionOver, revokes: 0)
    }

    func testAnAgreementThatMayHaveArrivedIsTakenBack() async {
        for (failure, revokes) in [(RequestFailure(code: "OFFLINE"), 1), (RequestFailure(code: "REQUEST_FAILED", status: 500), 1),
                                   (RequestFailure(code: "LOCATION_SHARING_NOT_AUTHORIZED", status: 403), 0),
                                   (RequestFailure(code: "LOCATION_EXCHANGE_DISABLED", status: 503), 0)] {
            let rig = Rig()
            rig.server.failure = failure
            await rig.start()
            XCTAssertEqual(rig.state.phase, .ended)
            XCTAssertEqual(rig.server.count("revoke"), revokes, failure.code)
        }
    }

    func testStoppingBeforeTheServerAnswersStillReachesIt() async {
        let rig = Rig(), gate = Gate()
        rig.server.agreeing = gate
        rig.server.answer = answered(session())
        await rig.start()
        rig.sharing.leave()
        XCTAssertEqual(rig.state.ending, .left)
        XCTAssertEqual(rig.server.count("revoke"), 0)
        gate.open()
        await rig.ended(.left)
        XCTAssertTrue(rig.peers.made.isEmpty)
        await rig.sharing.settled()
    }

    func testTheNextAttemptWaitsUntilTheServerKnowsTheEndOfTheLast() async {
        let rig = Rig(), gate = Gate()
        rig.server.revokes = gate
        await rig.start()
        rig.sharing.stop()
        await rig.start()
        XCTAssertEqual(rig.state.phase, .agreeing)
        // One stopped while it waits does not let the next one pass.
        rig.sharing.stop()
        await rig.start()
        XCTAssertEqual(rig.server.calls, ["agree", "revoke"])
        gate.open()
        await settle()
        XCTAssertEqual(rig.server.calls, ["agree", "revoke", "agree"])
        XCTAssertEqual(rig.state.phase, .waiting)
    }

    func testASessionIsUsedOnce() async {
        let rig = Rig()
        await rig.connecting()
        rig.sharing.close()
        await rig.start()
        XCTAssertEqual(rig.peers.made.count, 1)
        await rig.ended(.sessionOver, revokes: 2)
    }

    func testNothingSecretIsPrinted() async {
        let rig = Rig()
        await rig.confirmed()
        rig.peer.report(.said(place("12.3456", "65.4321")))
        rig.sharing.share()
        await rig.clock.advance(.seconds(1))
        rig.positions.find()
        XCTAssertEqual(rig.peer.said.count, 2)
        XCTAssertNotNil(rig.state.received)
        var text = ""
        dump(rig.sharing, to: &text)
        dump(rig.state, to: &text)
        dump(answered(session(signals: [(1, .candidate(candidate()))])), to: &text)
        let held: [Any] = [session(), relay, told(true), candidate(), LocationSignal.description(told(true)),
                           PeerEvent.said(place("12.3456")), PeerEvent.found(candidate()),
                           SharedLocation(latitude: 12.3456, longitude: 65.4321, capturedAt: serverStart),
                           Position(latitude: 12.3456, longitude: 65.4321, accuracy: 1, age: .zero, time: serverStart)]
        for value in held {
            dump(value, to: &text)
            text += String(describing: value) + String(reflecting: value)
        }
        for canary in [sessionID, ownProof, peerProof, secret, "192.0.2", "198.51", "12.34", "65.43", "98.76"] {
            XCTAssertFalse(text.contains(canary), canary)
        }
        rig.sharing.stop()
    }
}

/// What this phone sends of its own position, in every order of events, without a phone.
@MainActor
final class PositionSharingTests: XCTestCase {
    /// Confirmed, with the button pressed and the phone listening.
    private func sending(line: UInt = #line) async -> Rig {
        let rig = Rig()
        await rig.confirmed(line: line)
        rig.sharing.share()
        await rig.clock.advance(.seconds(1))
        XCTAssertEqual(rig.state.own.phase, .looking, line: line)
        XCTAssertEqual(rig.positions.listening, 1, line: line)
        return rig
    }
    private func sent(_ rig: Rig) -> Int { rig.peer.said.count - 1 }
    /// The connection stays, and what still arrives is not sent.
    private func stopped(_ rig: Rig, _ why: OwnPosition.Trouble?, line: UInt = #line) async {
        XCTAssertEqual(rig.state.own.trouble, why, line: line)
        XCTAssertEqual(rig.state.own.phase, .off, line: line)
        XCTAssertTrue(rig.positions.listeners.allSatisfy { $0.removed == 1 }, line: line)
        XCTAssertEqual(rig.state.phase, .confirmed, line: line)
        let before = sent(rig)
        await rig.clock.advance(.seconds(1))
        rig.positions.find()
        rig.positions.listeners.forEach { $0.changed() }
        XCTAssertEqual(sent(rig), before, line: line)
        XCTAssertEqual(rig.state.own.trouble, why, line: line)
        XCTAssertEqual(rig.server.count("revoke"), 0, line: line)
    }

    func testAGoodPositionGoesOutInTheAgreedFormAndNothingElse() async throws {
        let rig = await sending()
        rig.positions.find(age: .milliseconds(500))
        XCTAssertEqual(sent(rig), 1)
        let message = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(rig.peer.said[1].utf8)) as? NSDictionary)
        XCTAssertEqual(message, ["kind": "location", "latitude": 12.3456789, "longitude": -98.7654321,
                                 "capturedAt": "2026-12-24T12:00:01.500Z"])
        XCTAssertEqual(rig.state.own.phase, .sending)
        XCTAssertEqual(rig.state.own.sent?.capturedAt, serverStart.addingTimeInterval(1.5))
        XCTAssertEqual(rig.state.own.sent?.accuracyMeters, 9)
        await rig.clock.advance(.seconds(5))
        XCTAssertEqual(rig.state.own.sent?.secondsAgo, 5)
        // The other side reads what this one writes.
        rig.peer.report(.said(rig.peer.said[1]))
        XCTAssertEqual(rig.state.received?.latitude, 12.3456789)
    }

    func testOnlyAPositionTakenAfterThePressAndStillFreshIsSent() async {
        let rig = await sending()
        // The press was a second ago. One the phone already had, and one from that very moment, do not count.
        rig.positions.find(age: .seconds(60))
        rig.positions.find(age: .seconds(1))
        await rig.clock.advance(.seconds(20))
        rig.positions.find(age: .milliseconds(10_001))
        // From the future, by the phone's own clock.
        rig.positions.find(age: .milliseconds(-1))
        XCTAssertEqual(sent(rig), 0)
        rig.positions.find(age: .seconds(10))
        XCTAssertEqual(sent(rig), 1)
        // The same one again is not a new one.
        await rig.clock.advance(.seconds(10))
        rig.positions.find(age: .seconds(20))
        XCTAssertEqual(sent(rig), 1)
    }

    func testAPositionThatIsNotExactEnoughIsNotSent() async {
        let rig = await sending()
        for accuracy in [nil, 0, -1, .nan, .infinity, 50.1, 2000] as [Double?] { rig.positions.find(accuracy: accuracy) }
        rig.positions.find(latitude: .nan)
        rig.positions.find(longitude: 180.1)
        XCTAssertEqual(sent(rig), 0)
        XCTAssertEqual(rig.state.own.phase, .looking)
        rig.positions.find(accuracy: 50)
        XCTAssertEqual(sent(rig), 1)
    }

    func testNothingIsSentFasterThanEveryTenSecondsAlsoWhenStartedAgain() async {
        let rig = await sending()
        for _ in 0..<20 {
            rig.positions.find()
            await rig.clock.advance(.milliseconds(500))
        }
        XCTAssertEqual(sent(rig), 1)
        rig.positions.find()
        XCTAssertEqual(sent(rig), 2)
        rig.sharing.stopSharing()
        rig.sharing.share()
        await rig.clock.advance(.milliseconds(9_999))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 2)
        XCTAssertEqual(rig.state.own.phase, .looking)
        await rig.clock.advance(.milliseconds(1))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 3)
    }

    func testOneConnectionSendsALimitedNumber() async {
        let rig = await sending()
        for _ in 0..<29 {
            rig.positions.find()
            await rig.clock.advance(.seconds(10))
        }
        // Starting again does not count from the beginning.
        rig.sharing.stopSharing()
        rig.sharing.share()
        await rig.clock.advance(.milliseconds(1))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 30)
        await stopped(rig, .enough)
        rig.sharing.share()
        await stopped(rig, .enough)
        XCTAssertEqual(rig.positions.listeners.count, 2)
    }

    func testThePhoneStopsLookingAfterAMinute() async {
        let rig = await sending()
        rig.positions.find(accuracy: 80)
        await rig.clock.advance(.milliseconds(58_999))
        XCTAssertEqual(rig.state.own.phase, .looking)
        await rig.clock.advance(.milliseconds(1))
        await stopped(rig, .notFound)
        // Another press looks again.
        rig.sharing.share()
        XCTAssertNil(rig.state.own.trouble)
        await rig.clock.advance(.milliseconds(1))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 1)
        // Also when it had found some before.
        await rig.clock.advance(.seconds(21))
        XCTAssertEqual(rig.state.own.phase, .looking)
        await rig.clock.advance(.seconds(60))
        await stopped(rig, .notFound)
    }

    func testStopSendingKeepsTheConnectionAndNeedsAnotherPress() async {
        let rig = await sending()
        rig.positions.find()
        rig.sharing.stopSharing()
        await stopped(rig, nil)
        XCTAssertNotNil(rig.state.own.sent)
        await rig.clock.advance(.seconds(10))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 1)
        XCTAssertEqual(rig.positions.listeners.count, 1)
    }

    func testEachPressAsksOnceForWhatIsMissing() async {
        let rig = Rig()
        await rig.confirmed()
        rig.positions.allowed = .undecided
        rig.sharing.share()
        XCTAssertEqual(rig.positions.asked, ["permission"])
        rig.positions.answer(.approximate)
        XCTAssertEqual(rig.positions.asked, ["permission", "exactness"])
        XCTAssertTrue(rig.positions.listeners.isEmpty)
        // Declined: nothing is sent, and the connection stays.
        rig.positions.answer(.approximate)
        await stopped(rig, .approximate)
        XCTAssertEqual(rig.positions.asked.count, 2)
        rig.sharing.share()
        XCTAssertNil(rig.state.own.trouble)
        XCTAssertEqual(rig.positions.asked, ["permission", "exactness", "exactness"])
        rig.positions.answer(.exact)
        // The same answer twice starts nothing more.
        rig.positions.answer(.exact)
        XCTAssertEqual(rig.positions.listeners.count, 1)
        await rig.clock.advance(.milliseconds(1))
        rig.positions.find()
        XCTAssertEqual(sent(rig), 1)
    }

    func testARefusalSendsNothingAndLocationTurnedOffIsSaid() async {
        for (off, why) in [(false, OwnPosition.Trouble.refused), (true, .switchedOff)] {
            let rig = Rig()
            await rig.confirmed()
            rig.positions.switchedOff = off
            rig.positions.allowed = .undecided
            rig.sharing.share()
            rig.positions.answer(.refused)
            await stopped(rig, why)
            // iOS does not ask again after a refusal.
            rig.sharing.share()
            await stopped(rig, why)
            XCTAssertEqual(rig.positions.asked, ["permission"])
            XCTAssertTrue(rig.positions.listeners.isEmpty)
        }
    }

    func testAPermissionTakenAwayStopsItAtOnce() async {
        for (allowed, why) in [(PositionPermission.approximate, OwnPosition.Trouble.approximate), (.refused, .takenAway)] {
            // The phone says so, the next position notices it, or the next second does.
            let said = await sending()
            said.positions.allowed = allowed
            said.positions.listeners[0].changed()
            await stopped(said, why)
            let found = await sending()
            found.positions.allowed = allowed
            found.positions.find()
            XCTAssertEqual(sent(found), 0)
            await stopped(found, why)
            let silent = await sending()
            silent.positions.allowed = allowed
            await silent.clock.advance(.seconds(1))
            await stopped(silent, why)
        }
    }

    func testEveryEndTakesTheListenerAwayAndDropsWhatComesLate() async {
        func failure(_ code: String, _ status: Int = 0) -> (Rig) async -> Void {
            { rig in
                rig.server.failure = RequestFailure(code: code, status: status)
                await rig.clock.advance(.seconds(2))
            }
        }
        let ends: [(String, (Rig) async -> Void)] = [
            ("stop", { $0.sharing.stop() }), ("background or lock", { $0.sharing.leave() }),
            ("screen, sign-out or block", { $0.sharing.close() }),
            ("other person stopped", { $0.peer.report(.closed) }), ("lost", { $0.peer.report(.lost) }),
            ("failed", { $0.peer.report(.failed) }), ("bad data", { $0.peer.report(.said("{}")) }),
            ("expiry", { await $0.clock.advance(.seconds(300)) }),
            // Before the countdown has noticed, so the position itself does.
            ("expiry, position first", { rig in
                rig.clock.skip(.seconds(300))
                rig.positions.find()
            }),
            ("not allowed", failure("LOCATION_SHARING_NOT_AUTHORIZED", 403)),
            ("pause", failure("LOCATION_EXCHANGE_DISABLED", 503)), ("offline", failure("OFFLINE")),
            ("session over", { rig in
                rig.server.answer = answered(nil, agreed: false)
                await rig.clock.advance(.seconds(2))
            })]
        for (name, end) in ends {
            let rig = await sending()
            rig.positions.find()
            rig.peer.report(.said(place()))
            XCTAssertNotNil(rig.state.received, name)
            await end(rig)
            await settle()
            XCTAssertFalse(rig.state.running, name)
            XCTAssertEqual(rig.positions.listeners.map(\.removed), [1], name)
            XCTAssertNil(rig.state.received, name)
            XCTAssertEqual(rig.state.own, OwnPosition(), name)
            let shown = rig.state
            await rig.clock.advance(.seconds(10))
            rig.positions.find()
            rig.positions.listeners[0].changed()
            rig.sharing.stopSharing()
            rig.sharing.share()
            XCTAssertEqual(sent(rig), 1, name)
            XCTAssertEqual(rig.positions.listeners.count, 1, name)
            XCTAssertEqual(rig.state, shown, name)
        }
    }

    func testAnAnswerToALateQuestionStartsNothing() async {
        for end in [{ $0.leave() }, { $0.stopSharing() }] as [@MainActor (LocationSharing) -> Void] {
            let rig = Rig()
            await rig.confirmed()
            rig.positions.allowed = .undecided
            rig.sharing.share()
            end(rig.sharing)
            rig.positions.answer(.exact)
            XCTAssertTrue(rig.positions.listeners.isEmpty)
            XCTAssertEqual(sent(rig), 0)
        }
        // Nor before the connection is confirmed.
        let early = Rig()
        early.sharing.share()
        await early.connecting()
        early.sharing.share()
        XCTAssertTrue(early.positions.listeners.isEmpty)
        // A position for the last attempt does not go out over the next one.
        let rig = await sending()
        rig.sharing.stop()
        await settle()
        rig.server.answer = answered(session("84111111-1111-4111-8111-111111111111"))
        await rig.start()
        rig.peer.report(.opened)
        rig.peer.report(.said(proof()))
        XCTAssertEqual(rig.state.phase, .confirmed)
        await rig.clock.advance(.seconds(1))
        rig.positions.find()
        XCTAssertEqual(rig.peers.made.map(\.said.count), [1, 1])
    }

    func testTheOtherPersonsPositionGrowsOldByAClockThatNobodySets() async {
        let rig = Rig(), zero = rig.clock.now
        rig.server.time = { serverStart.addingTimeInterval((rig.clock.now - zero) / .seconds(1)) }
        await rig.confirmed()
        rig.peer.report(.said(place(at: "2026-12-24T12:00:00Z")))
        XCTAssertEqual(rig.state.receivedAge, 0)
        await rig.clock.advance(.seconds(61))
        XCTAssertEqual(rig.state.receivedAge, 61)
        // Old when it came.
        rig.peer.report(.said(place(at: "2026-12-24T11:50:01Z")))
        XCTAssertEqual(rig.state.receivedAge, 660)
        // A device whose clock is ahead cannot make it younger than its time here.
        rig.peer.report(.said(place(at: "2036-12-24T12:00:00Z")))
        XCTAssertEqual(rig.state.receivedAge, 0)
        await rig.clock.advance(.seconds(7))
        XCTAssertEqual(rig.state.receivedAge, 7)
    }
}

/// Records what the app asks of the phone. Nothing reaches the real location service.
private final class SpyManager: CLLocationManager {
    var status = CLAuthorizationStatus.authorizedAlways, accuracy = CLAccuracyAuthorization.fullAccuracy
    var calls: [String] = []
    override var authorizationStatus: CLAuthorizationStatus { status }
    override var accuracyAuthorization: CLAccuracyAuthorization { accuracy }
    override func startUpdatingLocation() { calls.append("start") }
    override func stopUpdatingLocation() { calls.append("stop") }
    override func requestLocation() { calls.append("once") }
    override func requestAlwaysAuthorization() { calls.append("always") }
    override func requestWhenInUseAuthorization() { calls.append("in use") }
    override func requestTemporaryFullAccuracyAuthorization(withPurposeKey purposeKey: String,
                                                            completion: (((any Error)?) -> Void)? = nil) {
        calls.append(purposeKey)
        completion?(nil)
    }
}

/// The adapter for Core Location, and that every end really tells the phone to stop.
@MainActor
final class PhonePositionsTests: XCTestCase {
    func testEveryEndTellsThePhoneToStop() async {
        for end in [{ $0.stop() }, { $0.leave() }, { $0.close() }, { $0.stopSharing() }] as [@MainActor (LocationSharing) -> Void] {
            let manager = SpyManager(), rig = Rig()
            rig.server.answer = answered(session())
            rig.sharing.start(on: rig.server, with: rig.peers, positions: PhonePositions(manager: manager))
            await settle()
            rig.peer.report(.opened)
            rig.peer.report(.said(proof()))
            XCTAssertEqual(manager.calls, [])
            rig.sharing.share()
            XCTAssertEqual(manager.calls, ["start"])
            await rig.clock.advance(.seconds(5))
            func report(_ age: Double) {
                let place = CLLocationCoordinate2D(latitude: 12.3456789, longitude: -98.7654321)
                manager.delegate?.locationManager?(manager, didUpdateLocations: [CLLocation(
                    coordinate: place, altitude: 0, horizontalAccuracy: 8, verticalAccuracy: -1,
                    timestamp: Date(timeIntervalSinceNow: -age))])
            }
            // The phone begins with one it had already.
            report(30)
            XCTAssertEqual(rig.peer.said.count, 1)
            report(1)
            XCTAssertEqual(rig.peer.said.count, 2)
            end(rig.sharing)
            XCTAssertEqual(manager.calls, ["start", "stop"])
            await rig.clock.advance(.seconds(10))
            report(1)
            XCTAssertEqual(rig.peer.said.count, 2)
        }
    }

    func testAsksWhileInUseAndThenForTheExactPosition() async {
        let manager = SpyManager()
        manager.status = .notDetermined
        let positions = PhonePositions(manager: manager)
        XCTAssertEqual(positions.allowed, .undecided)
        XCTAssertFalse(manager.pausesLocationUpdatesAutomatically)
        var answers = 0
        positions.askForPermission { answers += 1 }
        // The phone also reports before the person has answered.
        positions.locationManagerDidChangeAuthorization(manager)
        XCTAssertEqual(answers, 0)
        manager.status = .authorizedAlways
        manager.accuracy = .reducedAccuracy
        positions.locationManagerDidChangeAuthorization(manager)
        positions.locationManagerDidChangeAuthorization(manager)
        XCTAssertEqual(answers, 1)
        XCTAssertEqual(positions.allowed, .approximate)
        positions.askForExactness { answers += 1 }
        await settle()
        XCTAssertEqual(answers, 2)
        XCTAssertEqual(manager.calls, ["in use", "ExactLocationExchange"])
        manager.accuracy = .fullAccuracy
        XCTAssertEqual(positions.allowed, .exact)
        for status in [CLAuthorizationStatus.denied, .restricted] {
            manager.status = status
            XCTAssertEqual(positions.allowed, .refused)
        }
    }
}

/// What goes over the network, with the answers the server's own tests write.
@MainActor
final class LocationAPITests: XCTestCase {
    private let connection = "81111111-1111-4111-8111-111111111111"
    private var token: String?

    override func setUp() async throws {
        StubServer.calls = []
        token = "session"
    }

    private func api(_ connection: String? = nil) -> LocationAPI {
        LocationAPI(api: MemberAPI(http: StubServer.http(), token: { self.token }, refused: {}),
                    connection: connection ?? self.connection)
    }
    private func answer(_ body: String, _ status: Int = 200) { StubServer.answer = { _ in (status, body) } }

    func testAgreesAndReadsASessionThatGoesThroughTheRelay() async throws {
        answer(try StubServer.fixture("location-session-relay"))
        let agreed = try await api().agree()
        let session = try XCTUnwrap(agreed.session)
        XCTAssertTrue(agreed.agreed)
        XCTAssertEqual(agreed.fresh, .seconds(120))
        XCTAssertEqual(session.life, .seconds(300))
        XCTAssertEqual(session.serverTime, serverStart)
        XCTAssertTrue(session.offers)
        XCTAssertEqual([session.ownProof, session.peerProof], [ownProof, peerProof])
        XCTAssertEqual(session.relays.map(\.urls.count), [2])
        let sent = StubServer.calls[0]
        XCTAssertEqual("\(sent.method) \(sent.path)", "POST /api/location/consent")
        XCTAssertEqual(sent.body as NSDictionary, ["connectionId": connection, "consent": true])
        XCTAssertNotNil(sent.headers["Idempotency-Key"])
        _ = try await api().read(after: 7)
        XCTAssertEqual(StubServer.calls[1].path, "/api/location/session?connectionId=\(connection)&after=7")
    }

    func testASessionWithoutRelayOnlySettingsHasNoRelay() async throws {
        answer(try StubServer.fixture("location-session-direct"))
        let direct = try await api().agree()
        XCTAssertEqual(direct.session?.relays.count, 0)
        answer(try StubServer.fixture("location-session-relay")
            .replacingOccurrences(of: #""iceTransportPolicy": "relay""#, with: #""iceTransportPolicy": "all""#))
        let mixed = try await api().agree()
        XCTAssertEqual(mixed.session?.relays.count, 0)
        let refusal = try StubServer.fixture("location-refusals")
        XCTAssertTrue(refusal.contains("LOCATION_RELAY_UNAVAILABLE"))
        answer(#"{"error":{"code":"LOCATION_RELAY_UNAVAILABLE","message":"private canary"}}"#, 503)
        let sharing = LocationSharing()
        sharing.start(on: api(), with: HandPeers(), positions: HandPositions())
        await sharing.settled()
        XCTAssertEqual(sharing.state.ending, .unavailable)
    }

    func testReadsSignalsInTheirOrderAndRefusesAnythingElse() async throws {
        let relay = try StubServer.fixture("location-session-relay")
        let candidate = #"{"sequence":2,"kind":"candidate","payload":{"candidate":"","sdpMid":null,"sdpMLineIndex":0,"usernameFragment":"x"}}"#
        let offer = #"{"sequence":1,"kind":"description","payload":{"type":"offer","sdp":"v=0"}}"#
        func with(_ signals: String) -> String { relay.replacingOccurrences(of: #""signals": []"#, with: #""signals": [\#(signals)]"#) }
        answer(with(candidate + "," + offer + #",{"sequence":3,"kind":"end-of-candidates","payload":{}}"#))
        let read = try await api().read(after: 0)
        XCTAssertEqual(read.session?.signals.map(\.sequence), [1, 2, 3])

        for over in ["revoked", "expired"] {
            answer(relay.replacingOccurrences(of: #""status": "pending""#, with: #""status": "\#(over)""#))
            let ended = try await api().read(after: 0)
            XCTAssertNil(ended.session, over)
        }
        let wrong = [relay.replacingOccurrences(of: connection, with: "82111111-1111-4111-8111-111111111111"),
                     relay.replacingOccurrences(of: peerProof, with: ownProof),
                     relay.replacingOccurrences(of: peerProof, with: "short"),
                     relay.replacingOccurrences(of: "offerer", with: "observer"),
                     relay.replacingOccurrences(of: "\"pending\"", with: "\"future\""),
                     relay.replacingOccurrences(of: "2026-12-24T12:05:00.000Z", with: "soon"),
                     with(#"{"sequence":1,"kind":"future","payload":{}}"#),
                     with(#"{"sequence":1,"kind":"description","payload":{"type":"pranswer","sdp":"v=0"}}"#),
                     "{}", "private canary"]
        for (index, body) in wrong.enumerated() {
            answer(body)
            do {
                _ = try await api().read(after: 0)
                XCTFail("Read answer \(index)")
            } catch { XCTAssertEqual(error as? RequestFailure, RequestFailure(code: "INVALID_RESPONSE", status: 200), "\(index)") }
        }
    }

    func testSendsSignalsWithEveryFieldTheServerWants() async throws {
        answer("{}")
        for signal in [LocationSignal.description(told(true)), .candidate(PeerCandidate(text: relayedCandidate, mid: nil, line: 0)),
                       .candidatesDone] { try await api().send(signal, in: sessionID) }
        let base: [String: Any] = ["connectionId": connection, "sessionId": sessionID]
        let expected: [[String: Any]] = [
            ["kind": "description", "payload": ["type": "offer", "sdp": sdp]],
            ["kind": "candidate", "payload": ["candidate": relayedCandidate, "sdpMid": NSNull(), "sdpMLineIndex": 0,
                                               "usernameFragment": NSNull()]],
            ["kind": "end-of-candidates", "payload": [String: Any]()]]
        XCTAssertEqual(StubServer.calls.map(\.path), Array(repeating: "/api/location/signal", count: 3))
        for (call, more) in zip(StubServer.calls, expected) {
            XCTAssertEqual(call.body as NSDictionary, base.merging(more) { $1 } as NSDictionary)
        }
    }

    func testTheEndIsSentWithTheSessionThereWas() async {
        answer("{}")
        let revoking = api().revoking()
        token = nil
        await revoking.value
        XCTAssertEqual(StubServer.calls.map(\.path), ["/api/location/revoke"])
        XCTAssertEqual(StubServer.calls.first?.headers["Authorization"], "Bearer session")
        XCTAssertEqual(StubServer.calls.first?.body as? NSDictionary, ["connectionId": connection])
    }
}
