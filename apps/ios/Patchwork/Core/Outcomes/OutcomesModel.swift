import Foundation
import Observation

/// What is being typed about one completed connection. It is private, and it is only ever in memory.
struct OutcomeDraft: Equatable {
    var outcome: String?
    var rating: Int?
    var comment = ""
    var unsafe = false
}

/// The outcome of one completed connection, for the signed-in person: what they recorded, or the form for it.
/// Nothing in it is saved, and it goes away when the connection's screen closes or the session ends.
@MainActor @Observable
final class OutcomeModel {
    static let outcomes = ["successful", "partially-successful", "unsuccessful", "no-response", "cancelled"]
    /// The server's limit, counted as the server counts.
    static let maxComment = 2000

    enum Shown: Equatable {
        /// Not read yet.
        case loading
        /// A catalog key that says why it could not be read.
        case failed(String)
        case form
        case recorded(OutcomeFeedback)
    }

    private(set) var shown = Shown.loading
    var draft = OutcomeDraft()
    private(set) var sending = false
    /// A catalog key that says what happened to the last try.
    private(set) var notice: String?
    /// The report the server has not answered for, and its key. Sending the same again repeats the key.
    @ObservationIgnored private var unanswered: (report: OutcomeReport, key: String)?
    /// Only the answer to the newest read is shown.
    @ObservationIgnored private var asked = 0
    private let api: OutcomesAPI
    private let connection: String

    init(api: OutcomesAPI, connection: String) {
        self.api = api
        self.connection = connection
    }

    func load() async {
        // A send reads for itself when it is done.
        if !sending { await read() }
    }

    /// Sends what was typed. It answers true when the server said no, so the connection may have changed.
    @discardableResult
    func send() async -> Bool {
        guard !sending, shown == .form else { return false }
        notice = nil
        guard let outcome = draft.outcome, let rating = draft.rating else {
            notice = "outcomes.chooseBoth"
            return false
        }
        let comment = draft.comment.trimmingCharacters(in: .whitespacesAndNewlines)
        guard comment.utf16.count <= Self.maxComment else {
            notice = "outcomes.shorten"
            return false
        }
        let report = OutcomeReport(connectionId: connection, outcome: outcome, rating: rating,
                                   comment: comment.isEmpty ? nil : comment,
                                   tags: draft.unsafe ? [OutcomesAPI.safetyTag] : [])
        let key = unanswered?.report == report ? unanswered!.key : UUID().uuidString
        unanswered = (report, key)
        sending = true
        defer { sending = false }
        // A read already under way would show the state from before.
        asked += 1
        var saved: OutcomeFeedback?, refused: RequestFailure?
        do {
            saved = try await api.record(report, key: key)
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            if failure.changedNothing || failure.status == 400 { refused = failure }
        }
        if saved != nil || refused != nil { unanswered = nil }
        await read()
        if let saved {
            record(saved)
        } else if let refused {
            notice = Self.refusal(refused.code)
        } else if case .recorded(let found) = shown {
            record(found)
        } else {
            notice = "outcomes.unconfirmed"
        }
        return refused != nil
    }

    private func read() async {
        asked += 1
        let ticket = asked
        do {
            let found = try await api.recorded(for: connection)
            guard ticket == asked else { return }
            if let found {
                // A later read can confirm what a lost answer left open.
                if notice == "outcomes.unconfirmed" { record(found) } else { keep(found) }
            } else {
                shown = .form
            }
        } catch is CancellationError {
            // The row left the screen.
        } catch {
            guard ticket == asked else { return }
            // What was shown may no longer be this person's to see. What was typed is theirs.
            shown = .failed(OffersModel.failure((error as? RequestFailure)?.code ?? ""))
        }
    }

    private func keep(_ found: OutcomeFeedback) {
        shown = .recorded(found)
        draft = OutcomeDraft()
        unanswered = nil
    }

    private func record(_ found: OutcomeFeedback) {
        keep(found)
        notice = found.unsafe ? "outcomes.recordedSafety" : "outcomes.recorded"
    }

    /// Why the server said no. Nothing was recorded.
    static func refusal(_ code: String) -> String {
        switch code {
        case "OUTCOME_FEEDBACK_ALREADY_SUBMITTED": "outcomes.refusedAlready"
        case "OUTCOME_FEEDBACK_NOT_AVAILABLE": "outcomes.refusedNotCompleted"
        case "INVALID_OUTCOME_FEEDBACK": "outcomes.refusedInvalid"
        case "OUTCOME_FEEDBACK_FORBIDDEN": "offers.refusedForbidden"
        default: InboxModel.refusal(code)
        }
    }

    /// The words for an outcome. One this version of the app does not know is never shown as another.
    static func name(_ outcome: String) -> String {
        switch outcome {
        case "successful": "outcomes.successful"
        case "partially-successful": "outcomes.partially"
        case "unsuccessful": "outcomes.unsuccessful"
        case "no-response": "outcomes.noResponse"
        case "cancelled": "outcomes.cancelled"
        default: "status.unknown"
        }
    }
}
