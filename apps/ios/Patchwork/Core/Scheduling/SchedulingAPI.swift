import Foundation

/// The one time window of a connection. `timezone` is the name of the zone it was proposed in.
struct TimeWindow: Equatable {
    let connectionId, proposerDid, recipientDid: String
    let start, end: Date
    let timezone: String
    /// As the server sent it. One this version of the app does not know allows nothing.
    let status: String
    let version: Int
    /// Whether the server lets this member write the next proposal.
    let canPropose: Bool

    /// Without a window, either member writes the first one.
    static func mayPropose(_ window: TimeWindow?) -> Bool { window?.canPropose ?? true }

    func allows(_ decision: WindowDecision, _ did: String) -> Bool {
        switch decision {
        case .accept, .decline: status == "proposed" && recipientDid == did
        case .cancel: status == "confirmed"
        }
    }
}

enum WindowDecision: String {
    case accept, decline, cancel

    /// The status the window has afterwards.
    var status: String {
        switch self {
        case .accept: "confirmed"
        case .decline: "declined"
        case .cancel: "cancelled"
        }
    }
}

/// A change to send. Equal commands are the same change, so they repeat one key.
enum ScheduleCommand: Equatable {
    case propose(startAt: String, endAt: String, timezone: String, expectedVersion: Int?)
    case decide(WindowDecision, expectedVersion: Int)

    /// Whether `window`, as the server has it now, shows this change made by `did`.
    func landed(_ window: TimeWindow?, by did: String) -> Bool {
        guard let window else { return false }
        switch self {
        case .propose(let startAt, let endAt, let timezone, let expected):
            return window.version == (expected ?? 0) + 1 && window.proposerDid == did && window.timezone == timezone
                && window.start == PublicTime.date(startAt) && window.end == PublicTime.date(endAt)
        case .decide(let decision, let expected):
            return window.version == expected + 1 && window.status == decision.status
        }
    }
}

/// Requests for the time window of one connection, as the signed-in member. They throw `RequestFailure`.
/// Nothing here carries a place.
struct SchedulingAPI {
    let api: MemberAPI
    let did: String
    let connection: String

    private struct Row: Decodable {
        let connectionId, proposerDid, recipientDid, startAt, endAt, timezone, status: String
        let version: Int
        let canPropose: Bool
    }
    private struct Listed: Decodable { let windows: [Row] }
    private struct Answer: Decodable { let window: Row }
    private struct Proposal: Encodable {
        let connectionId, startAt, endAt, timezone: String
        let expectedVersion: Int?
    }
    private struct Decided: Encodable {
        let connectionId, action: String
        let expectedVersion: Int
    }

    /// The server lists the windows of all this member's connections. This is the one of this connection.
    func window() async throws -> TimeWindow? {
        let listed: Listed = try await api.get("/coordination/windows")
        return try listed.windows.map(shown).first { $0.connectionId == connection }
    }

    func send(_ command: ScheduleCommand, key: String) async throws {
        let answer: Answer
        switch command {
        case .propose(let startAt, let endAt, let timezone, let expectedVersion):
            answer = try await api.send("POST", "/coordination/windows",
                                        body: Proposal(connectionId: connection, startAt: startAt, endAt: endAt,
                                                       timezone: timezone, expectedVersion: expectedVersion),
                                        idempotencyKey: key)
        case .decide(let decision, let expectedVersion):
            answer = try await api.send("POST", "/coordination/window-decisions",
                                        body: Decided(connectionId: connection, action: decision.rawValue,
                                                      expectedVersion: expectedVersion),
                                        idempotencyKey: key)
        }
        try confirm(try shown(answer.window).connectionId == connection)
    }

    /// Only a window that names this member is shown.
    private func shown(_ row: Row) throws -> TimeWindow {
        try confirm(row.proposerDid == did || row.recipientDid == did)
        guard let start = PublicTime.date(row.startAt), let end = PublicTime.date(row.endAt) else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        let known = ["proposed", "confirmed", "declined", "cancelled", "expired"].contains(row.status)
        return TimeWindow(connectionId: row.connectionId, proposerDid: row.proposerDid,
                          recipientDid: row.recipientDid, start: start, end: end, timezone: row.timezone,
                          status: row.status, version: row.version, canPropose: known && row.canPropose)
    }

    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
