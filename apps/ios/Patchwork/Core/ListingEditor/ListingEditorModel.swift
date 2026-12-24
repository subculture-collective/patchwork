import Foundation
import Observation

/// One listing open for editing by the signed-in person. What is typed is only ever in memory, and it goes away
/// when the editor closes or the session ends.
@MainActor @Observable
final class ListingEditorModel: Identifiable {
    let member: Member
    let uri: String
    /// What the form was filled from. Nil until the listing has been read.
    private(set) var original: ListingVersion?
    private(set) var draft: ListingDetails = [:]
    /// The listing changed after it was read.
    private(set) var conflict = false
    /// What it says now, once that has been read after a conflict.
    private(set) var published: ListingVersion?
    private(set) var busy = false
    /// Catalog keys that say what happened.
    private(set) var loadFailure: String?
    private(set) var notice: String?
    /// The server has answered a save, so pages that show this listing or the claim on it are out of date.
    private(set) var stale = false
    /// The change the server has not accepted, and its key. Sending the same again repeats the key.
    @ObservationIgnored private var attempt: (edit: ListingEdit, key: String)?
    private let api: ListingEditorAPI

    init(member: Member, uri: String) {
        self.member = member
        self.uri = uri
        api = ListingEditorAPI(api: member.api)
    }

    var dirty: Bool { original.map { $0.details != draft } ?? false }

    var canSave: Bool {
        !busy && !conflict && dirty && ListingField.allCases.allSatisfy { $0.problem(draft[$0] ?? "") == nil }
    }

    /// Whether taking the published version would drop something typed.
    var reloadLosesText: Bool { published.map { $0.details != draft } ?? false }

    func load() async {
        guard original == nil, !busy else { return }
        busy = true
        defer { busy = false }
        await read()
    }

    func edit(_ field: ListingField, _ value: String) {
        guard !busy, draft[field] != value else { return }
        draft[field] = value
        notice = nil
    }

    func save() async {
        guard canSave, let original else { return }
        busy = true
        defer { busy = false }
        notice = nil
        let edit = ListingEdit(uri: uri, updatedAt: original.updatedAt, details: draft)
        if attempt?.edit != edit { attempt = (edit, UUID().uuidString) }
        do {
            try await api.save(edit, key: attempt?.key ?? "")
        } catch is CancellationError {
            return
        } catch {
            await failed((error as? RequestFailure)?.code ?? "REQUEST_FAILED")
            return
        }
        attempt = nil
        stale = true
        // The form is filled again from the server, so it shows what is published.
        self.original = nil
        draft = [:]
        notice = "listingEditor.updated"
        await read()
        if let now = self.original, now.details != edit.details { notice = "listingEditor.updatedDiffers" }
    }

    /// Reads what is published now, when that failed after a conflict.
    func compare() async {
        guard conflict, !busy else { return }
        busy = true
        defer { busy = false }
        notice = nil
        await readPublished()
    }

    /// Carries what was edited over to the published version, to be checked and saved again. A field left
    /// alone takes the published text, so saving does not undo someone else's change.
    func keepChanges() {
        guard !busy, let was = original, let now = published else { return }
        for field in ListingField.allCases where draft[field] == was.details[field] {
            draft[field] = now.details[field]
        }
        original = now
        closeConflict()
    }

    /// Replaces the form with the published version.
    func takePublished() {
        guard !busy, let now = published else { return }
        original = now
        draft = now.details
        closeConflict()
    }

    private func closeConflict() {
        conflict = false
        published = nil
        notice = nil
    }

    private func failed(_ code: String) async {
        // No answer, or one that says nothing: the change may have been made.
        if ["OFFLINE", "INVALID_RESPONSE", "REQUEST_FAILED"].contains(code) {
            notice = "listingEditor.unconfirmed"
            return
        }
        stale = true
        if code == "RESOURCE_REVISION_CONFLICT" {
            conflict = true
            published = nil
            await readPublished()
        } else {
            notice = Self.refusal(code)
        }
    }

    private func read() async {
        do {
            let version = try await api.read(uri)
            original = version
            draft = version.details
            loadFailure = nil
        } catch is CancellationError {
            // The editor closed.
        } catch {
            loadFailure = Self.loadFailure((error as? RequestFailure)?.code ?? "")
        }
    }

    private func readPublished() async {
        do {
            published = try await api.read(uri)
        } catch is CancellationError {
            // The editor closed.
        } catch {
            notice = Self.loadFailure((error as? RequestFailure)?.code ?? "")
        }
    }

    /// Why the server said no. Nothing was changed.
    static func refusal(_ code: String) -> String {
        switch code {
        case "APPROVED_CLAIM_REQUIRED": "listingEditor.claimRequired"
        case "ORGANIZATION_MANAGER_REQUIRED": "listingEditor.managerRequired"
        case "ORGANIZATION_VERIFICATION_REQUIRED": "listingEditor.verificationRequired"
        case "PUBLIC_LISTING_NOT_FOUND": "listingEditor.gone"
        // The server answers input it refuses with this, without naming a field.
        case "INTERNAL_ERROR": "listingEditor.rejected"
        default: OffersModel.failure(code)
        }
    }

    private static func loadFailure(_ code: String) -> String {
        if code == "NOT_FOUND" { return "listingEditor.gone" }
        let known = OffersModel.failure(code)
        return known == "member.failed" ? "listingEditor.loadFailed" : known
    }
}
