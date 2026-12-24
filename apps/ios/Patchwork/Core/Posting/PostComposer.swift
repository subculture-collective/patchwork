import Foundation
import Observation

/// The form for writing a request or an offer. It keeps a draft on this phone, and sends it only when
/// the person presses publish.
@MainActor @Observable
final class PostComposer {
    enum Phase { case loading, unreadable, writing }

    private(set) var phase = Phase.loading
    /// The form's fields. Call `changed` after a change.
    var draft = PostingDraft()
    private(set) var restored = false
    private(set) var saveFailed = false
    private(set) var deleteFailed = false
    /// The area of the ZIP in the form, when it is a supported one.
    private(set) var area: PostalArea?
    /// Nil until the person asks what is missing, and again after the next change.
    private(set) var issues: [PostingIssue]?
    private(set) var publishing = false
    /// Set from just before a post is sent until the server settles it. It is saved with the draft.
    private(set) var attempt: PublishAttempt?
    private(set) var refusal: PostRefusal?
    /// The last post is public and its draft is gone.
    private(set) var published = false
    /// A post begun from a listing while another draft was here. The person chooses which to keep.
    private(set) var offered: PostingDraft?

    /// An earlier try had no answer, so that post may already be public.
    var unconfirmed: Bool { attempt != nil && !publishing }

    private let did: String
    private let posts: PostsAPI
    /// A post begun from a listing, until the form is ready for it.
    @ObservationIgnored private var starting: PostingDraft?
    private let drafts: PostDraftStore
    private let geography: @Sendable () throws -> PublicGeography
    private let pause: @Sendable () async throws -> Void
    @ObservationIgnored private var places: PublicGeography?
    /// The last draft that `changed` looked at, and the last one known to be on the phone.
    @ObservationIgnored private var seen = PostingDraft()
    @ObservationIgnored private var saved = PostingDraft()
    /// The save that follows a change, so that tests can wait for it.
    @ObservationIgnored private(set) var saving: Task<Void, Never>?
    /// The request that publish started. It goes on when the screen closes.
    @ObservationIgnored private(set) var publication: Task<Void, Never>?

    init(did: String, posts: PostsAPI, drafts: PostDraftStore,
         geography: @escaping @Sendable () throws -> PublicGeography, starting: PostingDraft? = nil,
         pause: @escaping @Sendable () async throws -> Void = { try await Task.sleep(for: .milliseconds(800)) }) {
        self.did = did
        self.posts = posts
        self.starting = starting
        self.drafts = drafts
        self.geography = geography
        self.pause = pause
    }

    func open() async {
        guard phase == .loading else { return }
        let read = geography
        let found = await Task.detached { try? read() }.value
        // The screen can appear twice. The second time must not replace what was typed since.
        guard phase == .loading else { return }
        places = found
        load()
    }

    /// Catches up when the person returns to the app or asks to try again.
    func resume() {
        switch phase {
        case .loading: break
        case .unreadable: load()
        case .writing:
            if draft != saved { save() }
            else if !publishing { reload() }
        }
    }

    /// Applies the limits to what was typed, and saves it after a short pause.
    func changed() {
        guard phase == .writing, !publishing else { return }
        var next = draft.limited
        // The choice was about the other ZIP.
        if next.postalCode != seen.postalCode { next.countyInstead = false }
        if next != draft { draft = next }
        guard next != seen else { return }
        seen = next
        area = places?.postalArea(next.postalCode)
        issues = nil
        refusal = nil
        published = false
        saving?.cancel()
        saving = Task {
            try? await pause()
            if !Task.isCancelled { save() }
        }
    }

    /// Saves at once what has not been saved, for example when the app goes to the background.
    func save() {
        guard phase == .writing else { return }
        saving?.cancel()
        let current = draft.limited
        if current == saved || drafts.save(current, attempt: attempt, for: did) {
            saved = current
            saveFailed = false
        } else { saveFailed = true }
    }

    func check() { issues = draft.limited.issues(area: area, zone: .current) }

    /// Puts a post begun elsewhere in the form, or asks first when that would replace a draft.
    private func offer(_ post: PostingDraft) {
        var usable = post
        // A ZIP the app has no area for would only have to be deleted again.
        if places?.postalArea(post.postalCode) == nil { usable.postalCode = "" }
        if draft == PostingDraft() { use(usable) } else if usable != draft { offered = usable }
    }

    func answerOffered(replace: Bool) {
        guard let post = offered, !publishing else { return }
        offered = nil
        if replace { use(post) }
    }

    private func use(_ post: PostingDraft) {
        draft = post
        changed()
        save()
    }

    /// Sends the draft once, because the person pressed publish. The key is on the phone before anything
    /// is sent, and stays there until the server settles that post. Nothing sends it again by itself.
    func publish() {
        guard phase == .writing, !publishing, offered == nil else { return }
        saving?.cancel()
        let current = draft.limited
        let missing = current.issues(area: area, zone: .current)
        issues = missing.isEmpty ? nil : missing
        refusal = nil
        published = false
        guard missing.isEmpty, let post = current.post(in: area) else {
            save()
            return
        }
        let earlier = attempt
        let repeated = earlier.flatMap { $0.digest == post.digest ? $0 : nil }
        let sent = repeated ?? PublishAttempt(post)
        guard drafts.save(current, attempt: sent, for: did) else {
            saveFailed = true
            refusal = .unsaved
            return
        }
        saved = current
        saveFailed = false
        attempt = sent
        publishing = true
        publication = Task {
            do {
                try await posts.publish(post, sent)
                let deleted = drafts.delete(did, published: sent.key)
                show(PostingDraft())
                deleteFailed = !deleted
                published = true
            } catch let failure as RequestFailure {
                if failure.settlesPublishing(retry: repeated != nil) {
                    // A refused new text leaves an earlier try without an answer as open as it was.
                    attempt = repeated == nil ? earlier : nil
                    // Another screen may have saved something else since.
                    if case .found(let stored, let kept) = drafts.load(did), kept?.key == sent.key {
                        saveFailed = !drafts.save(stored, attempt: attempt, for: did)
                    }
                }
                if failure.changedNothing, failure.code != "REVISION_CONFLICT" { refusal = failure.postRefusal }
            } catch {
                // The screen's task was cancelled. The key stays, so the outcome stays unknown.
            }
            publishing = false
        }
    }

    func delete() {
        guard !publishing else { return }
        saving?.cancel()
        deleteFailed = !drafts.delete(did)
        if !deleteFailed { show(PostingDraft()) }
    }

    private func load() {
        switch drafts.load(did) {
        case .empty: show(PostingDraft())
        case .found(let draft, let attempt): show(draft, attempt: attempt, restored: true)
        case .unreadable:
            phase = .unreadable
            return
        }
        if let post = starting {
            starting = nil
            offer(post)
        }
    }

    /// Another screen may have changed or published the draft, or it expired in the background.
    private func reload() {
        switch drafts.load(did) {
        case .empty: if draft != PostingDraft() { show(PostingDraft()) }
        case .found(let stored, let kept):
            if stored != draft || kept != attempt { show(stored, attempt: kept, restored: true) }
        case .unreadable: break
        }
    }

    private func show(_ draft: PostingDraft, attempt: PublishAttempt? = nil, restored: Bool = false) {
        self.attempt = attempt
        refusal = nil
        published = false
        offered = nil
        seen = draft
        saved = draft
        self.draft = draft
        self.restored = restored
        saveFailed = false
        area = places?.postalArea(draft.postalCode)
        issues = nil
        phase = .writing
    }
}
