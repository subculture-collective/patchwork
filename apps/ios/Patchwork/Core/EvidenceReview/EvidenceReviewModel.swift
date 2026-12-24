import Foundation
import Observation

/// What a reviewer is told about their decision.
enum EvidenceNotice: Equatable {
    case decision(DecisionNotice)
    /// The server set the address aside and did not approve it.
    case held
    /// An answer about a file was lost, and its state does not tell what happened.
    case unsure
    case needsAnother

    /// The catalog key that says it.
    var words: String {
        switch self {
        case .decision(let notice): notice.words
        case .held: "evidence.held"
        case .unsure: "evidence.unsure"
        case .needsAnother: "evidence.independent"
        }
    }
}

/// The lists of what waits for a reviewer. Everything here stays in memory, for the person who is signed in
/// and only while the screen is open.
@MainActor @Observable
final class EvidenceReviewModel: CustomReflectable {
    private(set) var queue: EvidenceQueue?
    private(set) var loading = false
    private(set) var failure: RequestFailure?
    /// The server says that this person may not be here.
    private(set) var denied = false
    /// The case above the lists. Nothing opens another by itself.
    var page: EvidenceRef?

    let api: EvidenceReviewAPI
    let gate: UnlockGate
    /// The reviewer.
    let me: String
    private let removed: () -> Void

    init(api: EvidenceReviewAPI, gate: UnlockGate, me: String, removed: @escaping () -> Void) {
        self.api = api
        self.gate = gate
        self.me = me
        self.removed = removed
    }

    /// A dump of this object shows nothing of anyone's case.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    func load() async {
        guard !loading, !denied else { return }
        (loading, failure) = (true, nil)
        defer { loading = false }
        do {
            let answer = try await api.queue()
            if !denied, api.signedIn { queue = answer }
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
        removed()
    }
}

/// One open case. Only the server's answer changes what it shows.
@MainActor @Observable
final class EvidenceCaseModel: CustomReflectable {
    enum Work { case reading, opening, unlocking, sending }

    /// The choice to confirm.
    struct Ask: Unprinted {
        let choice: EvidenceChoice
        /// Nil for a decision about the case itself.
        let file: ReviewEvidence?
    }

    static let reasonLimit = VerificationModel.textLimit

    let ref: EvidenceRef
    /// Nil until it was read, and once it no longer waits for a decision.
    private(set) var item: EvidenceCase?
    private(set) var gone = false
    private(set) var work: Work?
    /// Why the case could not be read. What is shown is then the last reading.
    private(set) var failure: RequestFailure?
    private(set) var reason = ""
    private(set) var asking: Ask?
    /// A decision that may have been recorded. Until that is known, no other can be made.
    private(set) var unanswered: EvidenceDecision?
    private(set) var notice: EvidenceNotice?
    /// Why the server refused.
    private(set) var refusal: RequestFailure?
    /// The open file, in memory only.
    var shown: PrivateFiles.Shown?
    private(set) var fileNotice: PrivateFiles.Notice?

    private let me: String
    private let api: EvidenceReviewAPI
    private let gate: UnlockGate
    private let denied: () -> Void
    /// Goes up when the file is closed, so that one that is still on its way is not opened.
    @ObservationIgnored private var opening = 0

    init(_ ref: EvidenceRef, me: String, api: EvidenceReviewAPI, gate: UnlockGate, denied: @escaping () -> Void) {
        self.ref = ref
        self.me = me
        self.api = api
        self.gate = gate
        self.denied = denied
    }

    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// The reviewer's own case is left to another reviewer. The server does not check this.
    var own: Bool { item?.applicant == me }

    /// Whether what is shown is what the server said last, so a decision about it can start.
    var ready: Bool { item != nil && !own && work == nil && failure == nil && unanswered == nil }

    var written: String { reason.trimmingCharacters(in: .whitespacesAndNewlines) }

    var fits: Bool { written.utf16.count <= Self.reasonLimit }

    var canDecide: Bool { ready && !written.isEmpty && fits }

    var canSendAgain: Bool { unanswered?.repeatable == true && work == nil }

    /// The catalog key that says what is known about an unanswered decision.
    var waiting: String? {
        unanswered.map { $0.repeatable ? "moderation.unanswered" : "moderation.unansweredLook" }
    }

    func edit(_ reason: String) {
        if work != .sending, unanswered == nil { self.reason = reason }
    }

    /// Reads the case, and settles a decision about a file whose answer was lost.
    func read() async {
        guard work == nil, await load(), let sent = unanswered, let file = sent.file else { return }
        unanswered = nil
        notice = state(of: file.id) == file.was ? .decision(.notRecorded) : .unsure
    }

    /// Reads the case once more, and asks only if it is still what the reviewer saw.
    func ask(_ choice: EvidenceChoice, file: ReviewEvidence? = nil) async {
        let offered = file.map { $0.attachment?.offered ?? [] } ?? item?.offered ?? []
        guard canDecide, offered.contains(choice) else { return }
        (notice, refusal, fileNotice) = (nil, nil, nil)
        let seen = item
        guard await load() else { return }
        guard item == seen else {
            notice = .decision(.changed)
            return
        }
        asking = Ask(choice: choice, file: file)
    }

    /// Closes the question. A decision that has left cannot be taken back this way.
    func cancel() {
        guard work != .sending else { return }
        gate.cancel()
        asking = nil
    }

    /// Sends the decision that the person has just confirmed. `prompt` is what the phone's unlock says.
    func confirm(unlock prompt: String) async {
        guard canDecide, let asking, let item,
              let decision = EvidenceDecision(asking.choice, about: item, file: asking.file, reason: written)
        else { return }
        await send(decision, prompt)
    }

    /// Sends the same decision again, because its answer was lost.
    func sendAgain(unlock prompt: String) async {
        guard canSendAgain, let unanswered else { return }
        await send(unanswered, prompt)
    }

    /// Opens a file that passed its check, through a new short-lived address.
    func open(_ evidence: ReviewEvidence) async {
        guard work == nil, let file = evidence.attachment, file.status == .clean else { return }
        (work, fileNotice) = (.opening, nil)
        opening += 1
        let own = opening
        do {
            let content = try await AttachmentsAPI(api: api.api).read(file.id)
            work = nil
            guard own == opening, api.signedIn else { return }
            if FileKind(content: content) == nil {
                fileNotice = .cannotShow
            } else {
                shown = PrivateFiles.Shown(id: file.id, name: evidence.label, content: content)
            }
        } catch {
            work = nil
            guard own == opening else { return }
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            fileNotice = .failed(failure.code)
            // The file may not be what it was.
            _ = await load()
        }
    }

    /// Lets go of the file.
    func close() {
        opening += 1
        shown = nil
    }

    private func send(_ decision: EvidenceDecision, _ prompt: String) async {
        work = .unlocking
        let unlocked = await gate.pass(reason: prompt)
        guard unlocked == .passed else {
            (work, asking) = (nil, nil)
            if unlocked != .cancelled {
                notice = .decision(unlocked == .noPasscode ? .noPasscode : .notUnlocked)
            }
            return
        }
        let again = unanswered != nil
        (work, notice, refusal, fileNotice) = (.sending, nil, nil, nil)
        do {
            let state = try await api.decide(decision)
            (work, asking, unanswered, reason) = (nil, nil, nil, "")
            notice = state == decision.leads ? .decision(.recorded) : .held
            _ = await load()
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            (work, asking) = (nil, nil)
            if failure.code == EvidenceReviewAPI.needsAnother {
                (unanswered, notice) = (nil, .needsAnother)
            } else if failure.deniesRole {
                denied()
            } else if EvidenceReviewAPI.outdated.contains(failure.code) {
                // A recorded decision is answered again as it was, so this one never was.
                (unanswered, notice) = (nil, .decision(.changed))
                _ = await load()
            } else if failure.unclear || again {
                unanswered = decision
            } else {
                (notice, refusal) = (.decision(.refused), failure)
            }
        }
    }

    private func state(of file: String) -> ReviewFile.Status? {
        guard case .application(_, let evidence)? = item else { return nil }
        return evidence.compactMap(\.attachment).first { $0.id == file }?.status
    }

    /// True when the server answered. `item` is then what it says now.
    private func load() async -> Bool {
        (work, failure) = (.reading, nil)
        defer { work = nil }
        do {
            let found = try await api.read(ref)
            guard api.signedIn else { return false }
            (item, gone) = (found, found == nil)
            return true
        } catch let failure as RequestFailure {
            if failure.deniesRole { denied() } else { self.failure = failure }
        } catch {
            // The screen closed.
        }
        return false
    }
}
