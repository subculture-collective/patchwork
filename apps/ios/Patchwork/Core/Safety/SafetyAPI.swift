import Foundation

/// The reasons the server accepts, in the web form's order.
enum ReportReason: String, CaseIterable, Encodable {
    case spam, abuse, fraud, other
}

/// Reports and blocks. Both calls say whether this was new, and the server applies a repeated key once.
struct SafetyAPI {
    /// Counted as the server counts it, in UTF-16 units.
    static let detailsLimit = 1000

    let api: MemberAPI

    private struct Reported: Decodable { let reportId: String, created: Bool }
    private struct Blocked: Decodable { let blockId: String, created: Bool }

    /// Who published the record at `uri`, or nil when it is not one the server takes a report about.
    static func author(of uri: String) -> String? {
        uri.wholeMatch(of: #/at://(did:[^/]+)/[^/]+/[^/]+/#).map { String($0.1) }
    }

    func report(_ uri: String, reason: ReportReason, details: String, key: String) async throws -> Bool {
        struct Body: Encodable {
            let subjectUri: String
            let reason: ReportReason
            let details: String?
        }
        let body = Body(subjectUri: uri, reason: reason, details: details.isEmpty ? nil : details)
        let answer: Reported = try await api.send("POST", "/reports", body: body, idempotencyKey: key)
        return answer.created
    }

    func block(_ did: String, key: String) async throws -> Bool {
        let answer: Blocked = try await api.send("POST", "/blocks", body: ["subjectDid": did], idempotencyKey: key)
        return answer.created
    }
}
