import Foundation
import Observation

/// The form for writing a request or an offer. It keeps a draft on this phone and sends nothing.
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

    private let did: String
    private let drafts: PostDraftStore
    private let geography: @Sendable () throws -> PublicGeography
    private let pause: @Sendable () async throws -> Void
    @ObservationIgnored private var places: PublicGeography?
    /// The last draft that `changed` looked at, and the last one known to be on the phone.
    @ObservationIgnored private var seen = PostingDraft()
    @ObservationIgnored private var saved = PostingDraft()
    /// The save that follows a change, so that tests can wait for it.
    @ObservationIgnored private(set) var saving: Task<Void, Never>?

    init(did: String, drafts: PostDraftStore, geography: @escaping @Sendable () throws -> PublicGeography,
         pause: @escaping @Sendable () async throws -> Void = { try await Task.sleep(for: .milliseconds(800)) }) {
        self.did = did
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
            // It can have expired while the app was in the background.
            else if draft != PostingDraft(), drafts.load(did) == .empty { show(PostingDraft()) }
        }
    }

    /// Applies the limits to what was typed, and saves it after a short pause.
    func changed() {
        guard phase == .writing else { return }
        var next = draft.limited
        // The choice was about the other ZIP.
        if next.postalCode != seen.postalCode { next.countyInstead = false }
        if next != draft { draft = next }
        guard next != seen else { return }
        seen = next
        area = places?.postalArea(next.postalCode)
        issues = nil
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
        if current == saved || drafts.save(current, for: did) {
            saved = current
            saveFailed = false
        } else { saveFailed = true }
    }

    func check() { issues = draft.limited.issues(area: area, zone: .current) }

    func delete() {
        saving?.cancel()
        deleteFailed = !drafts.delete(did)
        if !deleteFailed { show(PostingDraft()) }
    }

    private func load() {
        switch drafts.load(did) {
        case .empty: show(PostingDraft())
        case .found(let draft): show(draft, restored: true)
        case .unreadable: phase = .unreadable
        }
    }

    private func show(_ draft: PostingDraft, restored: Bool = false) {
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
