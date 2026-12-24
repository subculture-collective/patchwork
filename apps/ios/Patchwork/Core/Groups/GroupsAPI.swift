import Foundation

// Roles and statuses stay as the server sent them, so an unfamiliar one is never read as a known one.
struct MemberGroup: Decodable, Equatable, Identifiable {
    let id, name, description, purpose, status, actorRole: String
    var members: [GroupMember] = []
    /// The rooms the server answered with, open and closed.
    var rooms: [GroupRoom] = []

    // These repeat what the server allows for the role it gave, to decide which buttons are drawn. A role this
    // app does not know allows nothing, and the server checks every change again.
    var canLeave: Bool { status == "active" && (actorRole == "member" || actorRole == "moderator") }
    var canModerate: Bool { status == "active" && (actorRole == "owner" || actorRole == "moderator") }
    /// Closing the group is the owner's alone.
    var canClose: Bool { status == "active" && actorRole == "owner" }

    var invitableRoles: [String] {
        guard canModerate else { return [] }
        return actorRole == "owner" ? ["member", "moderator"] : ["member"]
    }

    func canRemove(_ person: GroupMember) -> Bool {
        canModerate && (person.role == "member" || (actorRole == "owner" && person.role == "moderator"))
    }

    /// Whether this person's role can be changed, or ownership given to them.
    func canManage(_ person: GroupMember) -> Bool {
        status == "active" && actorRole == "owner" && (person.role == "member" || person.role == "moderator")
    }
}

struct GroupRoom: Decodable, Equatable, Identifiable {
    let id, name, status: String
    /// The request the room is about, if any.
    let linkedRequestUri: String?
}

/// A request the server says this person may link to a group or room.
struct LinkableRequest: Decodable, Equatable, Identifiable {
    let uri: String
    let title: String?
    let role: String
    var id: String { uri }
}

enum LinkableRequests: Equatable {
    case loading, failed
    case listed([LinkableRequest])

    /// Whether this link can be chosen. No link always can.
    func offers(_ uri: String) -> Bool {
        if case .listed(let requests) = self, requests.contains(where: { $0.uri == uri }) { return true }
        return uri.isEmpty
    }
}

/// What is being written for a new group. The limits are the server's.
struct GroupForm: Equatable {
    var name = "" { didSet { name = name.limited(to: 80) } }
    var description = "" { didSet { description = description.limited(to: 1000) } }
    var purpose = "" { didSet { purpose = purpose.limited(to: 300) } }
    var visibility = "private"
    /// Empty, or the URI of one of the listed requests.
    var link = ""

    var complete: Bool { !name.webTrimmed.isEmpty && !purpose.webTrimmed.isEmpty }
}

struct RoomForm: Equatable {
    var name = "" { didSet { name = name.limited(to: 80) } }
    var link = ""

    var complete: Bool { !name.webTrimmed.isEmpty }
}

struct GroupMember: Decodable, Equatable, Identifiable {
    let did, role: String
    var id: String { did }
}

/// An invitation that is waiting for its answer, as owners and moderators see it.
struct SentInvitation: Decodable, Equatable, Identifiable {
    let id, groupId, inviteeDid, role, expiresAt: String
}

/// The account behind a handle.
struct ResolvedAccount: Decodable, Equatable {
    let did: String
    let handle: String?
}

/// An invitation to the signed-in person. Answering it takes the token, which the list never carries.
struct GroupInvitation: Decodable, Equatable, Identifiable {
    let id, groupName, invitedByDid, role, expiresAt: String
}

/// A request to join a group.
struct GroupApplication: Decodable, Equatable, Identifiable {
    let id, groupId, groupName, requesterDid, status, expiresAt: String
    let introduction: String?
    /// The server's answer on whether the signed-in person may approve or decline it.
    let canDecide: Bool
    /// The private conversation about the request, while it is waiting. The server names it only to the
    /// applicant and to the people who decide.
    let conversationId: String?
}

/// What anyone signed in may see of a public group.
struct PublicGroup: Decodable, Equatable {
    let id, name, purpose, description: String
    let memberCount: Int
}

struct Memberships: Decodable, Equatable {
    let groups: [MemberGroup]
    let invitations: [GroupInvitation]
    let outgoingInvitations: [SentInvitation]
}

/// Group requests made as the signed-in person.
struct GroupsAPI {
    let api: MemberAPI
    let did: String

    func memberships() async throws -> Memberships { try await api.get("/groups") }

    /// Only this person's requests. A moderator's list also holds other people's, which are not kept.
    func applications() async throws -> [GroupApplication] {
        try await joinRequests().filter { $0.requesterDid == did }
    }

    /// Other people's pending requests in one group that this person may decide.
    func requests(toDecideIn groupID: String) async throws -> [GroupApplication] {
        try await joinRequests().filter {
            $0.groupId == groupID && $0.canDecide && $0.status == "pending" && $0.requesterDid != did
        }
    }

    private func joinRequests() async throws -> [GroupApplication] {
        struct Answer: Decodable { let requests: [GroupApplication] }
        let answer: Answer = try await api.get("/groups/join-requests")
        return answer.requests
    }

    func publicGroup(_ id: String) async throws -> PublicGroup {
        struct Answer: Decodable { let group: PublicGroup }
        let answer: Answer = try await api.get("/groups/details", query: [URLQueryItem(name: "groupId", value: id)])
        return answer.group
    }

    /// Verified handles of other people. An account without one is left out.
    func handles(_ dids: [String]) async throws -> [String: String] {
        try await api.handles(of: dids.filter { $0 != did })
    }

    /// The account for a handle someone typed.
    func resolve(_ identifier: String) async throws -> ResolvedAccount {
        struct Answer: Decodable { let identity: ResolvedAccount }
        let answer: Answer = try await api.get("/identity/resolve", query: [URLQueryItem(name: "q", value: identifier)])
        return answer.identity
    }

    /// Answers the new invitation's token, which the server says only this once.
    func invite(groupID: String, did invitee: String, role: String, key: String) async throws -> String {
        struct Body: Encodable { let groupId, inviteeDid, role: String }
        struct Answer: Decodable {
            struct Invitation: Decodable { let token: String }
            let invitation: Invitation
        }
        let answer: Answer = try await api.send("POST", "/groups/invitations",
            body: Body(groupId: groupID, inviteeDid: invitee, role: role), idempotencyKey: key)
        return answer.invitation.token
    }

    /// The list for a link picker. A failed refresh keeps the last one.
    func linkable(after last: LinkableRequests) async -> LinkableRequests {
        struct Answer: Decodable { let requests: [LinkableRequest] }
        do {
            let answer: Answer = try await api.get("/groups/linkable-requests")
            return .listed(answer.requests)
        } catch {
            if case .listed = last { return last }
            return .failed
        }
    }

    // The screen reads the server again after a change, so the answers to these are not used.

    func create(_ form: GroupForm, key: String) async throws {
        struct Body: Encodable {
            let name, description, purpose, visibility: String
            let linkedRequestUri: String?
        }
        try await change("/groups", Body(name: form.name.webTrimmed, description: form.description.webTrimmed,
            purpose: form.purpose.webTrimmed, visibility: form.visibility,
            linkedRequestUri: form.link.isEmpty ? nil : form.link), key)
    }

    func createRoom(groupID: String, _ form: RoomForm, key: String) async throws {
        struct Body: Encodable {
            let groupId, name: String
            let linkedRequestUri: String?
        }
        try await change("/groups/rooms", Body(groupId: groupID, name: form.name.webTrimmed,
            linkedRequestUri: form.link.isEmpty ? nil : form.link), key)
    }

    func closeRoom(groupID: String, roomID: String, key: String) async throws {
        struct Body: Encodable { let groupId, roomId: String }
        try await change("/groups/room-closures", Body(groupId: groupID, roomId: roomID), key)
    }

    func close(groupID: String, key: String) async throws {
        struct Body: Encodable { let groupId: String }
        try await change("/groups/closures", Body(groupId: groupID), key)
    }

    func revoke(_ invitation: SentInvitation, key: String) async throws {
        struct Body: Encodable { let groupId, invitationId: String }
        try await change("/groups/invitation-revocations",
                         Body(groupId: invitation.groupId, invitationId: invitation.id), key)
    }

    func decide(_ request: GroupApplication, approve: Bool, key: String) async throws {
        try await joinDecision(request, approve ? "approve" : "decline", key)
    }

    func remove(groupID: String, did member: String, key: String) async throws {
        try await change("/groups/member-removals", MemberBody(groupId: groupID, memberDid: member), key)
    }

    func changeRole(groupID: String, did member: String, to role: String, key: String) async throws {
        struct Body: Encodable { let groupId, memberDid, role: String }
        try await change("/groups/role-changes", Body(groupId: groupID, memberDid: member, role: role), key)
    }

    /// The signed-in person becomes a moderator.
    func transfer(groupID: String, to member: String, key: String) async throws {
        try await change("/groups/ownership-transfers", MemberBody(groupId: groupID, memberDid: member), key)
    }

    func respond(token: String, accept: Bool, key: String) async throws {
        struct Body: Encodable { let token, action: String }
        try await change("/groups/invitation-responses", Body(token: token, action: accept ? "accept" : "reject"), key)
    }

    func apply(groupID: String, introduction: String, key: String) async throws {
        struct Body: Encodable { let groupId, introduction: String }
        try await change("/groups/join-requests", Body(groupId: groupID, introduction: introduction), key)
    }

    func withdraw(_ application: GroupApplication, key: String) async throws {
        try await joinDecision(application, "withdraw", key)
    }

    func leave(groupID: String, key: String) async throws {
        struct Body: Encodable { let groupId: String }
        try await change("/groups/departures", Body(groupId: groupID), key)
    }

    private struct MemberBody: Encodable { let groupId, memberDid: String }

    private func joinDecision(_ request: GroupApplication, _ action: String, _ key: String) async throws {
        struct Body: Encodable { let groupId, requestId, action: String }
        try await change("/groups/join-decisions",
                         Body(groupId: request.groupId, requestId: request.id, action: action), key)
    }

    private func change(_ path: String, _ body: some Encodable, _ key: String) async throws {
        let _: NoAnswer = try await api.send("POST", path, body: body, idempotencyKey: key)
    }
}

/// Catalog keys for the values the server sends.
enum GroupsCopy {
    static func role(_ role: String) -> String {
        switch role {
        case "owner": "groups.roleOwner"
        case "moderator": "groups.roleModerator"
        case "member": "groups.roleMember"
        default: "groups.roleUnknown"
        }
    }

    static func status(_ status: String) -> String {
        switch status {
        case "active": "groups.statusActive"
        case "closed": "status.closed"
        default: "status.unknown"
        }
    }

    static func application(_ status: String) -> String {
        switch status {
        case "pending": "groups.applicationPending"
        case "approved": "groups.applicationApproved"
        case "declined": "groups.applicationDeclined"
        case "withdrawn": "groups.applicationWithdrawn"
        case "expired": "groups.applicationExpired"
        default: "status.unknown"
        }
    }
}

/// The group ID in what someone pasted: an ID, or the web app's shared link, `…/groups?group=<id>`.
func sharedGroupID(_ input: String) -> String? {
    var id = input.trimmingCharacters(in: .whitespacesAndNewlines)
    if UUID(uuidString: id) == nil {
        guard let link = URLComponents(string: id) else { return nil }
        var path = link.path
        while path.hasSuffix("/") { path.removeLast() }
        guard path.hasSuffix("/groups"), let value = link.queryItems?.first(where: { $0.name == "group" })?.value else {
            return nil
        }
        id = value
    }
    return UUID(uuidString: id) == nil ? nil : id.lowercased()
}

/// The web app's short form of an account ID, for example did:plc:abcd…wxyz.
func shortDID(_ did: String) -> String {
    guard let match = did.wholeMatch(of: #/(did:[a-z]+:)(.{13,})/#) else { return did }
    return "\(match.1)\(match.2.prefix(4))…\(match.2.suffix(4))"
}
