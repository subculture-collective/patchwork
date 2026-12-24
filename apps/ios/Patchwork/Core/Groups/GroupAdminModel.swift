import Foundation
import Observation

/// One group's rooms and people, and what waits for an owner or moderator to decide.
struct GroupAdministration: Equatable {
    let group: MemberGroup
    /// Other people's requests to join. What they wrote is private.
    let requests: [GroupApplication]
    let sent: [SentInvitation]
}

/// A new invitation's token. The server says it once, and it works like a password.
struct IssuedInvitation: Equatable {
    let inviteeDid: String
    let token: String
}

/// What one group's screen shows one signed-in person. It holds private text and a token, so it lives
/// only as long as that screen, and nothing in it is saved.
@MainActor @Observable
final class GroupAdminModel {
    /// Nil until the server has answered, and once the group can no longer be seen.
    private(set) var data: GroupAdministration?
    private(set) var busy = false
    private(set) var notice: GroupsNotice?
    private(set) var invitee = ""
    /// The account behind what was typed.
    private(set) var account: ResolvedAccount?
    /// The catalog key that says how finding the account is going.
    private(set) var lookup: String?
    private(set) var issued: IssuedInvitation?
    /// The role to invite with.
    var role = "member"
    /// The room being written, or nil when none is.
    var newRoom: RoomForm?
    private(set) var linkable = LinkableRequests.loading
    private var handles: [String: String] = [:]
    /// One key for each change until one succeeds. The change is in the name, so editing it makes a new key.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: GroupsAPI
    private let groupID: String
    private let pause: Duration

    init(api: GroupsAPI, groupID: String, pause: Duration = .milliseconds(450)) {
        self.api = api
        self.groupID = groupID
        self.pause = pause
    }

    var did: String { api.did }

    func name(of did: String) -> String { handles[did] ?? shortDID(did) }

    func edit(invitee: String) {
        guard invitee != self.invitee else { return }
        self.invitee = invitee
        account = nil
        lookup = nil
    }

    /// The token was shown once, so it does not wait for the person to come back.
    func forgetToken() { issued = nil }

    /// Finds the account once typing pauses, so only a real account can be invited. The screen cancels the
    /// search for what was typed before.
    func lookUp() async {
        let typed = invitee
        let identifier = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !identifier.isEmpty, account == nil else { return }
        do {
            try await Task.sleep(for: pause)
            lookup = "groups.lookupChecking"
            let found = try await api.resolve(identifier)
            guard typed == invitee else { return }
            account = found
            lookup = nil
        } catch is CancellationError {
            // More was typed, or the screen closed.
        } catch {
            guard typed == invitee else { return }
            lookup = switch (error as? RequestFailure)?.code ?? "" {
            case "IDENTITY_NOT_FOUND", "INVALID_IDENTIFIER": "groups.lookupNotFound"
            case "OFFLINE": "member.offline"
            default: "groups.lookupUnavailable"
            }
        }
    }

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    func decide(_ request: GroupApplication, approve: Bool) async {
        guard data?.requests.contains(where: { $0.id == request.id }) == true else { return }
        await change(.requests, "decide:\(request.id):\(approve)") {
            try await api.decide(request, approve: approve, key: $0)
        }
    }

    func invite() async {
        guard let group = data?.group, group.canModerate, let account else { return }
        // A role chosen before this person's own role changed is not sent.
        let role = group.invitableRoles.contains(self.role) ? self.role : "member"
        await change(.invite, "invite:\(group.id):\(account.did):\(role)", applied: {
            edit(invitee: "")
        }) { key in
            let token = try await api.invite(groupID: group.id, did: account.did, role: role, key: key)
            issued = IssuedInvitation(inviteeDid: account.did, token: token)
            if let handle = account.handle { handles[account.did] = handle }
        }
    }

    func revoke(_ invitation: SentInvitation) async {
        guard data?.group.canModerate == true else { return }
        await change(.sent, "revoke:\(invitation.id)", applied: {
            // A revoked token no longer works, so it is not left on screen.
            if issued?.inviteeDid == invitation.inviteeDid { issued = nil }
        }) { try await api.revoke(invitation, key: $0) }
    }

    func changeRole(_ person: GroupMember, to role: String) async {
        guard let group = data?.group, group.canManage(person) else { return }
        await change(.members, "role:\(group.id):\(person.did):\(role)") {
            try await api.changeRole(groupID: group.id, did: person.did, to: role, key: $0)
        }
    }

    func remove(_ person: GroupMember) async {
        guard let group = data?.group, group.canRemove(person) else { return }
        await change(.members, "remove:\(group.id):\(person.did)") {
            try await api.remove(groupID: group.id, did: person.did, key: $0)
        }
    }

    func transfer(to person: GroupMember) async {
        guard let group = data?.group, group.canManage(person) else { return }
        await change(.members, "transfer:\(group.id):\(person.did)") {
            try await api.transfer(groupID: group.id, to: person.did, key: $0)
        }
    }

    func startRoom() async {
        newRoom = RoomForm()
        await loadLinkable()
    }

    func loadLinkable() async {
        if linkable == .failed { linkable = .loading }
        linkable = await api.linkable(after: linkable)
        // A request that can no longer be linked is not left chosen.
        if let link = newRoom?.link, !linkable.offers(link) { newRoom?.link = "" }
    }

    func createRoom() async {
        guard let group = data?.group, group.canModerate, let form = newRoom, form.complete else { return }
        let name = "room:\(group.id):\([form.name, form.link])"
        await change(.newRoom, name, applied: { newRoom = nil }) {
            try await api.createRoom(groupID: group.id, form, key: $0)
        }
        // What can be linked is no longer what was listed.
        if notice?.message == "groups.roomLinkRefused" { await loadLinkable() }
    }

    func closeRoom(_ room: GroupRoom) async {
        guard let group = data?.group, group.canModerate,
              group.rooms.contains(where: { $0.id == room.id && $0.status == "active" }) else { return }
        await change(.closeRoom, "closeRoom:\(group.id):\(room.id)") {
            try await api.closeRoom(groupID: group.id, roomID: room.id, key: $0)
        }
    }

    /// One thing runs at a time.
    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        notice = nil
        return true
    }

    private func change(_ area: GroupsArea, _ name: String, applied: () -> Void = {},
                        _ request: (String) async throws -> Void) async {
        guard begin() else { return }
        defer { busy = false }
        let key = keys[name] ?? UUID().uuidString
        keys[name] = key
        do {
            try await request(key)
            // Earlier attempts are settled now. Repeating one of them is a new change.
            keys = [:]
            applied()
            notice = GroupsNotice(area: area)
        } catch is CancellationError {
            return
        } catch {
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            notice = GroupsNotice(area: area, code: code)
            // Without a connection there is nothing new to read.
            if code == "OFFLINE" { return }
        }
        // Whatever the server answered, what this person may do can have changed.
        await read()
    }

    private func read() async {
        do {
            let mine = try await api.memberships()
            guard let group = mine.groups.first(where: { $0.id == groupID && $0.status == "active" }) else {
                close()
                issued = nil
                // A refusal that was just shown says more than this.
                if notice?.code == nil { notice = GroupsNotice(area: .groups, code: "GROUP_NOT_FOUND") }
                return
            }
            // Someone who may not decide is not sent for other people's requests.
            let requests = group.canModerate ? try await api.requests(toDecideIn: groupID) : []
            let sent = group.canModerate ? mine.outgoingInvitations.filter { $0.groupId == groupID } : []
            data = GroupAdministration(group: group, requests: requests, sent: sent)
            if !group.canModerate { newRoom = nil }
            // Names are a convenience: without them the lists still work.
            let people = group.members.map(\.did) + sent.map(\.inviteeDid) + requests.map(\.requesterDid)
            if let named = try? await api.handles(people) { handles.merge(named) { $1 } }
        } catch is CancellationError {
            // The screen closed.
        } catch {
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            // Offline keeps what was shown. A refusal may mean that it can no longer be seen.
            if code != "OFFLINE" { close() }
            // Why a change was refused matters more than the read failing after it.
            if notice?.code == nil { notice = GroupsNotice(area: .load, code: code) }
        }
    }

    /// An issued token stays unless the group is gone: it cannot be asked for again.
    private func close() {
        data = nil
        newRoom = nil
        edit(invitee: "")
    }
}
