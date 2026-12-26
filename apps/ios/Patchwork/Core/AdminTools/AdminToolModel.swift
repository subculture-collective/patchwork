import Foundation
import Observation

/// What became of the last request. After a lost answer, what the list tells about it.
enum AdminNotice: Equatable {
    case done, refused, noPasscode, notUnlocked
    /// The donations were suspended before, with another reason.
    case alreadySuspended
    /// The organization is not as it was when the person chose it.
    case changed
    /// The answer was lost, and the list has not been read since.
    case unanswered
    /// A new address may exist. It is lost in any case.
    case maybeMade
    /// The list shows no change so far.
    case notYet
    /// The list changed, and nothing says whether this request did it.
    case unsure
}

/// What was typed or chosen.
struct AdminForm: Equatable, Unprinted {
    static let hours = [1, 24, 168, 720]
    /// Counted as the server counts it, in UTF-16 units.
    static let longestReason = 2000

    var hours = 24
    var recipient = ""
    var page = ""
    /// The organization that a decision about donations is for.
    var target: DonationRecipient?
    var reason = ""

    var recipientValid: Bool { 3...200 ~= ListingField.trimmed(recipient).utf16.count }

    var pageValid: Bool {
        let page = ListingField.trimmed(page)
        return !page.isEmpty && CorrectionText(source: page).sourceValid
    }

    var reasonValid: Bool { 1...Self.longestReason ~= ListingField.trimmed(reason).utf16.count }

    /// Suspending or restoring, whichever is possible for `target` as the server described it last.
    var decision: AdminAct? { target?.decision(ListingField.trimmed(reason)) }

    /// The link to make for `listing`.
    func link(for listing: String) -> AdminAct {
        .createLink(listing: listing, recipient: ListingField.trimmed(recipient), page: ListingField.trimmed(page))
    }
}

/// One list of an administrator, and the changes to it. Everything stays in memory, for the member who is signed in
/// and only while the list is on the screen. After every change the list is read again, because only that is certain.
@MainActor @Observable
final class AdminToolModel<Item: AdminItem>: CustomReflectable {
    /// Nil until it was read, and when the server has no such list.
    private(set) var items: [Item]?
    private(set) var loading = false
    private(set) var sending = false
    /// The server says that this person may not be here.
    private(set) var denied = false
    /// Why the list could not be read. `items` is then from the last reading.
    private(set) var failure: RequestFailure?
    private(set) var form = AdminForm()
    /// The request to confirm.
    private(set) var asking: AdminAct?
    /// A request whose answer was lost. Until the list was read again, nothing else can be asked for.
    private(set) var lost: AdminAct?
    /// The new address, while its entry works.
    private(set) var secret: OneTimeAddress?
    private(set) var notice: AdminNotice?
    /// What `notice` is about.
    private(set) var act: AdminAct?
    /// Why the server refused.
    private(set) var refusal: RequestFailure?
    /// Entries that appeared since a request whose answer was lost. They stay marked until the next request.
    private(set) var fresh: Set<String> = []

    let member: Member
    let gate: UnlockGate
    private let api: AdminToolsAPI
    private let list: (AdminToolsAPI) async throws -> [Item]
    /// An answer counts only for the screen that asked for it.
    private var ticket = 0

    init(member: Member, web: URL, gate: UnlockGate, list: @escaping (AdminToolsAPI) async throws -> [Item]) {
        self.member = member
        self.gate = gate
        self.list = list
        api = AdminToolsAPI(api: member.api, web: web)
    }

    /// A dump of this object shows nothing of what it holds.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// Whether `items` is what the server said last, so that the next step does not start from a guess.
    var ready: Bool { !denied && !loading && !sending && failure == nil && items != nil && lost == nil }

    // What was typed stays as it is while it is asked about, sent, or without an answer.
    var writable: Bool { !denied && !sending && asking == nil && lost == nil }

    /// The screen opened, or came back.
    func start() async {
        if items == nil, !loading, !sending, !denied { await load() }
    }

    func refresh() async {
        guard !denied, !loading, !sending, asking == nil else { return }
        if lost == nil { (notice, refusal) = (nil, nil) }
        await load()
    }

    func edit(_ change: (inout AdminForm) -> Void) {
        if writable { change(&form) }
    }

    /// Opens the decision about `recipient`, and reads again how many gifts it is about.
    func choose(_ recipient: DonationRecipient) async {
        guard ready, asking == nil, recipient.decision("") != nil else { return }
        (form, notice, refusal) = (AdminForm(target: recipient), nil, nil)
        await load()
    }

    /// Closes the decision without deciding.
    func putBack() { edit { $0 = AdminForm() } }

    func ask(_ act: AdminAct) {
        guard ready, asking == nil else { return }
        (asking, notice, refusal) = (act, nil, nil)
    }

    /// Closes the question. A request that has left cannot be taken back this way.
    func cancel() {
        guard !sending else { return }
        gate.cancel()
        asking = nil
    }

    /// Sends what the person has just confirmed. `reason` is what the phone's prompt says.
    func confirm(unlock reason: String) async {
        guard let asking, ready else { return }
        let unlocked = await gate.pass(reason: reason)
        guard unlocked == .passed else {
            if unlocked != .cancelled {
                (self.asking, act, notice) = (nil, asking, unlocked == .noPasscode ? .noPasscode : .notUnlocked)
            }
            return
        }
        await send(asking)
    }

    /// The server says this person may not be here, so nothing it showed them stays.
    func deny() {
        leave()
        denied = true
    }

    /// The screen closed. What it showed, the new address and what was typed go. Answers still on their way do nothing.
    func leave() {
        gate.cancel()
        ticket += 1
        (items, loading, sending, denied, failure) = (nil, false, false, false, nil)
        (form, asking, lost, secret) = (AdminForm(), nil, nil, nil)
        (notice, act, refusal, fresh) = (nil, nil, nil, [])
    }

    private func send(_ act: AdminAct) async {
        ticket += 1
        let own = ticket
        sending = true
        let answer: Result<AdminAnswer, RequestFailure>
        do { answer = .success(try await api.perform(act)) } catch {
            answer = .failure(error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED"))
        }
        guard own == ticket else { return }
        if case .failure(let failure) = answer, failure.deniesRole { return deny() }
        (sending, asking, self.act, refusal, fresh) = (false, nil, act, nil, [])
        switch answer {
        case .success(let answer):
            (notice, form) = (answer == .alreadySuspended ? .alreadySuspended : .done, AdminForm())
            if case .made(let address) = answer { secret = address }
            // The entry of the address was taken back, so the address goes even when the list cannot be read.
            if act.revokes(secret?.id) { secret = nil }
        case .failure(let failure) where failure.unclear && !AdminToolsAPI.off.contains(failure.code):
            (notice, lost) = (.unanswered, act)
            // An earlier address may be for somebody else, and must not be taken for the one that is lost.
            if act.creates { secret = nil }
        case .failure(let failure):
            (notice, refusal) = (.refused, failure)
        }
        await load()
    }

    private func load() async {
        ticket += 1
        let own = ticket
        (loading, failure) = (true, nil)
        do {
            let found = try await list(api)
            guard own == ticket else { return }
            loading = false
            show(found)
        } catch {
            guard own == ticket else { return }
            loading = false
            // Without one the screen closed.
            guard let failure = error as? RequestFailure else { return }
            if failure.deniesRole { return deny() }
            self.failure = failure
            if AdminToolsAPI.off.contains(failure.code) { items = nil }
        }
    }

    private func show(_ found: [Item]) {
        let before = items ?? found
        items = found
        // An address that no longer works is not worth keeping.
        if let secret, found.contains(where: { $0.id == secret.id && !$0.open }) { self.secret = nil }
        if let lost {
            (self.lost, notice) = (nil, outcome(of: lost, in: found))
            if lost.creates { fresh = Set(found.map(\.id)).subtracting(before.map(\.id)) }
        }
        guard let target = form.target else { return }
        if let now = found.first(where: { $0.id == target.id }) as? DonationRecipient, now.status == target.status {
            form.target = now
        } else {
            // What was written for one decision must not be sent with the opposite one.
            form = AdminForm()
            if notice == nil { notice = .changed }
        }
    }

    /// What became of `act`, whose answer was lost, as far as the list tells.
    private func outcome(of act: AdminAct, in found: [Item]) -> AdminNotice {
        func now(_ id: String) -> Item? { found.first { $0.id == id } }
        switch act {
        case .createInvitation, .createLink:
            return .maybeMade
        case .revokeInvitation(let invitation):
            guard let now = now(invitation.id) as? InvitationLink else { return .unsure }
            return now.open ? .notYet : now.status == .revoked ? .done : .unsure
        case .revokeLink(let link):
            guard let now = now(link.id) as? ProviderLink else { return .unsure }
            return now.open ? .notYet : now.status == .revoked ? .done : .unsure
        case .suspend(let recipient, let reason):
            guard let now = now(recipient.id) as? DonationRecipient else { return .unsure }
            if now.status == .suspended { return now.reason == reason ? .done : .alreadySuspended }
            return now.updatedAt == recipient.updatedAt ? .notYet : .unsure
        case .restore(let recipient, _):
            // No route says who restored them, so a change alone proves nothing.
            guard let now = now(recipient.id) as? DonationRecipient else { return .unsure }
            return now.updatedAt == recipient.updatedAt ? .notYet : .unsure
        }
    }
}
