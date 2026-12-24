import Foundation
import Observation

/// Where on the screen the outcome of a request belongs.
enum OrganizationsArea { case top, join, create, members, invite }

struct OrganizationsNotice: Equatable {
    let area: OrganizationsArea
    /// The catalog key that says what happened.
    let message: String
}

/// The members of one organization, with whatever handles could be looked up.
struct Roster: Equatable {
    let organizationID: String
    let members: [OrganizationMember]
    let handles: [String: String]
}

/// What the Organizations screens show one signed-in person. It holds private text, so it lives only as
/// long as those screens, and nothing in it is saved.
@MainActor @Observable
final class OrganizationsModel {
    static let nameLimit = 160
    static let aboutLimit = 2000

    /// Nil until the server has answered.
    private(set) var organizations: [MyOrganization]?
    /// The organization on screen.
    private(set) var openID: String?
    private(set) var roster: Roster?
    private(set) var loadFailure: String?
    private(set) var busy = false
    private(set) var notice: OrganizationsNotice?
    private(set) var invitee = ""
    private(set) var found: FoundAccount?
    /// What the lookup of the person to invite says while there is no account.
    private(set) var lookup: String?
    /// A new invitation code. The server shows it once, and it works like a password.
    private(set) var code: String?
    /// An invitation code that someone gave this person.
    var token = ""
    var name = ""
    var about = ""
    var inviteRole = "steward"
    /// One key for each change until one succeeds. The change is in the name, so editing it makes a new key.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: OrganizationsAPI

    init(api: OrganizationsAPI) {
        self.api = api
    }

    /// One the person no longer belongs to cannot be on screen.
    var opened: MyOrganization? { organizations?.first { $0.id == openID } }

    var canCreate: Bool {
        // The server counts UTF-16 units.
        let name = trimmed(self.name).utf16.count
        return name > 0 && name <= Self.nameLimit && trimmed(about).utf16.count <= Self.aboutLimit
    }

    /// The handle, or the web app's short form of the account ID.
    func label(of did: String) -> String { roster?.handles[did].map { "@\($0)" } ?? shortDID(did) }

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    func open(_ id: String) async {
        guard !busy else { return }
        show(id)
        await reload()
    }

    /// Leaving an organization's screen forgets its invitation code and who was about to be invited.
    func close() {
        openID = nil
        roster = nil
        code = nil
        invitee = ""
        found = nil
        lookup = nil
        inviteRole = "steward"
    }

    func edit(invitee: String) {
        guard invitee != self.invitee else { return }
        self.invitee = invitee
        found = nil
        lookup = nil
    }

    /// Finds the account that was typed, so that only a real account can be invited. The screen calls it
    /// once typing pauses.
    func lookUp() async {
        let identifier = trimmed(invitee)
        guard !identifier.isEmpty, found == nil else { return }
        lookup = "organizations.checking"
        do {
            let account = try await api.resolve(identifier)
            guard api.signedIn, identifier == trimmed(invitee) else { return }
            found = account
            lookup = nil
        } catch is CancellationError {
            // Typing went on, or the screen closed.
        } catch {
            guard api.signedIn, identifier == trimmed(invitee) else { return }
            lookup = switch (error as? RequestFailure)?.code ?? "" {
            case "IDENTITY_NOT_FOUND", "INVALID_IDENTIFIER": "organizations.notFound"
            case "OFFLINE": "member.offline"
            default: "organizations.lookupUnavailable"
            }
        }
    }

    func accept() async {
        let token = trimmed(self.token)
        guard !token.isEmpty else { return }
        await change(.join, "accept:\(token)") { key in
            try await api.accept(token: token, key: key)
        } applied: { id in
            self.token = ""
            show(id)
            notice = OrganizationsNotice(area: .top, message: "organizations.accepted")
        }
    }

    func create() async {
        guard canCreate else { return }
        let name = trimmed(self.name), about = trimmed(self.about)
        await change(.create, "create:\(name)\u{0}\(about)") { key in
            try await api.create(name: name, description: about, key: key)
        } applied: { id in
            self.name = ""
            self.about = ""
            show(id)
            notice = OrganizationsNotice(area: .top, message: "organizations.created")
        }
    }

    func invite() async {
        guard let organization = opened, organization.canAdminister, let account = found else { return }
        let role = inviteRole
        await change(.invite, "invite:\(organization.id):\(account.did):\(role)") { key in
            try await api.invite(organizationID: organization.id, did: account.did, role: role, key: key)
        } applied: { code in
            // The screen it belongs to may have closed while the server answered.
            guard openID == organization.id else { return }
            self.code = code
            invitee = ""
            found = nil
            notice = OrganizationsNotice(area: .invite, message: "organizations.invitationCreated")
        }
    }

    func changeRole(_ member: OrganizationMember, to role: String) async {
        guard let organization = opened, organization.canManage(member), role != member.role else { return }
        await change(.members, "role:\(organization.id):\(member.memberDid):\(role)") { key in
            try await api.changeRole(organizationID: organization.id, did: member.memberDid, role: role, key: key)
        } applied: { _ in
            notice = OrganizationsNotice(area: .members, message: "organizations.roleUpdated")
        }
    }

    func remove(_ member: OrganizationMember) async {
        guard let organization = opened, organization.canManage(member) else { return }
        await change(.members, "remove:\(organization.id):\(member.memberDid)") { key in
            try await api.remove(organizationID: organization.id, did: member.memberDid, key: key)
        } applied: { _ in
            notice = OrganizationsNotice(area: .members, message: "organizations.memberRemoved")
        }
    }

    private func show(_ id: String) {
        close()
        openID = id
    }

    /// One thing runs at a time.
    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        notice = nil
        return true
    }

    private func change<Answer>(_ area: OrganizationsArea, _ name: String,
                                _ request: (String) async throws -> Answer, applied: (Answer) -> Void) async {
        guard begin() else { return }
        defer { busy = false }
        let key = keys[name] ?? UUID().uuidString
        keys[name] = key
        do {
            let answer = try await request(key)
            guard api.signedIn else { return forget() }
            // Earlier attempts are settled now. Repeating one of them is a new change.
            keys = [:]
            applied(answer)
        } catch is CancellationError {
            return
        } catch {
            guard api.signedIn else { return forget() }
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            notice = OrganizationsNotice(area: area, message: OrganizationsCopy.failure(code))
            // Without a connection there is nothing new to read.
            if code == "OFFLINE" { return }
        }
        // Whatever the server answered, what this person may do can have changed.
        await read()
    }

    private func read() async {
        let id = openID
        do {
            let mine = try await api.mine()
            guard api.signedIn else { return forget() }
            organizations = mine
            loadFailure = nil
            guard let id, id == openID else { return }
            guard mine.contains(where: { $0.id == id }) else { return lose(id) }
            let members = try await api.members(id)
            // Names are a convenience: without them the list still works.
            let handles = (try? await api.handles(members.map(\.memberDid))) ?? [:]
            guard api.signedIn else { return forget() }
            if id == openID { roster = Roster(organizationID: id, members: members, handles: handles) }
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard api.signedIn else { return forget() }
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            // Removed between the two requests.
            if code == "ORGANIZATION_MEMBERSHIP_REQUIRED", let id { return lose(id) }
            // Offline keeps what was shown. Otherwise it may no longer be allowed, so none of it is offered.
            if code != "OFFLINE" { roster = nil }
            loadFailure = OrganizationsCopy.failure(code)
        }
    }

    /// A removed, missing and never-visible organization all read the same.
    private func lose(_ id: String) {
        organizations?.removeAll { $0.id == id }
        if openID == id { close() }
        notice = OrganizationsNotice(area: .top, message: "organizations.unavailable")
    }

    /// The session ended: nothing of this person stays.
    private func forget() {
        close()
        organizations = nil
        loadFailure = nil
        token = ""
        name = ""
        about = ""
        keys = [:]
        notice = OrganizationsNotice(area: .top, message: "auth.expired")
    }

    private func trimmed(_ text: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) }
}
