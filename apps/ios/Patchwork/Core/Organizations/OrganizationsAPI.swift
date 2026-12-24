import Foundation

/// An organization the signed-in person belongs to. Only these fields are read, so nothing else the
/// server might send about it is kept or shown.
struct MyOrganization: Decodable, Equatable, Identifiable {
    struct Provenance: Decodable, Equatable { let sourceUrl, lastVerifiedAt: String }
    /// Roles stay as the server sent them, so an unfamiliar one is never read as a known one.
    struct Membership: Decodable, Equatable { let role: String }

    let id, name, description, origin, nonEndorsementLabel: String
    let provenance: Provenance?
    let membership: Membership

    var role: String { membership.role }

    /// The public record it was taken from, when that is a web address.
    var sourceURL: URL? {
        guard let url = provenance.flatMap({ URL(string: $0.sourceUrl) }), ["http", "https"].contains(url.scheme) else {
            return nil
        }
        return url
    }

    // The server sends roles, not permissions. These repeat what the server allows for each role,
    // and a role this app does not know allows nothing.

    var canAdminister: Bool { role == "owner" || role == "admin" }

    func canManage(_ member: OrganizationMember) -> Bool {
        canAdminister && invitationRoles.contains(member.role) && (role == "owner" || member.role != "admin")
    }

    /// Only an owner may make someone an admin; the server refuses it from an admin.
    var assignableRoles: [String] {
        guard canAdminister else { return [] }
        return role == "owner" ? invitationRoles : invitationRoles.filter { $0 != "admin" }
    }
}

/// The roles someone can be invited with.
let invitationRoles = ["admin", "steward", "member"]

struct OrganizationMember: Decodable, Equatable, Identifiable {
    let memberDid, role: String
    var id: String { memberDid }
}

/// An account found by its handle, to invite.
struct FoundAccount: Decodable, Equatable {
    let did: String
    let handle: String?
}

/// Organization requests made as the signed-in person.
struct OrganizationsAPI {
    let api: MemberAPI

    /// False once this person's session ended. An answer that arrives after that is not used.
    @MainActor var signedIn: Bool { api.token() != nil }

    func mine() async throws -> [MyOrganization] {
        struct Answer: Decodable { let organizations: [MyOrganization] }
        let answer: Answer = try await api.get("/organizations/mine")
        return answer.organizations
    }

    func members(_ organizationID: String) async throws -> [OrganizationMember] {
        struct Answer: Decodable { let members: [OrganizationMember] }
        let answer: Answer = try await api.get("/organizations/members",
                                               query: [URLQueryItem(name: "organizationId", value: organizationID)])
        return answer.members
    }

    func handles(_ dids: [String]) async throws -> [String: String] { try await api.handles(of: dids) }

    func resolve(_ identifier: String) async throws -> FoundAccount {
        struct Answer: Decodable { let identity: FoundAccount }
        let answer: Answer = try await api.get("/identity/resolve", query: [URLQueryItem(name: "q", value: identifier)])
        return answer.identity
    }

    /// Returns the new organization's ID.
    func create(name: String, description: String, key: String) async throws -> String {
        struct Body: Encodable { let name, description: String }
        struct Answer: Decodable {
            struct Organization: Decodable { let id: String }
            let organization: Organization
        }
        let answer: Answer = try await api.send("POST", "/organizations",
            body: Body(name: name, description: description), idempotencyKey: key)
        return answer.organization.id
    }

    /// Returns the one-time invitation code. It works like a password.
    func invite(organizationID: String, did: String, role: String, key: String) async throws -> String {
        struct Body: Encodable { let organizationId, inviteeDid, role: String }
        struct Answer: Decodable { let token: String }
        let answer: Answer = try await api.send("POST", "/organizations/invitations",
            body: Body(organizationId: organizationID, inviteeDid: did, role: role), idempotencyKey: key)
        return answer.token
    }

    /// Returns the ID of the organization joined.
    func accept(token: String, key: String) async throws -> String {
        struct Body: Encodable { let token: String }
        struct Answer: Decodable { let organizationId: String }
        let answer: Answer = try await api.send("POST", "/organization-invitations/accept",
            body: Body(token: token), idempotencyKey: key)
        return answer.organizationId
    }

    // The screen reads the server again after a change, so the answers to these are not used.

    func changeRole(organizationID: String, did: String, role: String, key: String) async throws {
        struct Body: Encodable { let organizationId, memberDid, role: String }
        let _: NoAnswer = try await api.send("PUT", "/organizations/members/role",
            body: Body(organizationId: organizationID, memberDid: did, role: role), idempotencyKey: key)
    }

    func remove(organizationID: String, did: String, key: String) async throws {
        struct Body: Encodable { let organizationId, memberDid: String }
        let _: NoAnswer = try await api.send("DELETE", "/organizations/members",
            body: Body(organizationId: organizationID, memberDid: did), idempotencyKey: key)
    }
}

/// Catalog keys for the values the server sends.
enum OrganizationsCopy {
    static func role(_ role: String) -> String {
        switch role {
        case "owner": "organizations.roleOwner"
        case "admin": "organizations.roleAdmin"
        case "steward": "organizations.roleSteward"
        case "member": "organizations.roleMember"
        default: "organizations.roleUnknown"
        }
    }

    static func failure(_ code: String) -> String {
        switch code {
        case "INVITATION_NOT_ACCEPTABLE": "organizations.invitationRefused"
        case "INVITATION_EXPIRED": "organizations.invitationExpired"
        case "INVALID_INVITATION_TOKEN": "organizations.invitationInvalid"
        case "INVALID_ORGANIZATION": "organizations.invalid"
        case "ORGANIZATION_MEMBER_EXISTS": "organizations.memberExists"
        case "OWNER_ROLE_IMMUTABLE": "organizations.ownerFixed"
        case "ORGANIZATION_ROLE_FORBIDDEN", "ORGANIZATION_CAPABILITY_REQUIRED": "organizations.roleForbidden"
        case "ORGANIZATION_MEMBER_REMOVE_FORBIDDEN": "organizations.removeForbidden"
        case "ORGANIZATION_MEMBERSHIP_REQUIRED": "organizations.membershipGone"
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }
}
