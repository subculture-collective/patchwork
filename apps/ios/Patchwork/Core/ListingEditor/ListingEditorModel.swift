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
    /// The service details on the form. Nil when this app cannot edit them.
    private(set) var services: ServicesDraft?
    /// For each service that both sides changed, whether to keep the one on the form.
    private(set) var choices: [String: Bool] = [:]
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
    private let decimalSeparator: String

    init(member: Member, uri: String, decimalSeparator: String = Locale.current.decimalSeparator ?? ".") {
        self.member = member
        self.uri = uri
        self.decimalSeparator = decimalSeparator
        api = ListingEditorAPI(api: member.api)
    }

    var dirty: Bool { original.map { $0.details != draft } ?? false || servicesChanged }

    var servicesChanged: Bool { original.map { $0.services.draft != services } ?? false }

    /// What the server would refuse in the service details.
    var problems: [ServiceProblem] {
        guard servicesChanged, let services, let original else { return [] }
        return services.problems(over: original.services.profile, decimalSeparator: decimalSeparator)
    }

    var canSave: Bool {
        !busy && !conflict && dirty && ListingField.allCases.allSatisfy { $0.problem(draft[$0] ?? "") == nil }
            && problems.isEmpty
    }

    /// Whether taking the published version would drop something typed.
    var reloadLosesText: Bool {
        published.map { $0.details != draft || (servicesChanged && $0.services.draft != services) } ?? false
    }

    /// The services that both sides changed, once the published version has been read.
    var clashes: [ServiceClash] { rebased?.clashes ?? [] }

    /// Whether the edits can be carried over to the published version.
    var canKeep: Bool {
        guard published != nil else { return false }
        guard servicesChanged else { return true }
        return rebased.map { $0.clashes.allSatisfy { choices[$0.id] != nil } } ?? false
    }

    private var rebased: (draft: ServicesDraft, clashes: [ServiceClash])? {
        guard servicesChanged, let services, let original, let published else { return nil }
        return ServicesDraft.rebase(base: original.services.profile, mine: services,
                                    theirs: published.services.profile, keepMine: choices)
    }

    /// The service details as the public page will show them once saved.
    func preview(now: Date) -> ServiceProfile? {
        guard let original else { return nil }
        var own = original.services.profile
        if servicesChanged, let edit = edit(original) {
            own = ServicesDraft.confirmed(edit.serviceProfile ?? .null, over: own,
                                          reconfirm: Set(edit.reconfirmServiceIds ?? []), now: now)
        }
        return ServiceProfile.read(own: own, reviewed: original.services.reviewed)
    }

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

    func editServices(_ change: (inout ServicesDraft) -> Void) {
        guard !busy, var next = services else { return }
        change(&next)
        guard next != services else { return }
        services = next
        notice = nil
    }

    /// Changes one service on the form, if it is still there.
    func editService(_ id: String, _ change: (inout ServiceDraft) -> Void) {
        editServices { draft in
            if let index = draft.services.firstIndex(where: { $0.id == id }) { change(&draft.services[index]) }
        }
    }

    func choose(_ id: String, keepMine: Bool) {
        guard !busy else { return }
        choices[id] = keepMine
    }

    /// What a save of the form sends. Service details go along only when they were changed.
    private func edit(_ original: ListingVersion) -> ListingEdit? {
        var edit = ListingEdit(uri: uri, updatedAt: original.updatedAt, details: draft)
        guard servicesChanged, let services else { return edit }
        let urls = [original.details[.website], original.services.sourceURL, draft[.website]]
        // Stamped with the listing's own time, so that sending the same again sends the same bytes.
        let source = ServiceSource(
            url: urls.compactMap { $0.map(ListingField.trimmed) }
                .first { ListingField.website.problem($0) == nil } ?? "",
            name: String(ListingField.trimmed(original.details[.name] ?? "").prefix(ServiceLimit.name)),
            stamp: PublicTime.date(original.updatedAt) ?? Date(timeIntervalSince1970: 0))
        edit.serviceProfile = services.json(over: original.services.profile, source: source,
                                            decimalSeparator: decimalSeparator)
        edit.serviceProfileRevision = original.services.revision
        edit.reconfirmServiceIds = services.services
            .filter { $0.reconfirm && !$0.isNew && !$0.partlyUnread }.map(\.id)
        return edit
    }

    func save() async {
        guard canSave, let original, let edit = edit(original) else { return }
        busy = true
        defer { busy = false }
        notice = nil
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
        services = nil
        notice = "listingEditor.updated"
        await read()
        if let now = self.original, now.details != edit.details
            || (edit.serviceProfile != nil && now.services.profile?.said != edit.serviceProfile?.said) {
            notice = "listingEditor.updatedDiffers"
        }
    }

    /// Reads what is published now, when that failed after a conflict.
    func compare() async {
        guard conflict, !busy else { return }
        busy = true
        defer { busy = false }
        notice = nil
        await readPublished()
    }

    /// Carries what was edited over to the published version, to be checked and saved again. A field or service
    /// left alone takes the published one, so saving does not undo someone else's change.
    func keepChanges() {
        guard !busy, canKeep, let was = original, let now = published else { return }
        services = servicesChanged ? rebased?.draft : now.services.draft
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
        services = now.services.draft
        closeConflict()
    }

    private func closeConflict() {
        conflict = false
        published = nil
        choices = [:]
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
            services = version.services.draft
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
        case "INVALID_RECONFIRMATION": "serviceEditor.reloadServices"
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
