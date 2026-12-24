import Foundation

/// A recorded decision, as an audit trail lists it.
protocol RecordedDecision {
    var id: String { get }
    /// The idempotency key that it was sent with.
    var key: String { get }
}

/// What became of this person's decision. Only after `recorded` was anything of theirs applied.
enum DecisionNotice: Equatable {
    case recorded, changed, decidedByOther, newReport, notRecorded, refused, noPasscode, notUnlocked

    /// The catalog key that says it.
    var words: String {
        switch self {
        case .recorded: "moderation.recorded"
        case .changed: "moderation.changed"
        case .decidedByOther: "moderation.decidedByOther"
        case .newReport: "moderation.newReport"
        case .notRecorded: "moderation.notRecorded"
        case .refused: "moderation.refused"
        case .noPasscode: "moderation.noPasscode"
        case .notUnlocked: "moderation.notUnlocked"
        }
    }

    /// Reads from a new `trail` what became of the decision sent with `key`. `known` are the entries this person
    /// had seen. `changed` says that the case is not as they saw it. Nil when the trail does not tell.
    static func settled<Entry: RecordedDecision>(key: String, trail: [Entry], known: Set<String>,
                                                 changed: Bool) -> (notice: DecisionNotice, other: Entry?)? {
        if trail.contains(where: { $0.key == key }) { return (.recorded, nil) }
        guard changed else { return nil }
        let other = trail.first { !known.contains($0.id) }
        return (other == nil ? .newReport : .decidedByOther, other)
    }
}

extension RequestFailure {
    /// The server may have done it all the same.
    var unclear: Bool { !(400..<500 ~= status) || code.hasPrefix("IDEMPOTENCY") }

    /// This person's role does not reach that far, or not any more.
    var deniesRole: Bool { status == 403 && code != "CURRENT_POLICY_CONSENT_REQUIRED" }

    /// The catalog key that says why a reviewer's request failed.
    var reviewWords: String {
        switch code {
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "CURRENT_POLICY_CONSENT_REQUIRED": "member.consentRequired"
        case ModerationAPI.caseMissing: "moderation.caseGone"
        case _ where status == 429: "safety.tooMany"
        case _ where endsSession: "auth.expired"
        default: "member.failed"
        }
    }
}
