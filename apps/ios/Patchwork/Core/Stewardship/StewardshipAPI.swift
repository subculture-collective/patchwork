import Foundation

/// A claim on a public listing. The evidence is not read back: it is for the reviewers, so the app
/// keeps none of it.
struct ResourceClaim: Decodable, Equatable, Identifiable {
    let id, resourceURI, organizationID, organizationName, applicant, status: String
    /// Why a reviewer decided as they did.
    let reason: String?
    /// Whether this person is an owner or admin of the claiming organization.
    let canEdit: Bool?

    /// An approved claim lets them edit the listing. The server also wants the organization verified.
    var mayEdit: Bool { status == "approved" && canEdit == true }

    enum CodingKeys: String, CodingKey {
        case id = "claim_id", resourceURI = "resource_uri", organizationID = "organization_id"
        case organizationName = "organization_name", applicant = "applicant_did", status
        case reason = "decision_reason", canEdit = "can_edit"
    }
}

/// An organization's duty to keep one listing confirmed.
struct Stewardship: Decodable, Equatable, Identifiable {
    let id, organizationId, resourceUri, stewardDid, status, reconfirmDueAt: String

    /// Where it stands. A status or date this app cannot read is never taken for a known one.
    func standing(now: Date) -> StewardshipStanding {
        switch status {
        case "active":
            guard let due = PublicTime.date(reconfirmDueAt) else { return .unknown }
            return due > now ? .current : .due
        case "due": return .due
        case "expired": return .expired
        case "revoked": return .revoked
        default: return .unknown
        }
    }
}

enum StewardshipStanding: Equatable { case current, due, expired, revoked, unknown }

/// A directory listing by a member of an organization, which can be given a steward.
struct StewardedResource: Decodable, Equatable, Identifiable {
    struct Assignment: Decodable, Equatable {
        let status: String
        let stewardDid: String?
    }

    let uri, name: String
    let stewardship: Assignment?

    var id: String { uri }
    var hasSteward: Bool { stewardship.map { $0.status != "revoked" } ?? false }
}

// The server sends roles, not permissions. These repeat what it allows for each role, and a role this
// app does not know allows nothing.

extension MyOrganization {
    var canListResources: Bool { canAdminister || role == "steward" }

    func canReconfirm(_ item: Stewardship, by did: String) -> Bool {
        item.organizationId == id && ["active", "due", "expired"].contains(item.status)
            && (canAdminister || role == "steward" && item.stewardDid == did)
    }
}

extension OrganizationMember {
    var canSteward: Bool { ["owner", "admin", "steward"].contains(role) }
}

/// Claim and stewardship requests made as the signed-in person.
struct StewardshipAPI {
    let api: MemberAPI

    /// False once this person's session ended. An answer that arrives after that is not used.
    @MainActor var signedIn: Bool { api.token() != nil }

    /// The claims this person submitted. A reviewer is sent everyone's, which this app leaves out.
    func claims(of did: String) async throws -> [ResourceClaim] {
        struct Answer: Decodable { let claims: [ResourceClaim] }
        let answer: Answer = try await api.get("/organizations/resource-claims")
        return answer.claims.filter { $0.applicant == did }
    }

    func stewardships(_ organizationID: String) async throws -> [Stewardship] {
        struct Answer: Decodable { let stewardships: [Stewardship] }
        let answer: Answer = try await api.get("/organizations/stewardships",
                                               query: [URLQueryItem(name: "organizationId", value: organizationID)])
        return answer.stewardships
    }

    func resources(_ organizationID: String) async throws -> [StewardedResource] {
        struct Answer: Decodable { let resources: [StewardedResource] }
        let answer: Answer = try await api.get("/organizations/resources",
                                               query: [URLQueryItem(name: "organizationId", value: organizationID)])
        return answer.resources
    }

    // The screens read the server again after a change, so the answers to these are not used.

    func claim(uri: String, organizationID: String, evidence: String, key: String) async throws {
        struct Body: Encodable { let resourceUri, organizationId, evidence: String }
        let _: NoAnswer = try await api.send("POST", "/organizations/resource-claims",
            body: Body(resourceUri: uri, organizationId: organizationID, evidence: evidence), idempotencyKey: key)
    }

    func assign(organizationID: String, uri: String, stewardDID: String, key: String) async throws {
        struct Body: Encodable { let organizationId, resourceUri, stewardDid: String }
        let _: NoAnswer = try await api.send("POST", "/organizations/stewardships",
            body: Body(organizationId: organizationID, resourceUri: uri, stewardDid: stewardDID), idempotencyKey: key)
    }

    func reconfirm(organizationID: String, stewardshipID: String, key: String) async throws {
        struct Body: Encodable { let organizationId, stewardshipId: String }
        let _: NoAnswer = try await api.send("POST", "/organizations/stewardships/reconfirm",
            body: Body(organizationId: organizationID, stewardshipId: stewardshipID), idempotencyKey: key)
    }
}

/// Catalog keys for what the server sends.
enum StewardshipCopy {
    static func status(_ claim: String) -> String {
        switch claim {
        case "pending": "stewardship.pending"
        case "approved": "stewardship.approved"
        case "denied": "stewardship.denied"
        case "revoked": "stewardship.revoked"
        default: "stewardship.statusUnknown"
        }
    }

    /// Why a change was refused or did not arrive.
    static func failure(_ code: String, assigning: Bool = false) -> String {
        switch code {
        case "RESOURCE_ALREADY_CLAIMED": "stewardship.taken"
        case "CLAIM_PENDING": "stewardship.pendingRefused"
        case "ORGANIZATION_MANAGER_REQUIRED": "stewardship.managerRequired"
        case "PUBLIC_LISTING_NOT_FOUND": "stewardship.notPublic"
        case "STEWARDSHIP_RECONFIRM_FORBIDDEN": "stewardship.reconfirmForbidden"
        case "STEWARDSHIP_NOT_FOUND": "stewardship.gone"
        case "STEWARD_CAPABILITY_REQUIRED": "stewardship.stewardRequired"
        case "ORGANIZATION_MEMBERSHIP_REQUIRED" where assigning: "stewardship.membersRequired"
        default: OrganizationsCopy.failure(code)
        }
    }

    /// Why nothing could be read.
    static func loadFailure(_ code: String) -> String {
        let known = OrganizationsCopy.failure(code)
        return known == "member.failed" ? "stewardship.loadFailed" : known
    }
}
