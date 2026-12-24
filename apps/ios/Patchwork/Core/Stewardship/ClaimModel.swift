import Foundation
import Observation

/// The signed-in person's claim on one public listing. The evidence is private: it is held only while it
/// is written and sent, and it is never saved or logged.
@MainActor @Observable
final class ClaimModel {
    static let evidenceMinimum = 20
    static let evidenceLimit = 2000

    /// The person's claims on this listing. Nil until the server has answered.
    private(set) var claims: [ResourceClaim]?
    /// Read when the form opens.
    private(set) var organizations: [MyOrganization]?
    private(set) var formOpen = false
    /// The listing turned out to have an organization already.
    private(set) var taken = false
    private(set) var busy = false
    private(set) var loadFailure: String?
    /// What the last change came to.
    private(set) var notice: String?
    var organizationID = ""
    var evidence = ""
    /// The session this belongs to. Another one gets its own model.
    let member: Member
    private let uri: String
    /// The last thing sent, so that sending it again carries the same key.
    @ObservationIgnored private var attempt: (organizationID: String, evidence: String, key: String)?
    private let api: StewardshipAPI

    init(member: Member, uri: String) {
        self.member = member
        self.uri = uri
        api = StewardshipAPI(api: member.api)
    }

    /// Whether the person runs any organization.
    var manages: Bool { organizations?.contains { $0.canAdminister } ?? false }

    /// The organizations a claim can be made for: those the person runs, without one waiting already.
    var choices: [MyOrganization] {
        let waiting = Set((claims ?? []).filter { $0.status == "pending" }.map(\.organizationID))
        return (organizations ?? []).filter { $0.canAdminister && !waiting.contains($0.id) }
    }

    var canSubmit: Bool {
        // The server counts UTF-16 units of the trimmed text.
        !busy && choices.contains { $0.id == organizationID }
            && (Self.evidenceMinimum...Self.evidenceLimit).contains(trimmed.utf16.count)
    }

    private var trimmed: String { evidence.trimmingCharacters(in: .whitespacesAndNewlines) }

    func load() async {
        do {
            let mine = try await api.claims(of: member.did)
            guard api.signedIn else { return forget() }
            claims = mine.filter { $0.resourceURI == uri }
            loadFailure = nil
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard api.signedIn else { return forget() }
            let code = Self.code(of: error)
            if code != "OFFLINE" { claims = nil }
            loadFailure = StewardshipCopy.loadFailure(code)
        }
    }

    func openForm() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        notice = nil
        formOpen = true
        await readOrganizations()
        // Without them there is nothing to fill in.
        if organizations == nil { formOpen = false }
    }

    /// Drops what was written.
    func closeForm() {
        formOpen = false
        organizations = nil
        organizationID = ""
        evidence = ""
        attempt = nil
    }

    func submit() async {
        guard canSubmit else { return }
        busy = true
        defer { busy = false }
        notice = nil
        let id = organizationID, text = trimmed
        if attempt?.organizationID != id || attempt?.evidence != text {
            attempt = (id, text, UUID().uuidString)
        }
        do {
            try await api.claim(uri: uri, organizationID: id, evidence: text, key: attempt?.key ?? "")
            guard api.signedIn else { return forget() }
            closeForm()
            notice = "stewardship.submitted"
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            let code = Self.code(of: error)
            notice = StewardshipCopy.failure(code)
            // Without a connection there is nothing new to read.
            if code == "OFFLINE" { return }
            if code == "RESOURCE_ALREADY_CLAIMED" {
                taken = true
                closeForm()
            }
            if code == "ORGANIZATION_MANAGER_REQUIRED" { await readOrganizations() }
        }
        await load()
    }

    private func readOrganizations() async {
        do {
            let mine = try await OrganizationsAPI(api: member.api).mine()
            guard api.signedIn else { return forget() }
            organizations = mine
            if !choices.contains(where: { $0.id == organizationID }) { organizationID = choices.first?.id ?? "" }
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard api.signedIn else { return forget() }
            loadFailure = StewardshipCopy.loadFailure(Self.code(of: error))
        }
    }

    /// The session ended: nothing of this person stays.
    private func forget() {
        closeForm()
        claims = nil
        loadFailure = nil
        notice = "auth.expired"
    }

    private static func code(of error: Error) -> String { (error as? RequestFailure)?.code ?? "REQUEST_FAILED" }
}
