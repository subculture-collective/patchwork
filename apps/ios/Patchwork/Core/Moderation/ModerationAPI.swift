import Foundation

/// A word the server uses. `unknown` stands for one that this version of the app does not know.
protocol ModerationWord: TransportState, CaseIterable, Hashable {
    /// The catalog key that says it.
    var words: String { get }
}

extension ModerationWord {
    /// Those that a person can choose, in the web console's order.
    static var choices: [Self] { allCases.filter { $0 != unknown } }
}

struct CaseState: Decodable, Hashable {
    enum Status: String, ModerationWord {
        case queued, resolved, unknown

        var words: String {
            switch self {
            case .queued: "moderation.queued"
            case .resolved: "moderation.resolved"
            case .unknown: "moderation.unknown"
            }
        }
    }

    /// What a moderator put on the content. It hides the content until it is removed.
    enum Mark: String, ModerationWord {
        case visible, delisted, suspended, unknown

        var words: String {
            switch self {
            case .visible: "moderation.markNone"
            case .delisted: "moderation.delisted"
            case .suspended: "moderation.suspended"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Appeal: String, ModerationWord {
        case none, pending, underReview = "under-review", upheld, rejected, unknown

        var words: String {
            switch self {
            case .none: "moderation.appealNone"
            case .pending: "moderation.appealPending"
            case .underReview: "moderation.appealReview"
            case .upheld: "moderation.appealUpheld"
            case .rejected: "moderation.appealRejected"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum CodingKeys: String, CodingKey { case status = "queueStatus", mark = "visibility", appeal = "appealState" }

    var status: Status
    var mark: Mark
    var appeal: Appeal

    var known: Bool { status != .unknown && mark != .unknown && appeal != .unknown }

    /// Where `action` leads, as the server decides. Nil when it would refuse.
    func after(_ action: CaseAction, newEvidence: Bool) -> CaseState? {
        guard known else { return nil }
        let appealing = appeal == .pending || appeal == .underReview
        var next = self
        switch action {
        case .reopen:
            guard status == .resolved, newEvidence, !appealing else { return nil }
            next.status = .queued
        case .suspend: (next.status, next.mark) = (.resolved, .suspended)
        case .delist: (next.status, next.mark) = (.resolved, .delisted)
        case .restore: (next.status, next.mark) = (appealing ? .queued : .resolved, .visible)
        case .openAppeal: (next.status, next.appeal) = (.queued, .pending)
        case .reviewAppeal:
            guard appeal == .pending else { return nil }
            (next.status, next.appeal) = (.queued, .underReview)
        case .upholdAppeal:
            guard appealing else { return nil }
            (next.status, next.appeal) = (.resolved, .upheld)
        case .rejectAppeal:
            guard appealing else { return nil }
            // The decision was wrong, so its mark goes too.
            next = CaseState(status: .resolved, mark: .visible, appeal: .rejected)
        case .unknown: return nil
        }
        return next
    }
}

enum CaseAction: String, ModerationWord {
    case reopen
    case suspend = "suspend-visibility"
    case delist
    case restore = "restore-visibility"
    case openAppeal = "open-appeal"
    case reviewAppeal = "start-appeal-review"
    case upholdAppeal = "resolve-appeal-upheld"
    case rejectAppeal = "resolve-appeal-rejected"
    case unknown

    var words: String {
        switch self {
        case .reopen: "moderation.reopen"
        case .suspend: "moderation.suspend"
        case .delist: "moderation.delist"
        case .restore: "moderation.restore"
        case .openAppeal: "moderation.openAppeal"
        case .reviewAppeal: "moderation.reviewAppeal"
        case .upholdAppeal: "moderation.upholdAppeal"
        case .rejectAppeal: "moderation.rejectAppeal"
        case .unknown: "moderation.unknown"
        }
    }
}

/// What was reported and where the case stands. The words in it are other people's: never keep or log them.
struct ModerationCase: Decodable, Hashable, Unprinted {
    enum Kind: String, ModerationWord {
        case post = "aid-post", resource = "directory-resource", conversation, other, unknown

        var words: String {
            switch self {
            case .post: "moderation.typePost"
            case .resource: "moderation.typeResource"
            case .conversation: "moderation.typeConversation"
            case .other: "moderation.typeOther"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Priority: String, ModerationWord {
        case urgent, high, normal, low, unknown

        var words: String {
            switch self {
            case .urgent: "moderation.urgent"
            case .high: "moderation.high"
            case .normal: "moderation.normal"
            case .low: "moderation.low"
            case .unknown: "moderation.unknown"
            }
        }
    }

    enum Origin: String, ModerationWord {
        case visitor = "visitor-created", sourced = "sourced-public", synthetic, unknown

        var words: String {
            switch self {
            case .visitor: "moderation.originVisitor"
            case .sourced: "moderation.originSourced"
            case .synthetic: "moderation.originSynthetic"
            case .unknown: "moderation.unknown"
            }
        }
    }

    let uri: String
    let kind: Kind
    /// Empty for a mark that outlived the details of its case.
    let reasons: [String]
    /// A report came in after the case was closed.
    let newEvidence: Bool
    let state: CaseState
    let priority: Priority
    /// The safe preview's name for it, if there is one.
    let label: String?
    let origin: Origin
    let reports: Int
    let requestedAt, updatedAt: String

    private enum CodingKeys: String, CodingKey {
        case subjectUri, subjectType, latestReason, reasonCodes, needsTriage, priority, safePreview, recordOrigin,
             reportCount, requestedAt, updatedAt
    }
    private enum PreviewKeys: String, CodingKey { case label }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        uri = try values.decode(String.self, forKey: .subjectUri)
        kind = try values.decode(Kind.self, forKey: .subjectType)
        newEvidence = try values.decodeIfPresent(Bool.self, forKey: .needsTriage) ?? false
        let codes = try values.decodeIfPresent([String].self, forKey: .reasonCodes) ?? []
        let latest = try values.decode(String.self, forKey: .latestReason)
        reasons = (newEvidence || codes.isEmpty ? [latest] : codes).filter { !$0.isEmpty }
        state = try CaseState(from: decoder)
        priority = try values.decodeIfPresent(Priority.self, forKey: .priority) ?? .normal
        let preview = try? values.nestedContainer(keyedBy: PreviewKeys.self, forKey: .safePreview)
        let name = (try? preview?.decode(String.self, forKey: .label))?.trimmingCharacters(in: .whitespacesAndNewlines)
        label = name?.isEmpty == false ? name : nil
        origin = try values.decodeIfPresent(Origin.self, forKey: .recordOrigin) ?? .unknown
        reports = try values.decode(Int.self, forKey: .reportCount)
        requestedAt = try values.decode(String.self, forKey: .requestedAt)
        updatedAt = try values.decode(String.self, forKey: .updatedAt)
    }

    /// The web console's actions in this state, without those that the server would refuse.
    var offered: [CaseAction] {
        CaseAction.allCases.filter { action in
            guard state.after(action, newEvidence: newEvidence) != nil else { return false }
            return switch action {
            case .suspend: state.mark != .suspended
            case .delist: state.mark != .delisted
            case .restore: state.mark != .visible
            case .openAppeal: state.appeal == .none
            case .upholdAppeal, .rejectAppeal: state.appeal == .underReview
            default: true
            }
        }
    }

    /// The catalog key that says what people will notice. A mark hides posts, listings and volunteer profiles.
    /// On anything else, such as an account or a conversation, it hides nothing.
    func effect(of action: CaseAction) -> String {
        let hides = ["aid.post", "directory.resource", "volunteer.profile"].contains {
            uri.hasPrefix("at://") && uri.contains("/app.patchwork.\($0)/")
        }
        return switch action {
        case .reopen: "moderation.reopenEffect"
        case .suspend: hides ? "moderation.suspendEffect" : "moderation.markOnlyEffect"
        case .delist: hides ? "moderation.delistEffect" : "moderation.markOnlyEffect"
        case .restore: "moderation.restoreEffect"
        case .openAppeal: "moderation.openAppealEffect"
        case .reviewAppeal: "moderation.reviewAppealEffect"
        case .upholdAppeal: "moderation.upholdAppealEffect"
        case .rejectAppeal: "moderation.rejectAppealEffect"
        case .unknown: "moderation.unknown"
        }
    }
}

struct AuditEntry: Decodable, Identifiable, RecordedDecision, Unprinted {
    let id: String
    let action: CaseAction
    let actor, reason, at, key: String
    let before, after: CaseState

    enum CodingKeys: String, CodingKey {
        case id = "actionId", action, actor = "actorDid", reason, at = "occurredAt", key = "idempotencyKey",
             before = "previousState", after = "nextState"
    }
}

/// One confirmed decision. It never changes, so sending it again after a lost answer is the same request.
struct Decision: Encodable, Unprinted {
    let uri: String
    let action: CaseAction
    let reason: String
    /// When the case last changed, as this person saw it. The server refuses the decision if that is no longer so.
    let seen: String
    let at = ServerTime.now()
    let key = UUID().uuidString.lowercased()

    private enum CodingKeys: String, CodingKey {
        case uri = "subjectUri", action, reason, at = "occurredAt", seen = "expectedUpdatedAt"
    }

    func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(uri, forKey: .uri)
        try values.encode(action.rawValue, forKey: .action)
        try values.encode(reason, forKey: .reason)
        try values.encode(at, forKey: .at)
        try values.encode(seen, forKey: .seen)
    }
}

enum PauseReason: String, ModerationWord {
    case privacy, authorization, abuse, integrity, backlog = "moderation-backlog", monitoring, backup, unknown

    var words: String {
        switch self {
        case .privacy: "moderation.pausePrivacy"
        case .authorization: "moderation.pauseAuthorization"
        case .abuse: "moderation.pauseAbuse"
        case .integrity: "moderation.pauseIntegrity"
        case .backlog: "moderation.pauseBacklog"
        case .monitoring: "moderation.pauseMonitoring"
        case .backup: "moderation.pauseBackup"
        case .unknown: "moderation.unknown"
        }
    }
}

/// Whether Patchwork is read-only, as the server says.
struct Maintenance: Decodable, Equatable {
    let active: Bool
    /// Set by the people who run the servers. It ends only there.
    let environmentOverride: Bool
    let reasonCodes: [PauseReason]
    let publicMessage, updatedAt: String
}

/// The moderators' queue, their decisions, and the pause. The server checks the role for each request.
struct ModerationAPI {
    /// Someone changed the case after the moderator saw it. Nothing was applied.
    static let caseChanged = "MODERATION_CASE_CHANGED"
    static let caseMissing = "QUEUE_ITEM_NOT_FOUND"
    static let signInTooOld = "MAINTENANCE_STEP_UP_REQUIRED"
    static let override = "MAINTENANCE_ENVIRONMENT_OVERRIDE_ACTIVE"
    /// Counted as the server counts it, in UTF-16 units.
    static let messageLimit = 300

    let api: MemberAPI

    private struct Results<Item: Decodable>: Decodable { let results: [Item] }
    private struct One: Decodable { let item: ModerationCase }
    private struct Service: Decodable { let maintenance: Maintenance }

    func queue() async throws -> [ModerationCase] {
        // It has no pages, so it may need the time of a file.
        let data = try await api.download("/moderation/queue")
        guard let answer = try? Readback.decode(Results<ModerationCase>.self, from: data) else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        return answer.results
    }

    /// Nil when the server no longer has it.
    func item(_ uri: String) async throws -> ModerationCase? {
        do {
            let answer: One = try await ask("/moderation/state", uri)
            return answer.item
        } catch let failure as RequestFailure where failure.code == Self.caseMissing { return nil }
    }

    /// Newest first.
    func audit(_ uri: String) async throws -> [AuditEntry] {
        let answer: Results<AuditEntry> = try await ask("/moderation/audit", uri)
        return answer.results.reversed()
    }

    func decide(_ decision: Decision) async throws -> ModerationCase {
        let answer: One = try await api.send("POST", "/moderation/policy/apply", body: decision, idempotencyKey: decision.key)
        return answer.item
    }

    func maintenance() async throws -> Maintenance {
        let answer: Service = try await api.get("/maintenance")
        return answer.maintenance
    }

    func pause(_ reasons: Set<PauseReason>, message: String) async throws {
        struct Body: Encodable { let reasonCodes: [String]; let publicMessage: String }
        let body = Body(reasonCodes: PauseReason.choices.filter(reasons.contains).map(\.rawValue), publicMessage: message)
        let _: NoAnswer = try await api.send("POST", "/maintenance/declare", body: body, idempotencyKey: UUID().uuidString)
    }

    func resume() async throws {
        let _: NoAnswer = try await api.send("POST", "/maintenance/resume", body: [String: String](),
                                             idempotencyKey: UUID().uuidString)
    }

    /// The server repeats its first answer to a key, so each look needs a new one.
    private func ask<Answer: Decodable>(_ path: String, _ uri: String) async throws -> Answer {
        try await api.send("POST", path, body: ["subjectUri": uri], idempotencyKey: UUID().uuidString)
    }
}
