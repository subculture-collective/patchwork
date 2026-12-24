import Foundation

enum SavedDraft: Equatable {
    case empty
    /// With the try at publishing it that has had no answer, if any.
    case found(PostingDraft, attempt: PublishAttempt? = nil)
    /// The phone cannot say now, for example because it is locked. This is not the same as `empty`.
    case unreadable
}

/// One saved draft, owned by one account. The owner is inside the protected record. Nothing is read or
/// written unless that account is the one that last signed in, so a late save cannot bring a draft back
/// after a sign-out.
@MainActor
final class PostDraftStore: AccountData {
    static let lifetime: TimeInterval = 7 * 24 * 60 * 60
    /// Sign-in and the composer must use the same one.
    static let onThisPhone = PostDraftStore(file: ProtectedFile.onThisPhone(directory: "member-post-draft-v1"))

    private struct Record: Codable {
        let owner: String
        let savedAt: Date
        let draft: PostingDraft
        var attempt: PublishAttempt?
    }

    private let file: ProtectedBytes
    private let now: () -> Date
    private var signedIn: String?
    /// A deletion that failed. It is repeated before anything is read again.
    private var mustDelete = false

    init(file: ProtectedBytes, now: @escaping () -> Date = { Date() }) {
        self.file = file
        self.now = now
    }

    func keepOnly(_ did: String) {
        signedIn = did
        _ = load(did)
    }

    func forget() {
        signedIn = nil
        remove()
    }

    /// Deletes a draft that is too old even when nobody signs in again.
    func removeExpired() { _ = try? read() }

    func load(_ did: String) -> SavedDraft {
        guard did == signedIn else { return .empty }
        do {
            guard let record = try read() else { return .empty }
            if record.owner == did { return .found(record.draft, attempt: record.attempt) }
            remove()
            return .empty
        } catch { return .unreadable }
    }

    /// False when this is not on the phone now. An untouched form removes the saved draft.
    func save(_ draft: PostingDraft, attempt: PublishAttempt? = nil, for did: String) -> Bool {
        // What cannot be read now may be a draft, so nothing is written over it.
        guard did == signedIn, load(did) != .unreadable else { return false }
        if draft == PostingDraft() { return remove() }
        do {
            let record = Record(owner: did, savedAt: now(), draft: draft, attempt: attempt)
            try file.write(JSONEncoder().encode(record))
            return true
        } catch { return false }
    }

    /// False when it is still there.
    func delete(_ did: String) -> Bool { did == signedIn && remove() }

    /// After the server confirmed the post sent with `key`. A draft saved without that key is another
    /// one, and stays. False when it is still there.
    func delete(_ did: String, published key: String) -> Bool {
        if case .found(_, let attempt) = load(did), attempt?.key != key { return true }
        return delete(did)
    }

    /// Whoever owns it. A draft that is expired, dated in the future or damaged is deleted.
    private func read() throws -> Record? {
        if mustDelete, !remove() { throw CocoaError(.fileWriteUnknown) }
        guard let content = try file.read() else { return nil }
        if let record = try? JSONDecoder().decode(Record.self, from: content), record.draft.isValid,
           record.attempt?.isValid != false {
            let age = now().timeIntervalSince(record.savedAt)
            // Allows for a phone clock that was set back by up to five minutes.
            if age >= -300, age < Self.lifetime { return record }
        }
        remove()
        return nil
    }

    @discardableResult
    private func remove() -> Bool {
        mustDelete = (try? file.delete()) == nil
        return !mustDelete
    }
}
