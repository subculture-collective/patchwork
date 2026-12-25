import Foundation
import Observation

/// Where on the screen the outcome of a request belongs.
enum StewardshipPlace: Equatable { case top, stewardship(String), assign }

struct StewardshipNotice: Equatable {
    let place: StewardshipPlace
    /// The catalog key that says what happened.
    let message: String
}

/// What one organization looks after, as far as the person's role lets them read it.
struct Holdings: Equatable {
    let organizationID: String
    let stewardships: [Stewardship]
    let resources: [StewardedResource]
    let members: [OrganizationMember]
    let handles: [String: String]
}

/// What the "Listings and claims" screen shows one signed-in person. It lives only as long as that
/// screen, and nothing in it is saved.
@MainActor @Observable
final class StewardshipModel {
    /// Nil until the server has answered.
    private(set) var organizations: [MyOrganization]?
    private(set) var claims: [ResourceClaim]?
    private(set) var selectedID: String?
    private(set) var holdings: Holdings?
    private(set) var loadFailure: String?
    private(set) var busy = false
    private(set) var notice: StewardshipNotice?
    var resourceURI = ""
    var stewardDID = ""
    let did: String
    /// One key for each change until it succeeds. The change is in the name, so another one makes a new key.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: StewardshipAPI
    private let organizationsAPI: OrganizationsAPI

    init(member: Member) {
        did = member.did
        api = StewardshipAPI(api: member.api)
        organizationsAPI = OrganizationsAPI(api: member.api)
    }

    var selected: MyOrganization? { organizations?.first { $0.id == selectedID } }

    /// The members who can be given a listing.
    var stewards: [OrganizationMember] { holdings?.members.filter(\.canSteward) ?? [] }

    var canAssign: Bool {
        !busy && selected?.canAdminister == true && stewards.contains { $0.memberDid == stewardDID }
            && holdings?.resources.contains { $0.uri == resourceURI } == true
    }

    /// The handle, or the web app's short form of the account ID.
    func label(of did: String) -> String { holdings?.handles[did].map { "@\($0)" } ?? shortDID(did) }

    /// The listing's name, or its address for a role that cannot read the names.
    func name(of item: Stewardship) -> String {
        holdings?.resources.first { $0.uri == item.resourceUri }?.name ?? item.resourceUri
    }

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    func select(_ id: String) async {
        guard !busy, id != selectedID else { return }
        show(id)
        await reload()
    }

    func reconfirm(_ item: Stewardship) async {
        guard let organization = selected, organization.canReconfirm(item, by: did) else { return }
        let name = "reconfirm:\(organization.id):\(item.id)"
        await change(.stewardship(item.id), name, settles: name) { key in
            try await api.reconfirm(organizationID: organization.id, stewardshipID: item.id, key: key)
        } applied: {
            notice = StewardshipNotice(place: .stewardship(item.id), message: "stewardship.reconfirmed")
        }
    }

    func assign() async {
        guard canAssign, let organization = selected else { return }
        let uri = resourceURI, steward = stewardDID
        // Once this listing has a steward, choosing any of them again is a new change.
        let listing = "assign:\(organization.id):\(uri)\u{0}"
        await change(.assign, listing + steward, settles: listing) { key in
            try await api.assign(organizationID: organization.id, uri: uri, stewardDID: steward, key: key)
        } applied: {
            resourceURI = ""
            stewardDID = ""
            notice = StewardshipNotice(place: .assign, message: "stewardship.assigned")
        }
    }

    /// Choices do not carry from one organization to another.
    private func show(_ id: String?) {
        selectedID = id
        holdings = nil
        resourceURI = ""
        stewardDID = ""
    }

    /// One thing runs at a time.
    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        notice = nil
        return true
    }

    private func change(_ place: StewardshipPlace, _ name: String, settles: String,
                        _ request: (String) async throws -> Void, applied: () -> Void) async {
        guard begin() else { return }
        defer { busy = false }
        let key = keys[name] ?? UUID().uuidString
        keys[name] = key
        do {
            try await request(key)
            guard api.signedIn else { return forget() }
            keys = keys.filter { !$0.key.hasPrefix(settles) }
            applied()
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            let code = Self.code(of: error)
            notice = StewardshipNotice(place: place,
                                       message: StewardshipCopy.failure(code, assigning: place == .assign))
            // Without a connection there is nothing new to read.
            if code == "OFFLINE" { return }
        }
        // Whatever the server answered, what this person may do can have changed.
        await read()
    }

    private func read() async {
        do {
            let mine = try await organizationsAPI.mine()
            let submitted = try await api.claims(of: did)
            guard api.signedIn else { return forget() }
            organizations = mine
            claims = submitted
            if !mine.contains(where: { $0.id == selectedID }) { show(mine.first?.id) }
            if let organization = selected {
                let stewardships = try await api.stewardships(organization.id)
                var resources: [StewardedResource] = []
                if organization.canListResources { resources = try await api.resources(organization.id) }
                var members: [OrganizationMember] = []
                if organization.canAdminister { members = try await organizationsAPI.members(organization.id) }
                // Names are a convenience: without them the list still works.
                let handles = (try? await organizationsAPI.handles(members.map(\.memberDid))) ?? [:]
                guard api.signedIn else { return forget() }
                holdings = Holdings(organizationID: organization.id, stewardships: stewardships,
                                    resources: resources, members: members, handles: handles)
            }
            loadFailure = nil
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard api.signedIn else { return forget() }
            let code = Self.code(of: error)
            // Offline keeps what was shown. Otherwise it may no longer be allowed, so none of it is offered.
            if code != "OFFLINE" { holdings = nil }
            loadFailure = StewardshipCopy.loadFailure(code)
        }
    }

    /// The session ended: nothing of this person stays.
    private func forget() {
        show(nil)
        organizations = nil
        claims = nil
        loadFailure = nil
        keys = [:]
        notice = StewardshipNotice(place: .top, message: "auth.expired")
    }

    private static func code(of error: Error) -> String { (error as? RequestFailure)?.code ?? "REQUEST_FAILED" }
}
