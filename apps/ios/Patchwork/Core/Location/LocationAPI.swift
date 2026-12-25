import Foundation

// The values here hold secrets and network addresses. Each is `Unprinted`, so a log or a dump shows none of them.

/// A connection detail that one phone passes to the other through the server.
enum LocationSignal: Unprinted {
    case description(PeerDescription)
    case candidate(PeerCandidate)
    case candidatesDone
}

struct PeerDescription: Unprinted {
    let offer: Bool
    let sdp: String

    /// It asks for one data channel, and for no sound or picture.
    var dataOnly: Bool {
        let media = sdp.split(whereSeparator: \.isNewline).filter { $0.hasPrefix("m=") }
        return media.count == 1 && media[0].hasPrefix("m=application ")
    }
}

struct PeerCandidate: Unprinted {
    let text: String
    let mid: String?
    let line: Int?

    /// It leads through the relay, so it does not show the phone's own address.
    var relayed: Bool { text.components(separatedBy: " typ ").dropFirst().last?.hasPrefix("relay") == true }
}

struct RelayServer: Decodable, Unprinted {
    let urls: [String]
    let username, credential: String
}

/// Where one of the two people was, and when.
struct SharedLocation: Equatable, Unprinted {
    let latitude, longitude: Double
    let capturedAt: Date
}

/// One exchange as the server describes it to this person.
struct LocationSession: Unprinted {
    let id: String
    let offers: Bool
    let ownProof, peerProof: String
    /// Empty when the server did not say to use a relay and nothing else. Then nothing may connect.
    let relays: [RelayServer]
    /// What is left of it by the server's clock.
    let life: Duration
    /// The server's time of day when it answered.
    let serverTime: Date
    /// In the server's order, with the place of each.
    let signals: [(sequence: Int, signal: LocationSignal)]
}

struct LocationAnswer: Unprinted {
    /// This person's agreement still counts.
    let agreed: Bool
    let fresh: Duration
    /// Nil while there is none, and also once it is over.
    let session: LocationSession?
}

/// What the server does for one connection. It throws `RequestFailure`.
@MainActor
protocol LocationServer {
    func agree() async throws -> LocationAnswer
    func read(after: Int) async throws -> LocationAnswer
    func send(_ signal: LocationSignal, in session: String) async throws
    /// Ends whatever the connection has. It takes the member's session at once, because a sign-out is about to
    /// forget it. If the request gets lost, the server still ends the exchange after five minutes.
    func revoking() -> Task<Void, Never>
}

struct LocationAPI: LocationServer {
    let api: MemberAPI
    let connection: String

    func agree() async throws -> LocationAnswer {
        try answer(await api.send("POST", "/location/consent", body: Consent(connectionId: connection),
                                  idempotencyKey: UUID().uuidString))
    }

    func read(after: Int) async throws -> LocationAnswer {
        try answer(await api.get("/location/session", query: [URLQueryItem(name: "connectionId", value: connection),
                                                              URLQueryItem(name: "after", value: String(after))]))
    }

    func send(_ signal: LocationSignal, in session: String) async throws {
        let _: NoAnswer = try await api.send("POST", "/location/signal", body: SentSignal(
            connectionId: connection, sessionId: session, signal: signal), idempotencyKey: UUID().uuidString)
    }

    func revoking() -> Task<Void, Never> {
        let api = api.withPresentSession(), body = Revocation(connectionId: connection)
        return Task {
            let _: NoAnswer? = try? await api.send("POST", "/location/revoke", body: body, idempotencyKey: UUID().uuidString)
        }
    }

    private func answer(_ body: Body) throws -> LocationAnswer {
        guard body.connectionId == connection, let answer = body.checked else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        return answer
    }
}

// MARK: What is sent

private struct Consent: Encodable {
    let connectionId: String
    var consent = true
}

private struct Revocation: Encodable {
    let connectionId: String
}

private struct SentSignal: Encodable {
    let connectionId, sessionId: String
    let signal: LocationSignal

    private enum Key: String, CodingKey {
        case connectionId, sessionId, kind, payload
        case type, sdp, candidate, sdpMid, sdpMLineIndex, usernameFragment
    }

    func encode(to encoder: Encoder) throws {
        var body = encoder.container(keyedBy: Key.self)
        try body.encode(connectionId, forKey: .connectionId)
        try body.encode(sessionId, forKey: .sessionId)
        var payload = body.nestedContainer(keyedBy: Key.self, forKey: .payload)
        switch signal {
        case .description(let description):
            try body.encode("description", forKey: .kind)
            try payload.encode(description.offer ? "offer" : "answer", forKey: .type)
            try payload.encode(description.sdp, forKey: .sdp)
        case .candidate(let candidate):
            // The server wants all four fields. The library does not say the last one by itself.
            try body.encode("candidate", forKey: .kind)
            try payload.encode(candidate.text, forKey: .candidate)
            try payload.encode(candidate.mid, forKey: .sdpMid)
            try payload.encode(candidate.line, forKey: .sdpMLineIndex)
            try payload.encodeNil(forKey: .usernameFragment)
        case .candidatesDone:
            try body.encode("end-of-candidates", forKey: .kind)
        }
    }
}

// MARK: What is received

/// The server's answer as it was sent. `checked` is nil when anything in it is not as agreed.
private struct Body: Decodable, Unprinted {
    struct Consent: Decodable {
        let actorConsented: Bool
        let freshForSeconds: Int
    }
    struct Session: Decodable, Unprinted {
        let id, status, role, expiresAt: String
        let participantProof, expectedPeerProof, iceTransportPolicy: String?
        let iceServers: [RelayServer]?
        let signals: [Signal]
    }
    struct Signal: Decodable, Unprinted {
        struct Payload: Decodable, Unprinted {
            let type, sdp, candidate, sdpMid: String?
            let sdpMLineIndex: Int?
        }
        let sequence: Int
        let kind: String
        let payload: Payload
    }

    let connectionId, serverTime: String
    let consent: Consent
    let session: Session?

    var checked: LocationAnswer? {
        let over = session.map { ["revoked", "expired"].contains($0.status) } ?? true
        let current = over ? nil : session.flatMap { known($0) }
        guard over || current != nil else { return nil }
        return LocationAnswer(agreed: consent.actorConsented, fresh: .seconds(consent.freshForSeconds), session: current)
    }

    private func known(_ row: Session) -> LocationSession? {
        let signals = row.signals.compactMap(signal)
        // Two equal proofs would let the other side answer with ours.
        guard ["pending", "active"].contains(row.status), ["offerer", "answerer"].contains(row.role),
              UUID(uuidString: row.id) != nil, let own = proof(row.participantProof),
              let peer = proof(row.expectedPeerProof), own != peer, signals.count == row.signals.count,
              let expires = PublicTime.date(row.expiresAt), let now = PublicTime.date(serverTime) else { return nil }
        let relays = row.iceTransportPolicy == "relay" ? row.iceServers ?? [] : []
        guard relays.allSatisfy({ !$0.urls.isEmpty }) else { return nil }
        return LocationSession(id: row.id, offers: row.role == "offerer", ownProof: own, peerProof: peer, relays: relays,
                               life: .seconds(expires.timeIntervalSince(now)), serverTime: now,
                               signals: signals.sorted { $0.sequence < $1.sequence })
    }

    private func signal(_ row: Signal) -> (sequence: Int, signal: LocationSignal)? {
        switch (row.kind, row.payload.type) {
        case ("description", "offer"), ("description", "answer"):
            row.payload.sdp.map { (row.sequence, .description(PeerDescription(offer: row.payload.type == "offer", sdp: $0))) }
        case ("candidate", _):
            row.payload.candidate.map {
                (row.sequence, .candidate(PeerCandidate(text: $0, mid: row.payload.sdpMid, line: row.payload.sdpMLineIndex)))
            }
        case ("end-of-candidates", _): (row.sequence, .candidatesDone)
        default: nil
        }
    }

    private func proof(_ text: String?) -> String? {
        text?.wholeMatch(of: #/[A-Za-z0-9_-]{43}/#) == nil ? nil : text
    }
}
