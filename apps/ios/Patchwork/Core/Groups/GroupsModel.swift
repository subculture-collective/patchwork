import Foundation
import Observation

/// Where on the screen the outcome of a request belongs.
enum GroupsArea {
    case load, groups, newGroup, closeGroup, invitation, applications, link, requests, members, invite, sent,
         newRoom, closeRoom
}

struct GroupsNotice: Equatable {
    let area: GroupsArea
    /// Nil means that the change was made.
    var code: String?

    /// The catalog key that says what happened.
    var message: String {
        guard let code else { return area == .newGroup ? "groups.created" : "groups.updated" }
        if let sentence = administration(code) ?? lifecycle(code) { return sentence }
        return switch code {
        // One sentence for private, missing, closed and blocked groups, so that they cannot be told apart.
        // A list fails as a whole, so it must not say that "this group" is the problem.
        case "GROUP_NOT_FOUND", "GROUP_CLOSED", "GROUP_MODERATED", "GROUP_PARTICIPANTS_BLOCKED", "REQUEST_NOT_VISIBLE":
            area == .load ? "member.failed" : "groups.unavailable"
        case "OWNERSHIP_TRANSFER_REQUIRED": "groups.ownerCannotLeave"
        case "GROUP_INVITATION_NOT_FOUND", "INVALID_GROUP_INVITATION": "groups.invitationUnavailable"
        case "GROUP_INVITATION_EXPIRED": "groups.invitationExpired"
        case "GROUP_JOIN_CLOSED": "groups.joinClosed"
        case "GROUP_JOIN_PENDING": "groups.joinPending"
        case "ALREADY_GROUP_MEMBER": "groups.alreadyMember"
        case "INVALID_GROUP_JOIN": "groups.joinInvalid"
        case "INVALID_GROUP_LINK": "groups.linkInvalid"
        case "ACCOUNT_MODERATED": "groups.accountRestricted"
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }

    /// The refusals of creating and closing groups and rooms. Nil leaves the sentence to the rest.
    private func lifecycle(_ code: String) -> String? {
        // A change may have been made although no answer arrived.
        let unanswered = ["OFFLINE", "REQUEST_FAILED", "INVALID_RESPONSE"].contains(code)
        if unanswered && (area == .closeRoom || area == .closeGroup) { return "groups.closeUnconfirmed" }
        return switch (code, area) {
        case ("INVALID_GROUP", .newGroup): "groups.invalid"
        case ("INVALID_GROUP_ROOM", .newRoom): "groups.roomInvalid"
        // Only a linked request can get either one while creating.
        case ("REQUEST_NOT_VISIBLE", .newGroup), ("GROUP_PARTICIPANTS_BLOCKED", .newGroup): "groups.linkRefused"
        case ("REQUEST_NOT_VISIBLE", .newRoom), ("GROUP_PARTICIPANTS_BLOCKED", .newRoom): "groups.roomLinkRefused"
        case ("GROUP_ROOM_NOT_FOUND", .closeRoom): "groups.roomGone"
        default: nil
        }
    }

    /// The refusals of changes to other people. Nil leaves the sentence to the rest.
    private func administration(_ code: String) -> String? {
        switch (code, area) {
        case ("GROUP_OWNER_REQUIRED", _): "groups.ownerRequired"
        case ("GROUP_MODERATOR_REQUIRED", _): "groups.moderatorRequired"
        case ("GROUP_ROLE_FORBIDDEN", .invite): "groups.inviteModeratorForbidden"
        case ("GROUP_ROLE_FORBIDDEN", _): "groups.roleForbidden"
        case ("INVALID_GROUP_ROLE", _): "groups.ownerRoleFixed"
        case ("GROUP_MEMBER_NOT_FOUND", _): "groups.memberGone"
        case ("GROUP_INVITATION_PENDING", _): "groups.invitePending"
        case ("ALREADY_GROUP_MEMBER", .invite): "groups.inviteMemberAlready"
        case ("INVALID_GROUP_INVITATION", .invite), ("GROUP_PARTICIPANTS_BLOCKED", .invite): "groups.inviteRefused"
        // The server answers these for this person's account and for the invited one.
        case ("ACCOUNT_DEACTIVATED", .invite), ("ACCOUNT_MODERATED", .invite): "groups.inviteAccount"
        case ("REQUEST_NOT_VISIBLE", .invite), ("REQUEST_NOT_VISIBLE", .requests): "groups.linkedRequired"
        case ("GROUP_INVITATION_NOT_FOUND", .sent): "groups.invitationGone"
        case ("GROUP_NOT_FOUND", .requests): "groups.requestUnavailable"
        default: nil
        }
    }
}

struct MyGroups: Equatable {
    let groups: [MemberGroup]
    let invitations: [GroupInvitation]
    let applications: [GroupApplication]
}

/// What the Groups screen shows one signed-in person. It holds private text, so it lives only as long as
/// that screen, and nothing in it is saved.
@MainActor @Observable
final class GroupsModel {
    /// Nil until the server has answered.
    private(set) var data: MyGroups?
    /// The group behind the shared link.
    private(set) var found: PublicGroup?
    private(set) var busy = false
    private(set) var notice: GroupsNotice?
    private(set) var link = ""
    private(set) var introduction = ""
    /// An invitation token works like a password.
    var token = ""
    /// The group being written, or nil when none is.
    var newGroup: GroupForm?
    private(set) var linkable = LinkableRequests.loading
    private var handles: [String: String] = [:]
    /// One key for each change until one succeeds. The change is in the name, so editing it makes a new key.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: GroupsAPI

    init(api: GroupsAPI) {
        self.api = api
    }

    func name(of did: String) -> String { handles[did] ?? shortDID(did) }

    /// Another link must not keep the last group or what was written to it.
    func edit(link: String) {
        guard link != self.link else { return }
        self.link = link
        found = nil
        introduction = ""
    }

    /// The server refuses control characters, so a line break becomes a space. It counts UTF-16 units.
    func edit(introduction: String) {
        var text = "", length = 0
        for scalar in introduction.unicodeScalars {
            let kept: Unicode.Scalar = scalar.properties.generalCategory == .control ? " " : scalar
            length += kept.utf16.count
            if length > 1000 { break }
            text.unicodeScalars.append(kept)
        }
        self.introduction = text
    }

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    func find() async {
        guard begin() else { return }
        defer { busy = false }
        guard let id = sharedGroupID(link) else {
            found = nil
            notice = GroupsNotice(area: .link, code: "INVALID_GROUP_LINK")
            return
        }
        do { found = try await api.publicGroup(id) } catch {
            found = nil
            fail(.link, error)
            return
        }
        // Membership and pending requests decide whether applying is offered.
        await read()
    }

    /// Opens the group behind a link, and returns it when it is one of this person's own active groups. Otherwise the
    /// link is in its field and the group's public page is looked up, as if it had been pasted.
    func show(_ id: String) async -> MemberGroup? {
        edit(link: id)
        await reload()
        if let own = data?.groups.first(where: { $0.id == id && $0.status == "active" }) { return own }
        await find()
        return nil
    }

    func respond(accept: Bool) async {
        let token = self.token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !token.isEmpty else { return }
        await change(.invitation, "invitation:\(accept):\(token)", applied: { self.token = "" }) {
            try await api.respond(token: token, accept: accept, key: $0)
        }
    }

    func apply() async {
        let text = introduction.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let group = found, !text.isEmpty else { return }
        await change(.link, "apply:\(group.id):\(text)", applied: { self.introduction = "" }) {
            try await api.apply(groupID: group.id, introduction: text, key: $0)
        }
    }

    func withdraw(_ application: GroupApplication) async {
        await change(.applications, "withdraw:\(application.id)") { try await api.withdraw(application, key: $0) }
    }

    func leave(_ group: MemberGroup) async {
        await change(.groups, "leave:\(group.id)") { try await api.leave(groupID: group.id, key: $0) }
    }

    func startGroup() async {
        newGroup = GroupForm()
        await loadLinkable()
    }

    func loadLinkable() async {
        if linkable == .failed { linkable = .loading }
        linkable = await api.linkable(after: linkable)
        // A request that can no longer be linked is not left chosen.
        if let link = newGroup?.link, !linkable.offers(link) { newGroup?.link = "" }
    }

    func createGroup() async {
        guard let form = newGroup, form.complete else { return }
        let name = "create:\([form.name, form.description, form.purpose, form.visibility, form.link])"
        await change(.newGroup, name, applied: { newGroup = nil }) { try await api.create(form, key: $0) }
        // What can be linked is no longer what was listed.
        if notice?.message == "groups.linkRefused" { await loadLinkable() }
    }

    func close(_ group: MemberGroup) async {
        guard data?.groups.contains(where: { $0.id == group.id && $0.canClose }) == true else { return }
        await change(.closeGroup, "close:\(group.id)") { try await api.close(groupID: group.id, key: $0) }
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
        } catch {
            fail(area, error)
            // Without a connection there is nothing new to read.
            if notice == nil || notice?.code == "OFFLINE" { return }
            if area == .link && notice?.code == "GROUP_NOT_FOUND" { found = nil }
        }
        // Whatever the server answered, what this person may do can have changed.
        await read()
    }

    private func read() async {
        do {
            let mine = try await api.memberships()
            let applications = try await api.applications()
            data = MyGroups(groups: mine.groups, invitations: mine.invitations, applications: applications)
            // Names are a convenience: without them the list still works.
            if let named = try? await api.handles(mine.invitations.map(\.invitedByDid)) {
                handles.merge(named) { $1 }
            }
        } catch is CancellationError {
            // The screen closed.
        } catch {
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            // Offline keeps what was shown. A refusal may mean that it can no longer be seen.
            if code != "OFFLINE" { data = nil }
            // Why a change was refused matters more than the read failing after it.
            if notice?.code == nil { notice = GroupsNotice(area: .load, code: code) }
        }
    }

    /// Says why, unless the screen closed.
    private func fail(_ area: GroupsArea, _ error: Error) {
        if error is CancellationError { return }
        notice = GroupsNotice(area: area, code: (error as? RequestFailure)?.code ?? "REQUEST_FAILED")
    }
}
