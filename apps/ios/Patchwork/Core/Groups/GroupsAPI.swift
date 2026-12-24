import Foundation

// Roles and statuses stay as the server sent them, so an unfamiliar one is never read as a known one.
struct MemberGroup: Decodable, Equatable, Identifiable {
    let id, name, description, purpose, status, actorRole: String

    /// This repeats what the server allows for the role it gave. A role this app does not know allows nothing.
    var canLeave: Bool { status == "active" && (actorRole == "member" || actorRole == "moderator") }
}

/// An invitation to the signed-in person. Answering it takes the token, which the list never carries.
struct GroupInvitation: Decodable, Equatable, Identifiable {
    let id, groupName, invitedByDid, role, expiresAt: String
}

/// A request to join a group.
struct GroupApplication: Decodable, Equatable, Identifiable {
    let id, groupId, groupName, requesterDid, status, expiresAt: String
    let introduction: String?
}

/// What anyone signed in may see of a public group.
struct PublicGroup: Decodable, Equatable {
    let id, name, purpose, description: String
    let memberCount: Int
}

struct Memberships: Decodable, Equatable {
    let groups: [MemberGroup]
    let invitations: [GroupInvitation]
}

/// Group requests made as the signed-in person.
struct GroupsAPI {
    let api: MemberAPI
    let did: String

    func memberships() async throws -> Memberships { try await api.get("/groups") }

    /// Only this person's requests. A moderator's list also holds other people's, which are not kept.
    func applications() async throws -> [GroupApplication] {
        struct Answer: Decodable { let requests: [GroupApplication] }
        let answer: Answer = try await api.get("/groups/join-requests")
        return answer.requests.filter { $0.requesterDid == did }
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

    // The screen reads the server again after a change, so the answers to these are not used.

    func respond(token: String, accept: Bool, key: String) async throws {
        struct Body: Encodable { let token, action: String }
        try await change("/groups/invitation-responses", Body(token: token, action: accept ? "accept" : "reject"), key)
    }

    func apply(groupID: String, introduction: String, key: String) async throws {
        struct Body: Encodable { let groupId, introduction: String }
        try await change("/groups/join-requests", Body(groupId: groupID, introduction: introduction), key)
    }

    func withdraw(_ application: GroupApplication, key: String) async throws {
        struct Body: Encodable { let groupId, requestId, action: String }
        try await change("/groups/join-decisions",
                         Body(groupId: application.groupId, requestId: application.id, action: "withdraw"), key)
    }

    func leave(groupID: String, key: String) async throws {
        struct Body: Encodable { let groupId: String }
        try await change("/groups/departures", Body(groupId: groupID), key)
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
