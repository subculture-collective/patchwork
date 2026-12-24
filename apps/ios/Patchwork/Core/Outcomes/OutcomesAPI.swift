import Foundation

/// The outcome this person recorded for a connection. Only they are sent it.
struct OutcomeFeedback: Decodable, Equatable {
    let id, connectionId, outcome, submittedAt: String
    let rating: Int
    let comment: String?
    let tags: [String]

    var unsafe: Bool { tags.contains(OutcomesAPI.safetyTag) }
}

/// What is sent. The server wants the comment named even when there is none.
struct OutcomeReport: Encodable, Equatable {
    let connectionId, outcome: String
    let rating: Int
    let comment: String?
    let tags: [String]

    private enum Keys: String, CodingKey { case connectionId, outcome, rating, comment, tags }

    func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: Keys.self)
        try values.encode(connectionId, forKey: .connectionId)
        try values.encode(outcome, forKey: .outcome)
        try values.encode(rating, forKey: .rating)
        try values.encode(comment, forKey: .comment)
        try values.encode(tags, forKey: .tags)
    }
}

/// Requests for outcomes, as the signed-in member. They throw `RequestFailure`.
struct OutcomesAPI {
    static let safetyTag = "safety-concern"

    let api: MemberAPI

    private struct Mine: Decodable { let feedback: [OutcomeFeedback] }
    private struct Recorded: Decodable { let feedback: OutcomeFeedback }

    /// What this person recorded for the connection, or nil.
    func recorded(for connection: String) async throws -> OutcomeFeedback? {
        let mine: Mine = try await api.get("/outcomes/mine")
        return mine.feedback.first { $0.connectionId == connection }
    }

    func record(_ report: OutcomeReport, key: String) async throws -> OutcomeFeedback {
        let answer: Recorded = try await api.send("POST", "/outcomes", body: report, idempotencyKey: key)
        // An answer about another connection proves nothing.
        guard answer.feedback.connectionId == report.connectionId else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        return answer.feedback
    }
}
