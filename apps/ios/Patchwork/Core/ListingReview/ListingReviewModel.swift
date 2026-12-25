import Foundation
import Observation

/// A list that keeps its rows while it loads, so the reader keeps their place in it.
@MainActor @Observable
final class ReviewList<Item: Hashable>: CustomReflectable {
    typealias Fetch = (_ page: Int, _ after: String?) async throws -> ReviewPage<Item>

    /// Nil until it was read.
    private(set) var items: [Item]?
    private(set) var page = 1
    private(set) var hasNext = false
    private(set) var cursor: String?
    private(set) var loading = false
    /// Why it could not be read. The rows are then from the last reading.
    private(set) var failure: RequestFailure?

    /// The server says that this person may not be here.
    @ObservationIgnored var denied: () -> Void = {}
    private let fetch: Fetch
    /// Only the answer to the last request counts.
    private var ticket = 0

    init(_ fetch: @escaping Fetch) { self.fetch = fetch }

    /// A dump of this object shows nothing of what is in the list.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// Reads `page` or, without one, everything that was read before.
    func load(page: Int? = nil) async {
        let wanted = page ?? self.page, depth = items?.count ?? 0
        await read { [fetch] in
            var found = try await fetch(wanted, nil)
            // The decisions made on the last page can have emptied it.
            if found.items.isEmpty, wanted > 1 { found = try await fetch(wanted - 1, nil) }
            while found.cursor != nil, found.items.count < depth { found = try await Self.longer(found, fetch) }
            return found
        }
    }

    /// Adds what follows the last row.
    func more() async {
        guard let items, let cursor, !loading else { return }
        let sofar = ReviewPage(items: items, page: page, hasNext: hasNext, cursor: cursor)
        await read { [fetch] in try await Self.longer(sofar, fetch) }
    }

    func clear() {
        ticket += 1
        (items, page, hasNext, cursor, loading, failure) = (nil, 1, false, nil, false, nil)
    }

    private static func longer(_ sofar: ReviewPage<Item>, _ fetch: Fetch) async throws -> ReviewPage<Item> {
        let next = try await fetch(sofar.page, sofar.cursor)
        let new = next.items.filter { !sofar.items.contains($0) }
        // An answer without anything new would be asked for without end.
        return ReviewPage(items: sofar.items + new, page: sofar.page, cursor: new.isEmpty ? nil : next.cursor)
    }

    private func read(_ request: () async throws -> ReviewPage<Item>) async {
        ticket += 1
        let own = ticket
        (loading, failure) = (true, nil)
        do {
            let found = try await request()
            guard own == ticket else { return }
            (items, page, hasNext, cursor) = (found.items, found.page, found.hasNext, found.cursor)
        } catch {
            guard own == ticket else { return }
            if let failure = error as? RequestFailure {
                if failure.deniesRole { return denied() }
                self.failure = failure
            }
        }
        loading = false
    }
}

/// The four lists of the listing review. Everything stays in memory, for the person who is signed in and only
/// while the screen is open.
@MainActor @Observable
final class ListingReviewModel: CustomReflectable {
    enum Part: Hashable { case corrections, claims, services, sources }

    /// The list above the start screen.
    var part: Part?
    /// Which services the list shows: those with a fact that nobody has decided, or the others.
    var decided = false
    /// Which changes from public sources the list shows: those that wait, or the others.
    var resolved = false
    /// The server says that this person may not be here.
    private(set) var denied = false

    let corrections, claims: ReviewList<ReviewItem>
    private let waitingSources, resolvedSources: ReviewList<ReviewItem>
    private let undecidedServices, decidedServices: ReviewList<ServiceReview>

    let did: String
    let api: ListingReviewAPI
    /// One unlock counts for every screen that this one leads to.
    let gate: UnlockGate

    init(did: String, api: ListingReviewAPI, gate: UnlockGate) {
        self.did = did
        self.api = api
        self.gate = gate
        corrections = ReviewList { page, _ in try await api.corrections(page: page) }
        claims = ReviewList { _, _ in try await api.claims() }
        undecidedServices = ReviewList { _, after in try await api.services(decided: false, after: after) }
        decidedServices = ReviewList { _, after in try await api.services(decided: true, after: after) }
        func sources(resolved: Bool) -> ReviewList<ReviewItem> {
            ReviewList { page, _ in
                let found = try await api.sources(resolved: resolved, page: page)
                return ReviewPage(items: found.items.map(ReviewItem.source), page: found.page, hasNext: found.hasNext)
            }
        }
        (waitingSources, resolvedSources) = (sources(resolved: false), sources(resolved: true))
        for list in [corrections, claims, waitingSources, resolvedSources] {
            list.denied = { [weak self] in self?.deny() }
        }
        for list in [undecidedServices, decidedServices] { list.denied = { [weak self] in self?.deny() } }
    }

    var sources: ReviewList<ReviewItem> { resolved ? resolvedSources : waitingSources }

    var services: ReviewList<ServiceReview> { decided ? decidedServices : undecidedServices }

    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    /// Everything recorded about `service`.
    func facts(of service: ServiceReview) -> ReviewList<ReviewItem> {
        let list = ReviewList { [api] _, _ in
            ReviewPage(items: try await api.facts(of: service.id).map(ReviewItem.fact))
        }
        list.denied = { [weak self] in self?.deny() }
        return list
    }

    /// Nothing that this person was shown stays.
    func deny() {
        gate.cancel()
        (denied, part) = (true, nil)
        for list in [corrections, claims, waitingSources, resolvedSources] { list.clear() }
        for list in [undecidedServices, decidedServices] { list.clear() }
    }
}

/// One open correction, claim, fact or source change. Only the server's answer changes what it shows.
@MainActor @Observable
final class ReviewItemModel: CustomReflectable {
    enum Work { case reading, listing, unlocking, sending }

    /// Nil when it is no longer in its list.
    private(set) var item: ReviewItem?
    private(set) var work: Work?
    /// Why it could not be read. What is shown is then the last reading.
    private(set) var failure: RequestFailure?
    /// Why the listing could not be read.
    private(set) var listingFailure: RequestFailure?
    private(set) var choice: ReviewChoice?
    private(set) var reason = ""
    private(set) var change: ListingChange
    /// The decision to confirm, exactly as it will be sent.
    private(set) var asking: ListingDecision?
    /// A decision that may have been recorded. Until that is known, no other can be made.
    private(set) var unanswered: ListingDecision?
    /// Whether sending `unanswered` again can help.
    private(set) var resend = false
    private(set) var notice: DecisionNotice?
    /// Why the server refused.
    private(set) var refusal: RequestFailure?

    private let first: ReviewItem
    private let page: Int
    private let did: String
    private let api: ListingReviewAPI
    private let gate: UnlockGate
    private let now: () -> Date
    private let denied: () -> Void
    /// Whether `item` is what the server said last.
    private var fresh = false
    /// Whether the screen is there. A claim's evidence is kept only then.
    private var open = false

    /// `page` is the page of its list that the item was on.
    init(_ item: ReviewItem, page: Int = 1, did: String, api: ListingReviewAPI, gate: UnlockGate,
         now: @escaping () -> Date = { .now }, denied: @escaping () -> Void) {
        first = item
        self.item = item
        change = ListingChange(for: item)
        self.page = page
        self.did = did
        self.api = api
        self.gate = gate
        self.now = now
        self.denied = denied
    }

    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    var choices: [ReviewChoice] { item?.choices(for: did, at: now()) ?? [] }

    /// Whether what is shown is what the server said last, so a decision about it can start.
    var ready: Bool { item != nil && fresh && work == nil && failure == nil && unanswered == nil }

    var written: String { ListingField.trimmed(reason) }

    var reasonValid: Bool { CorrectionText(explanation: written).explanationValid }

    var canDecide: Bool {
        guard ready, let choice, choices.contains(choice) else { return false }
        // Applying what a source says takes no reason.
        guard reasonValid || choice == .applyContact else { return false }
        guard choice == .apply, case .correction(let item) = item else { return true }
        return change.complete(for: item)
    }

    /// Whether the unanswered decision can go out again now.
    var canSendAgain: Bool { unanswered != nil && resend && work == nil }

    /// The catalog key that says what is known about an unanswered decision.
    var waiting: String? {
        unanswered == nil ? nil : resend ? "moderation.unanswered" : "moderation.unansweredLook"
    }

    // What is written stays as it is while it is asked about, sent, or without an answer.
    var writable: Bool { (work == nil || work == .listing) && asking == nil && unanswered == nil }

    func choose(_ choice: ReviewChoice?) { if writable { self.choice = choice } }
    func edit(_ reason: String) { if writable { self.reason = reason } }
    func edit(field: ListingField) { if writable { change.field = field } }
    func edit(_ field: ListingField, _ value: String) { if writable { change.values[field] = value } }
    func edit(source: String) { if writable { change.source = source } }

    /// The screen opened, or came back from another one.
    func appear() async {
        open = true
        if !fresh { await read() }
    }

    /// The screen closed. Nothing private stays, and an open question goes.
    func disappear() {
        open = false
        cancel()
        if case .claim = item { (item, fresh) = (item?.withoutEvidence, false) }
    }

    /// Reads the item, and settles a decision whose answer was lost.
    func read() async {
        guard work == nil else { return }
        let chosen = choice != nil && fresh
        guard let changed = await load() else { return }
        if let unanswered {
            settle(unanswered)
        } else if changed, chosen {
            (notice, refusal) = (.changed, nil)
        }
    }

    /// The listing as it is published now. A correction is applied to exactly that version.
    func readListing() async {
        guard ready, case .correction(let item) = item else { return }
        (work, listingFailure, change.listing) = (.listing, nil, nil)
        defer { work = nil }
        do { change.listing = try await api.listing(item.report.resourceURI) } catch {
            listingFailure = error as? RequestFailure
        }
    }

    /// Reads the item once more, and opens the question only when it is still what the person decided about. The
    /// server refuses an outdated decision too, but it does not look at everything that is on the screen.
    func ask() async {
        guard canDecide, open else { return }
        (notice, refusal) = (nil, nil)
        guard let changed = await load(), open else { return }
        // A decision can also become impossible without a change, when evidence expires.
        guard !changed, canDecide, let choice, let item else {
            finish(.changed)
            return
        }
        asking = ListingDecision(item: item.withoutEvidence, choice: choice, reason: written, change: change)
    }

    /// Closes the question. A decision that has left cannot be taken back this way.
    func cancel() {
        guard work != .sending else { return }
        gate.cancel()
        asking = nil
    }

    /// Sends the decision that the person has just confirmed. `reason` is what the phone's prompt says.
    func confirm(unlock reason: String) async {
        guard let asking, work == nil else { return }
        await send(asking, reason)
    }

    /// Sends the same decision again, because its answer was lost. The server records it at most once.
    func sendAgain(unlock reason: String) async {
        guard canSendAgain, let unanswered else { return }
        await send(unanswered, reason)
    }

    private func send(_ decision: ListingDecision, _ prompt: String) async {
        work = .unlocking
        let unlocked = await gate.pass(reason: prompt)
        guard unlocked == .passed else {
            (work, asking) = (nil, nil)
            if unlocked != .cancelled { notice = unlocked == .noPasscode ? .noPasscode : .notUnlocked }
            return
        }
        let again = unanswered != nil
        (work, notice, refusal) = (.sending, nil, nil)
        do {
            try await api.decide(decision)
            (work, asking) = (nil, nil)
            finish(.recorded)
            _ = await load()
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            (work, asking) = (nil, nil)
            await refused(decision, failure, again)
        }
    }

    private func refused(_ decision: ListingDecision, _ failure: RequestFailure, _ again: Bool) async {
        let gone = ListingReviewAPI.missing.contains(failure.code)
        let changed = ListingReviewAPI.changed.contains(failure.code)
        if failure.deniesRole {
            denied()
        } else if failure.unclear || again && !ListingReviewAPI.untouched.contains(failure.code) {
            // A refusal of the second try says nothing about the first. The reading does. The server repeats a
            // stored failure of a claim's decision for the same key, so that cannot be sent again.
            (unanswered, resend) = (decision, true)
            if case .claim = decision.item, failure.status == 500 { resend = false }
            if gone || changed, await load() != nil { settle(decision) }
        } else if changed {
            finish(.changed)
            _ = await load()
        } else {
            let outdated = ListingReviewAPI.outdated[failure.code] != nil
            (unanswered, notice, refusal) = (nil, .refused, failure)
            if outdated { choice = nil }
            // What the decision was about has to be read again before the next one.
            if failure.code == ListingReviewAPI.listingChanged { change.listing = nil }
            if gone || outdated || failure.code == ListingReviewAPI.notAllowed { _ = await load() }
        }
    }

    /// Compares an unanswered decision with the new reading. It stays while it may still arrive.
    private func settle(_ decision: ListingDecision) {
        if let outcome = decision.outcome(now: item, did: did) {
            finish(outcome)
        } else if !resend {
            (unanswered, notice) = (nil, .notRecorded)
        }
    }

    /// What was chosen goes. The reason goes only once it is recorded.
    private func finish(_ notice: DecisionNotice) {
        (unanswered, choice, refusal, self.notice) = (nil, nil, nil, notice)
        if notice == .recorded { reason = "" }
    }

    /// Whether the item is another than it was. Nil when the server did not answer.
    private func load() async -> Bool? {
        (work, failure) = (.reading, nil)
        defer { work = nil }
        do {
            let found = try await api.read(first, page: page)
            let changed = found?.withoutEvidence != item?.withoutEvidence
            item = open ? found : found?.withoutEvidence
            fresh = open || found == found?.withoutEvidence
            if changed { (choice, change) = (nil, ListingChange(for: found)) }
            return changed
        } catch let failure as RequestFailure {
            if failure.deniesRole { denied() } else { self.failure = failure }
        } catch {
            // The screen closed.
        }
        return nil
    }
}
