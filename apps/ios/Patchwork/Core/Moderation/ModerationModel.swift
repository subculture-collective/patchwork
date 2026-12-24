import Foundation
import Observation

/// The web console's four filters. Nil means all.
struct CaseFilters: Equatable {
    var status: CaseState.Status?
    var priority: ModerationCase.Priority?
    var appeal: CaseState.Appeal?
    var kind: ModerationCase.Kind?

    func match(_ item: ModerationCase) -> Bool {
        // New evidence on a closed case waits for someone too.
        (status == nil || item.state.status == status || (status == .queued && item.newEvidence))
            && (priority == nil || item.priority == priority) && (appeal == nil || item.state.appeal == appeal)
            && (kind == nil || item.kind == kind)
    }
}

/// What the queue leads to.
enum ModerationPage: Hashable { case item(ModerationCase), pause }

/// The moderators' queue. Everything here stays in memory, for the person who is signed in and only while the
/// screen is open.
@MainActor @Observable
final class ModerationModel: CustomReflectable {
    static let step = 50

    private(set) var queue: [ModerationCase]?
    private(set) var loading = false
    private(set) var failure: RequestFailure?
    /// The server says that this person may not be here.
    private(set) var denied = false
    var filters = CaseFilters() { didSet { shown = Self.step } }
    private(set) var shown = ModerationModel.step
    /// The screen above the queue.
    var page: ModerationPage?

    let api: ModerationAPI
    /// One unlock counts for every screen that this one leads to.
    let gate: UnlockGate

    init(api: ModerationAPI, gate: UnlockGate) {
        self.api = api
        self.gate = gate
    }

    /// A dump of this object shows nothing of what was reported.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    var found: [ModerationCase] { (queue ?? []).filter(filters.match) }

    func showMore() { shown += Self.step }

    func load() async {
        guard !loading, !denied else { return }
        (loading, failure) = (true, nil)
        defer { loading = false }
        do {
            let answer = try await api.queue()
            if !denied { queue = answer }
        } catch let failure as RequestFailure {
            if failure.deniesRole { deny() } else { self.failure = failure }
        } catch {
            // The screen closed.
        }
    }

    /// Nothing that this person was shown stays.
    func deny() {
        gate.cancel()
        (denied, queue, page, failure) = (true, nil, nil, nil)
    }
}

/// One open case. Only the server's answer changes what it shows.
@MainActor @Observable
final class CaseModel: CustomReflectable {
    enum Work { case reading, unlocking, sending }

    let uri: String
    /// Nil when the server no longer has it.
    private(set) var item: ModerationCase?
    /// Newest first. Nil until it was read.
    private(set) var audit: [AuditEntry]?
    private(set) var work: Work?
    /// Why the case could not be read. What is shown is then the last reading.
    private(set) var failure: RequestFailure?
    private(set) var reason = ""
    /// The action to confirm.
    private(set) var asking: CaseAction?
    /// A decision that may have been recorded. Until that is known, no other can be made.
    private(set) var unanswered: Decision?
    /// Whether sending `unanswered` again can help.
    private(set) var resend = false
    private(set) var notice: DecisionNotice?
    /// Why the server refused.
    private(set) var refusal: RequestFailure?
    /// What someone else decided meanwhile.
    private(set) var other: AuditEntry?

    private let api: ModerationAPI
    private let gate: UnlockGate
    private let denied: () -> Void

    init(_ item: ModerationCase, api: ModerationAPI, gate: UnlockGate, denied: @escaping () -> Void) {
        uri = item.uri
        self.item = item
        self.api = api
        self.gate = gate
        self.denied = denied
    }

    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// Whether what is shown is what the server said last, so a decision about it can start.
    var ready: Bool { item != nil && audit != nil && work == nil && failure == nil && unanswered == nil }

    /// Whether the unanswered decision can go out again now.
    var canSendAgain: Bool { unanswered != nil && resend && work == nil }

    var written: String { reason.trimmingCharacters(in: .whitespacesAndNewlines) }

    var canDecide: Bool { ready && !written.isEmpty }

    /// The catalog key that says what is known about an unanswered decision.
    var waiting: String? {
        unanswered == nil ? nil : resend ? "moderation.unanswered" : "moderation.unansweredLook"
    }

    func edit(_ reason: String) {
        if work != .sending, unanswered == nil { self.reason = reason }
    }

    /// Reads the case and its audit trail, and settles a decision whose answer was lost.
    func read() async {
        guard work == nil else { return }
        let known = Set((audit ?? []).map(\.id))
        guard await load(), let decision = unanswered else { return }
        if item == nil, audit?.contains(where: { $0.key == decision.key }) != true {
            // Nothing is left that could say what became of it.
            (unanswered, notice) = (nil, nil)
        } else if !settle(decision, known, changed: item?.updatedAt != decision.seen), !resend {
            (unanswered, notice) = (nil, .notRecorded)
        }
    }

    func ask(_ action: CaseAction) {
        guard canDecide, item?.offered.contains(action) == true else { return }
        (asking, notice, refusal, other) = (action, nil, nil, nil)
    }

    /// Closes the question. A decision that has left cannot be taken back this way.
    func cancel() {
        guard work != .sending else { return }
        gate.cancel()
        asking = nil
    }

    /// Sends the decision that the person has just confirmed. `reason` is what the phone's prompt says.
    func confirm(unlock reason: String) async {
        guard canDecide, let action = asking, let item else { return }
        await send(Decision(uri: uri, action: action, reason: written, seen: item.updatedAt), reason)
    }

    /// Sends the same decision again, because its answer was lost.
    func sendAgain(unlock reason: String) async {
        guard canSendAgain, let unanswered else { return }
        await send(unanswered, reason)
    }

    private func send(_ decision: Decision, _ prompt: String) async {
        work = .unlocking
        let unlocked = await gate.pass(reason: prompt)
        guard unlocked == .passed else {
            (work, asking) = (nil, nil)
            if unlocked != .cancelled { notice = unlocked == .noPasscode ? .noPasscode : .notUnlocked }
            return
        }
        let again = unanswered != nil, known = Set((audit ?? []).map(\.id))
        (work, notice, refusal, other) = (.sending, nil, nil, nil)
        do {
            let decided = try await api.decide(decision)
            (work, asking, unanswered) = (nil, nil, nil)
            (item, reason, notice) = (decided, "", .recorded)
            _ = await load()
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            (work, asking) = (nil, nil)
            if failure.deniesRole {
                denied()
            } else if failure.code == ModerationAPI.caseChanged {
                // This refusal says nothing about an earlier try. The reading does.
                if !again { notice = .changed }
                if await load() { _ = settle(decision, known, changed: true) }
            } else if failure.unclear || again {
                // The server repeats a stored failure for the same key, so that cannot be sent again.
                (unanswered, resend) = (decision, failure.status != 500)
            } else {
                (notice, refusal) = (.refused, failure)
                if failure.code == ModerationAPI.caseMissing { _ = await load() }
            }
        }
    }

    /// True once the new reading says what became of `decision`.
    private func settle(_ decision: Decision, _ known: Set<String>, changed: Bool) -> Bool {
        guard let result = DecisionNotice.settled(key: decision.key, trail: audit ?? [], known: known, changed: changed)
        else { return false }
        (unanswered, notice, other) = (nil, result.notice, result.other)
        if result.notice == .recorded { reason = "" }
        // The case is gone, so there is no new report to look at.
        if item == nil, result.notice == .newReport { notice = .changed }
        return true
    }

    /// True when the server answered. `item` and `audit` are then what it says now.
    private func load() async -> Bool {
        (work, failure) = (.reading, nil)
        defer { work = nil }
        do {
            let found = try await api.item(uri)
            let trail = try await found == nil ? [] : api.audit(uri)
            (item, audit) = (found, trail)
            return true
        } catch let failure as RequestFailure {
            if failure.deniesRole { denied() } else { self.failure = failure }
        } catch {
            // The screen closed.
        }
        return false
    }
}
