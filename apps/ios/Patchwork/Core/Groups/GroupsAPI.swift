import Foundation

// Roles and statuses stay as the server sent them, so an unfamiliar one is never read as a known one.
struct MemberGroup: Decodable, Equatable, Identifiable {
    let id, name, description, purpose, status, actorRole: String
    var members: [GroupMember] = []

    // These repeat what the server allows for the role it gave, to decide which buttons are drawn. A role this
    // app does not know allows nothing, and the server checks every change again.
    var canLeave: Bool { status == "active" && (actorRole == "member" || actorRole == "moderator") }
    var canModerate: Bool { status == "active" && (actorRole == "owner" || actorRole == "moderator") }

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
        struct Answer: Decodable { let handles: [String: String] }
        let others = Set(dids).subtracting([did]).sorted()
        var found: [String: String] = [:]
        // The server takes at most 50 at a time.
        for start in stride(from: 0, to: others.count, by: 50) {
            let batch = others[start..<min(start + 50, others.count)].joined(separator: ",")
            let answer: Answer = try await api.get("/identity/handles", query: [URLQueryItem(name: "dids", value: batch)])
            found.merge(answer.handles) { $1 }
        }
        return found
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

    // The screen reads the server again after a change, so the answers to these are not used.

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
