import Foundation
import Observation

enum OwnTask: Equatable {
    case add
    case edit(String)
    case delete(String)
}

enum OwnDone { case published, saved, deleted }

/// One listing being added, edited or deleted by the signed-in member. What is typed is only ever in memory,
/// and it goes away when the form closes or the session ends.
@MainActor @Observable
final class OwnListingModel: Identifiable {
    let member: Member
    let task: OwnTask
    /// What the listing held when it was read, which a save has to name.
    private(set) var current: OwnListing?
    /// What the form started with. Leaving with anything else is asked about.
    private(set) var initial: OwnDraft = [:]
    private(set) var draft: OwnDraft = [:]
    /// What is published now, once a save has found that the listing changed.
    private(set) var published: OwnDraft?
    /// The position shown was taken from the area that had been searched.
    private(set) var fromSearch = false
    /// Set by the first press of the button, after which the fields say what is wrong.
    private(set) var checked = false
    private(set) var busy = false
    /// A change is on its way and has not been answered.
    private(set) var sending = false
    /// Nothing more can be sent from this form.
    private(set) var stuck = false
    /// A change was sent and no answer settled it, so it may have been made.
    private(set) var unconfirmed = false
    private(set) var done: OwnDone?
    /// Catalog keys that say what happened.
    private(set) var loadFailure: String?
    private(set) var notice: String?

    /// A retry of the same change quotes the same key and the same time, so the server applies it once.
    private struct Attempt {
        let key, at: String
    }

    // The server names a record after its key, so a try that may have gone through cannot create a second one.
    @ObservationIgnored private var publishing: Attempt?
    @ObservationIgnored private var saving: (change: [String], attempt: Attempt)?
    @ObservationIgnored private var deleting: (cid: String, attempt: Attempt)?
    private let api: OwnListingsAPI
    private let area: (postalCode: String, county: String)
    private let places: () async -> PublicGeography?
    private let now: () -> String

    /// `postalCode` and `county` are what had been searched, if anything, for a new listing to start from.
    init(member: Member, task: OwnTask, postalCode: String = "", county: String = "",
         places: @escaping () async -> PublicGeography? = { nil },
         now: @escaping () -> String = { ServerTime.now() }) {
        self.member = member
        self.task = task
        area = (postalCode, county)
        self.places = places
        self.now = now
        api = OwnListingsAPI(api: member.api, did: member.did)
        if task == .add { (initial, draft) = (OwnListingForm.blank, OwnListingForm.blank) }
    }

    var dirty: Bool {
        if case .delete = task { return false }
        return done == nil && draft != initial
    }

    var problems: [OwnField: OwnProblem] { checked ? OwnListingForm.problems(draft) : [:] }

    /// Reads the listing to edit, since the directory's copy may be older, or gives a new one its position.
    func load() async {
        switch task {
        case .add: await startFromSearch()
        case .edit(let uri): await read(uri)
        case .delete: return
        }
    }

    func change(_ field: OwnField, _ value: String) {
        guard !sending, done == nil, draft[field] != value else { return }
        draft[field] = value
        if !stuck { notice = nil }
    }

    func submit() async {
        guard !busy, !stuck, done == nil else { return }
        switch task {
        case .add: break
        case .edit: if current == nil { return }
        case .delete: return
        }
        if !OwnListingForm.problems(draft).isEmpty {
            checked = true
            notice = "ownListings.check"
            return
        }
        begin(sending: true)
        defer { end() }
        if task == .add { await publish() } else { await save() }
    }

    /// Reads the listing again, then deletes the version that was read.
    func confirmDelete() async {
        guard case .delete(let uri) = task, !busy, done == nil else { return }
        begin(sending: true)
        defer { end() }
        var sent = false
        do {
            let listing = try await api.read(uri)
            let attempt = deleting.flatMap { $0.cid == listing.cid ? $0.attempt : nil } ?? newAttempt()
            deleting = (listing.cid, attempt)
            sent = true
            try await api.delete(listing, key: attempt.key)
            done = .deleted
        } catch is CancellationError {
            // The form closed.
        } catch {
            let failure = Self.failure(error)
            switch failure.code {
            // Gone already, which is also how a delete whose answer was lost looks.
            case "NOT_FOUND": done = .deleted
            case "REVISION_CONFLICT": notice = "ownListings.deleteChanged"
            default:
                unconfirmed = unconfirmed || (sent && !failure.changedNothing)
                notice = Self.refusal(failure.code)
            }
        }
    }

    private func startFromSearch() async {
        guard !(area.postalCode.isEmpty && area.county.isEmpty), !fromSearch, let geography = await places(),
              let point = OwnListingForm.start(postalCode: area.postalCode, county: area.county, in: geography),
              draft[.latitude] == "", draft[.longitude] == "" else { return }
        draft.merge(point) { $1 }
        initial.merge(point) { $1 }
        fromSearch = true
    }

    private func read(_ uri: String) async {
        guard current == nil, !stuck, !busy else { return }
        loadFailure = nil
        begin(sending: false)
        defer { end() }
        do {
            let listing = try await api.read(uri)
            guard let read = listing.draft else { return cannotEdit() }
            (current, initial, draft) = (listing, read, read)
        } catch is CancellationError {
            // The form closed.
        } catch {
            loadFailure = Self.loadFailure(Self.failure(error).code)
        }
    }

    private func publish() async {
        let attempt = publishing ?? newAttempt()
        publishing = attempt
        guard let record = OwnRecord(draft, at: attempt.at, over: nil) else { return }
        do {
            try await api.publish(record, key: attempt.key)
            done = .published
        } catch is CancellationError {
            unconfirmed = true
        } catch {
            let failure = Self.failure(error)
            if failure.code == "IDEMPOTENCY_KEY_REUSED" {
                // An earlier try went through, and this one changed what was to be published.
                (stuck, unconfirmed, notice) = (true, false, "ownListings.alreadyPublished")
            } else if failure.settlesPublishing(retry: unconfirmed) {
                // A new key next time: the server keeps a listing hidden at an address its safety check held.
                publishing = nil
                (unconfirmed, notice) = (false, Self.refusal(failure.code))
            } else {
                unsent(failure)
            }
        }
    }

    private func save() async {
        guard let current else { return }
        let change = [current.cid] + OwnField.allCases.map { ListingField.trimmed(draft[$0] ?? "") }
        let attempt = saving.flatMap { $0.change == change ? $0.attempt : nil } ?? newAttempt()
        saving = (change, attempt)
        guard let record = OwnRecord(draft, at: attempt.at, over: current.record) else { return }
        do {
            try await api.save(current, record, key: attempt.key)
            done = .saved
        } catch is CancellationError {
            unconfirmed = true
        } catch {
            let failure = Self.failure(error)
            switch failure.code {
            case "REVISION_CONFLICT": await takeChanges(current.uri)
            case "NOT_FOUND": (stuck, notice) = (true, "ownListings.gone")
            default: unsent(failure)
            }
        }
    }

    /// The listing changed after it was read. A field the person left alone takes what is published now, so that
    /// saving again does not undo someone else's change. Their own fields stay, beside what is published.
    private func takeChanges(_ uri: String) async {
        do {
            let latest = try await api.read(uri)
            guard let theirs = latest.draft else { return cannotEdit() }
            var next = draft
            for field in OwnField.allCases where draft[field] == initial[field] { next[field] = theirs[field] }
            // Everything the person changed is already published, as after a save whose answer was lost.
            if draft != initial && next == theirs {
                done = .saved
            } else {
                (current, initial, draft, published) = (latest, theirs, next, theirs)
                (unconfirmed, notice) = (false, "ownListings.conflict")
            }
        } catch is CancellationError {
            // The form closed.
        } catch {
            // The next save is refused the same way and reads it again.
            notice = Self.loadFailure(Self.failure(error).code)
        }
    }

    private func cannotEdit() {
        (stuck, notice) = (true, "ownListings.unknown")
    }

    /// A publish or a save that was not confirmed. Without a refusal it may have gone through.
    private func unsent(_ failure: RequestFailure) {
        unconfirmed = unconfirmed || !failure.changedNothing
        notice = Self.refusal(failure.code)
    }

    /// Runs one thing at a time, so a second tap sends nothing.
    private func begin(sending: Bool) {
        (busy, self.sending, notice) = (true, sending, nil)
    }

    private func end() {
        (busy, sending) = (false, false)
    }

    private func newAttempt() -> Attempt { Attempt(key: UUID().uuidString.lowercased(), at: now()) }

    private static func failure(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    /// Why the server did not publish, save or delete, in the app's words.
    static func refusal(_ code: String) -> String {
        switch code {
        case "SENSITIVE_DATA_REVIEW": "ownListings.refusedPrivate"
        case "EMERGENCY_INTENT_REVIEW": "ownListings.refusedEmergency"
        case "US_LOCATION_REQUIRED": "ownListings.refusedOutsideUs"
        case "CONTENT_REVIEW_REQUIRED", "SUBMISSION_TOO_LONG", "SUBMISSION_INVALID", "PRIVATE_ATTACHMENT_REQUIRED",
             "APPROXIMATE_LOCATION_REQUIRED": "ownListings.refusedReview"
        case "SUBMISSION_SAFETY_UNAVAILABLE": "ownListings.refusedSafetyDown"
        case "INVALID_COMMAND", "INVALID_RECORD": "ownListings.refusedInvalid"
        case "UNAUTHORIZED": "ownListings.notAllowed"
        case "PDS_UNAVAILABLE": "ownListings.serverDown"
        default: OffersModel.failure(code)
        }
    }

    private static func loadFailure(_ code: String) -> String {
        switch code {
        case "NOT_FOUND": return "ownListings.gone"
        case "UNAUTHORIZED": return "ownListings.notAllowed"
        case "PDS_UNAVAILABLE": return "ownListings.serverDown"
        default:
            let known = OffersModel.failure(code)
            return known == "member.failed" ? "ownListings.loadFailed" : known
        }
    }
}
