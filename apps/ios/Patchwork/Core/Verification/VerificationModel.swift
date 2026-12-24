import Foundation
import Observation

/// What the "Verification" screen shows one signed-in person. It lives only as long as that screen.
/// Evidence notes and the exact address are held only while they are written and sent, and are never
/// saved or logged.
@MainActor @Observable
final class VerificationModel {
    // The server's limits, in UTF-16 units of the trimmed text.
    static let labelLimit = 160
    static let issuerLimit = 200
    static let textLimit = 2000
    static let streetLimit = 300

    struct Draft: Equatable {
        var subject = VerificationSubject.volunteer
        var organizationID = "", resourceURI = ""
        var label = "", issuer = "", attachmentID = "", notes = ""
    }

    struct Address: Equatable {
        var organizationID = "", resourceURI = ""
        var street = "", latitude = "", longitude = ""
        var confidential = false

        var latitudeValue: Double? { Self.degrees(latitude, 90) }
        var longitudeValue: Double? { Self.degrees(longitude, 180) }

        /// A decimal number, with a point or a comma.
        private static func degrees(_ text: String, _ limit: Double) -> Double? {
            let number = text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: ".")
            guard number.wholeMatch(of: #/-?[0-9]{1,3}(\.[0-9]{1,15})?/#) != nil,
                  let value = Double(number), abs(value) <= limit else { return nil }
            return value
        }
    }

    /// Where on the screen the outcome of a request belongs.
    enum Area: Equatable { case top, form, appeal(String), address }

    struct Notice: Equatable {
        let area: Area
        /// The catalog key that says what happened.
        let message: String
    }

    /// Nil until the server has sent it.
    private(set) var record: VerificationRecord?
    private(set) var organizations: [MyOrganization] = []
    /// Listings by organization, read when one is chosen or named.
    private(set) var listings: [String: [StewardedResource]] = [:]
    /// The member's evidence files. Nil when they could not be read.
    private(set) var files: [Attachment]?
    private(set) var filesFailure: String?
    var draft = Draft()
    var address = Address()
    var appealReason = ""
    private(set) var appealing: String?
    private(set) var renewing: String?
    private(set) var busy = false
    private(set) var loadFailure: String?
    private(set) var notice: Notice?

    let did: String
    private let api: VerificationAPI
    private let organizationsAPI: OrganizationsAPI
    private let stewardshipAPI: StewardshipAPI
    private let filesAPI: AttachmentsAPI
    private let now: () -> Date
    /// The last thing sent from each form, so that sending it again carries the same key.
    @ObservationIgnored private var attempts: [String: (body: Data, key: String)] = [:]

    init(member: Member, now: @escaping () -> Date = { Date() }) {
        did = member.did
        api = VerificationAPI(api: member.api)
        organizationsAPI = OrganizationsAPI(api: member.api)
        stewardshipAPI = StewardshipAPI(api: member.api)
        filesAPI = AttachmentsAPI(api: member.api)
        self.now = now
    }

    // MARK: What the person may do

    /// The kinds of subject the person's roles let them apply for.
    var subjects: [VerificationSubject] {
        VerificationSubject.allCases.filter { $0 == .volunteer || !organizations(for: $0).isEmpty }
    }

    func organizations(for subject: VerificationSubject) -> [MyOrganization] {
        organizations.filter(subject.allows)
    }

    /// The listings the person may act for. Someone with the steward role acts only for those given to
    /// them. Nil until they are read.
    func listings(in organizationID: String) -> [StewardedResource]? {
        guard let organization = organizations.first(where: { $0.id == organizationID }) else { return nil }
        return listings[organizationID]?.filter { item in
            item.stewardship?.status == "active" && (organization.canAdminister
                || organization.canListResources && item.stewardship?.stewardDid == did)
        }
    }

    private func allows(_ subject: VerificationSubject, _ organizationID: String, _ resourceURI: String) -> Bool {
        switch subject {
        case .volunteer: true
        case .organization: organizations(for: subject).contains { $0.id == organizationID }
        case .resource: listings(in: organizationID)?.contains { $0.uri == resourceURI } == true
        }
    }

    /// Only a file that passed the scan can go with an application.
    var readyFiles: [Attachment] { (files ?? []).filter { $0.state(at: now()) == .ready } }

    var hasUncheckedFiles: Bool {
        (files ?? []).contains { [.waiting, .scanning, .retry].contains($0.state(at: now())) }
    }

    /// The application form is set to renew an approval.
    var isRenewal: Bool {
        guard let item = record?.applications.first(where: { $0.id == renewing }) else { return false }
        return item.subject == draft.subject && item.subjectRef == subjectRef(of: draft)
    }

    func canRenew(_ item: VerificationApplication) -> Bool {
        guard record?.canRenew(item) == true, let subject = item.subject else { return false }
        return subject == .volunteer || organizations(for: subject).contains { $0.id == item.organizationId }
    }

    var canApply: Bool {
        !busy && record != nil && Self.fits(draft.label, Self.labelLimit) && !Self.trimmed(draft.label).isEmpty
            && Self.fits(draft.issuer, Self.issuerLimit) && Self.fits(draft.notes, Self.textLimit)
            && allows(draft.subject, draft.organizationID, draft.resourceURI)
            && (draft.attachmentID.isEmpty || readyFiles.contains { $0.id == draft.attachmentID })
    }

    var canSendAppeal: Bool {
        guard !busy, let item = record?.applications.first(where: { $0.id == appealing }),
              record?.canAppeal(item) == true else { return false }
        return !Self.trimmed(appealReason).isEmpty && Self.fits(appealReason, Self.textLimit)
    }

    var canRequestAddress: Bool {
        !busy && allows(.resource, address.organizationID, address.resourceURI)
            && !Self.trimmed(address.street).isEmpty && Self.fits(address.street, Self.streetLimit)
            && address.latitudeValue != nil && address.longitudeValue != nil
    }

    static func fits(_ text: String, _ limit: Int) -> Bool { trimmed(text).utf16.count <= limit }

    private static func trimmed(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    // MARK: Names

    func organizationName(_ id: String) -> String { organizations.first { $0.id == id }?.name ?? id }

    /// The listing's name, or its address when the person can no longer read the names.
    func listingName(_ uri: String, in organizationID: String) -> String {
        listings[organizationID]?.first { $0.uri == uri }?.name ?? uri
    }

    // MARK: Reading

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    /// Call when another subject, organization or listing is chosen.
    func scopeChanged() async {
        dropUnavailableChoices()
        guard wanted().contains(where: { listings[$0] == nil }), !busy else { return }
        busy = true
        defer { busy = false }
        await readListings()
    }

    // MARK: Changes

    func renew(_ item: VerificationApplication) async {
        guard !busy, canRenew(item), let subject = item.subject else { return }
        notice = nil
        draft = Draft(subject: subject, organizationID: item.organizationId ?? "",
                      resourceURI: subject == .resource ? item.subjectRef : "")
        renewing = item.id
        await scopeChanged()
    }

    /// Nil closes the appeal form.
    func startAppeal(_ item: VerificationApplication?) {
        guard !busy else { return }
        notice = nil
        appealing = item?.id
        appealReason = ""
    }

    func apply() async {
        guard canApply else { return }
        let subject = draft.subject
        let issuer = Self.trimmed(draft.issuer), notes = Self.trimmed(draft.notes)
        let body = ApplicationBody(
            subjectType: subject.rawValue,
            organizationId: subject == .volunteer ? nil : draft.organizationID,
            resourceUri: subject == .resource ? draft.resourceURI : nil,
            evidence: [.init(kind: subject.evidenceKind, label: Self.trimmed(draft.label),
                             issuer: issuer.isEmpty ? nil : issuer,
                             attachmentId: draft.attachmentID.isEmpty ? nil : draft.attachmentID,
                             privateNotes: notes.isEmpty ? nil : notes)])
        await change(.form, "apply", body) { key in
            try await api.apply(body, key: key)
            return "verification.submitted"
        } applied: {
            draft = Draft(subject: draft.subject, organizationID: draft.organizationID,
                          resourceURI: draft.resourceURI)
            renewing = nil
        }
    }

    func sendAppeal() async {
        guard canSendAppeal, let id = appealing else { return }
        let body = AppealBody(applicationId: id, reason: Self.trimmed(appealReason))
        await change(.appeal(id), "appeal " + id, body) { key in
            try await api.appeal(body, key: key)
            return "verification.appealSubmitted"
        } applied: {
            appealing = nil
            appealReason = ""
        }
    }

    func requestAddress() async {
        guard canRequestAddress, let latitude = address.latitudeValue,
              let longitude = address.longitudeValue else { return }
        let body = ExactAddressBody(organizationId: address.organizationID, resourceUri: address.resourceURI,
                                    streetAddress: Self.trimmed(address.street), latitude: latitude,
                                    longitude: longitude, confidentialFacility: address.confidential)
        await change(.address, "address", body) { key in
            switch try await api.requestAddress(body, key: key) {
            case "quarantined": "verification.addressQuarantined"
            case "pending": "verification.addressSubmitted"
            default: "verification.addressReceived"
            }
        } applied: {
            address = Address()
        }
    }

    /// Call when the person leaves the screen. A request that is on its way has its own copy.
    func forgetAddress() {
        address = Address()
        attempts["address"] = nil
    }

    // MARK: Private

    private func subjectRef(of draft: Draft) -> String {
        switch draft.subject {
        case .volunteer: did
        case .organization: draft.organizationID
        case .resource: draft.resourceURI
        }
    }

    /// One thing runs at a time.
    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        notice = nil
        return true
    }

    private func change(_ area: Area, _ name: String, _ body: some Encodable,
                        _ request: (String) async throws -> String, applied: () -> Void) async {
        guard begin() else { return }
        defer { busy = false }
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let sent = (try? encoder.encode(body)) ?? Data()
        let key = attempts[name].flatMap { $0.body == sent ? $0.key : nil } ?? UUID().uuidString.lowercased()
        attempts[name] = (sent, key)
        do {
            let message = try await request(key)
            guard api.signedIn else { return forget() }
            attempts[name] = nil
            applied()
            notice = Notice(area: area, message: message)
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            // A refusal is settled. Without an answer, the same key goes with the next try.
            if 400..<500 ~= failure.status { attempts[name] = nil }
            notice = Notice(area: area, message: VerificationCopy.failure(failure.code))
            if failure.code == "OFFLINE" { return }
        }
        // Whatever the server answered, what it has now is what counts.
        await read()
    }

    private func read() async {
        do {
            let fresh = try await api.mine(did)
            let mine = try await organizationsAPI.mine()
            guard api.signedIn else { return forget() }
            record = fresh
            organizations = mine
            listings = [:]
            loadFailure = nil
            if !fresh.applications.contains(where: { $0.id == appealing && fresh.canAppeal($0) }) {
                appealing = nil
                appealReason = ""
            }
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            let code = Self.code(of: error)
            // Offline keeps what was shown. Otherwise it may no longer be allowed, so none of it is offered.
            if code != "OFFLINE" {
                record = nil
                organizations = []
                listings = [:]
            }
            loadFailure = VerificationCopy.failure(code)
            return
        }
        await readListings()
        await readFiles()
    }

    /// The organizations whose listings are chosen from or named. The server refuses other roles.
    private func wanted() -> Set<String> {
        let named = (record?.applications.filter { $0.subject == .resource }.compactMap(\.organizationId) ?? [])
            + (record?.addresses.map(\.organizationId) ?? [])
        let chosen = [draft.subject == .resource ? draft.organizationID : "", address.organizationID]
        let may = Set(organizations.filter(\.canListResources).map(\.id))
        return Set(named + chosen).intersection(may)
    }

    private func readListings() async {
        for id in wanted() where listings[id] == nil {
            do {
                let found = try await stewardshipAPI.resources(id)
                guard api.signedIn else { return forget() }
                listings[id] = found
            } catch is CancellationError {
                return
            } catch {
                guard api.signedIn else { return forget() }
                loadFailure = VerificationCopy.failure(Self.code(of: error))
            }
        }
        dropUnavailableChoices()
    }

    private func readFiles() async {
        do {
            let found = try await filesAPI.list(for: .evidence)
            guard api.signedIn else { return forget() }
            files = found
            filesFailure = nil
            if !draft.attachmentID.isEmpty && !readyFiles.contains(where: { $0.id == draft.attachmentID }) {
                draft.attachmentID = ""
                if notice == nil { notice = Notice(area: .form, message: "verification.fileGone") }
            }
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            files = nil
            filesFailure = Self.code(of: error)
        }
    }

    /// A choice that is no longer offered is not sent.
    private func dropUnavailableChoices() {
        if !subjects.contains(draft.subject) { draft.subject = .volunteer }
        if !organizations(for: draft.subject).contains(where: { $0.id == draft.organizationID }) {
            draft.organizationID = ""
        }
        if draft.subject != .resource || listings(in: draft.organizationID).map({ found in
            !found.contains { $0.uri == draft.resourceURI }
        }) ?? draft.organizationID.isEmpty {
            draft.resourceURI = ""
        }
        if !organizations(for: .resource).contains(where: { $0.id == address.organizationID }) {
            address.organizationID = ""
        }
        if listings(in: address.organizationID).map({ found in
            !found.contains { $0.uri == address.resourceURI }
        }) ?? address.organizationID.isEmpty {
            address.resourceURI = ""
        }
    }

    /// The session ended: nothing of this person stays, their own words included.
    private func forget() {
        record = nil
        organizations = []
        listings = [:]
        files = nil
        filesFailure = nil
        draft = Draft()
        address = Address()
        appealing = nil
        appealReason = ""
        renewing = nil
        attempts = [:]
        loadFailure = nil
        notice = Notice(area: .top, message: "auth.expired")
    }

    private static func code(of error: Error) -> String { (error as? RequestFailure)?.code ?? "REQUEST_FAILED" }
}
