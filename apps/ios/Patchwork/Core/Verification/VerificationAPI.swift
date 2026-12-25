import Foundation

/// Who or what can be verified.
enum VerificationSubject: String, CaseIterable, Identifiable {
    case volunteer, organization, resource

    var id: Self { self }

    /// The kind of evidence the web app names for each.
    var evidenceKind: String {
        switch self {
        case .volunteer: "identity"
        case .organization: "organization-registration"
        case .resource: "service-authorization"
        }
    }

    /// Whether this role in an organization lets someone apply for it. The server still decides.
    func allows(_ organization: MyOrganization) -> Bool {
        switch self {
        case .volunteer: false
        case .organization: organization.canAdminister
        case .resource: organization.canListResources
        }
    }
}

struct VerificationApplication: Decodable, Equatable, Identifiable {
    let id, applicantDid, subjectType, subjectRef, status, submittedAt: String
    let organizationId, expiresAt: String?

    /// Nil for a kind this app does not know.
    var subject: VerificationSubject? { VerificationSubject(rawValue: subjectType) }
}

/// The note is what a reviewer answered.
struct VerificationAppeal: Decodable, Equatable {
    let applicationId, status: String
    let resolutionNote: String?
}

/// A request to show an exact address. The server sends the address back too, and the app leaves it
/// there: none of its fields are read.
struct AddressRequest: Decodable, Equatable, Identifiable {
    let id, organizationId, resourceUri, applicantDid, status: String
    let decisionReason, approvalExpiresAt: String?
}

/// What the server has on the member's own verification.
struct VerificationRecord: Equatable {
    let applications: [VerificationApplication]
    let appeals: [VerificationAppeal]
    let addresses: [AddressRequest]

    // These repeat the server's rules. It still decides every request, and a status this app does not
    // know allows nothing.

    private static let open: Set = ["pending", "under-review"]

    func canAppeal(_ item: VerificationApplication) -> Bool {
        ["denied", "revoked", "expired"].contains(item.status)
            && !appeals.contains { $0.applicationId == item.id && Self.open.contains($0.status) }
    }

    /// A year's approval is renewed with a new application, and there can be one open one per subject.
    func canRenew(_ item: VerificationApplication) -> Bool {
        ["approved", "expired"].contains(item.status) && item.subject != nil && !applications.contains {
            $0.subjectType == item.subjectType && $0.subjectRef == item.subjectRef && Self.open.contains($0.status)
        }
    }
}

struct ApplicationBody: Encodable, Equatable {
    struct Evidence: Encodable, Equatable {
        let kind, label: String
        let issuer, attachmentId, privateNotes: String?

        enum CodingKeys: CodingKey { case kind, label, issuer, issuedAt, attachmentId, privateNotes }

        // The server wants each of these named, also when there is nothing to put in it.
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(kind, forKey: .kind)
            try values.encode(label, forKey: .label)
            try values.encode(issuer, forKey: .issuer)
            try values.encodeNil(forKey: .issuedAt)
            try values.encode(attachmentId, forKey: .attachmentId)
            try values.encode(privateNotes, forKey: .privateNotes)
        }
    }

    let subjectType: String
    let organizationId, resourceUri: String?
    let evidence: [Evidence]
}

struct AppealBody: Encodable, Equatable {
    let applicationId, reason: String
}

struct ExactAddressBody: Encodable, Equatable {
    let organizationId, resourceUri, streetAddress: String
    let latitude, longitude: Double
    let confidentialFacility: Bool
}

/// The member's own verification requests. They throw `RequestFailure`.
struct VerificationAPI {
    let api: MemberAPI

    /// False once this person's session ended. An answer that arrives after that is not used.
    @MainActor var signedIn: Bool { api.token() != nil }

    private struct Created: Decodable { let id, status: String }

    /// A reviewer is sent only their own here too, and anything else is left out.
    func mine(_ did: String) async throws -> VerificationRecord {
        struct Answer: Decodable {
            let applications: [VerificationApplication]
            let appeals: [VerificationAppeal]
            let exactAddressRequests: [AddressRequest]
        }
        let answer: Answer = try await api.get("/verification/mine")
        return VerificationRecord(applications: answer.applications.filter { $0.applicantDid == did },
                                  appeals: answer.appeals,
                                  addresses: answer.exactAddressRequests.filter { $0.applicantDid == did })
    }

    func apply(_ body: ApplicationBody, key: String) async throws {
        struct Answer: Decodable { let application: Created }
        let _: Answer = try await api.send("POST", "/verification/applications", body: body, idempotencyKey: key)
    }

    func appeal(_ body: AppealBody, key: String) async throws {
        struct Answer: Decodable { let appeal: Created }
        let _: Answer = try await api.send("POST", "/verification/appeals", body: body, idempotencyKey: key)
    }

    /// Returns the status the request got: the server sets a confidential facility aside at once.
    func requestAddress(_ body: ExactAddressBody, key: String) async throws -> String {
        struct Answer: Decodable { let request: Created }
        let answer: Answer = try await api.send("POST", "/verification/exact-address/requests", body: body,
                                                idempotencyKey: key)
        return answer.request.status
    }
}

/// Catalog keys for what the server sends.
enum VerificationCopy {
    static func status(_ status: String) -> String {
        switch status {
        case "pending": "verification.statusPending"
        case "under-review": "verification.statusUnderReview"
        case "approved": "verification.statusApproved"
        case "denied": "verification.statusDenied"
        case "revoked": "verification.statusRevoked"
        case "expired": "verification.statusExpired"
        case "upheld": "verification.statusUpheld"
        case "rejected": "verification.statusRejected"
        case "quarantined": "verification.statusQuarantined"
        default: "verification.statusUnknown"
        }
    }

    static func subject(_ subject: VerificationSubject?) -> String {
        switch subject {
        case .volunteer: "verification.volunteer"
        case .organization: "verification.organization"
        case .resource: "verification.resource"
        case nil: "verification.subjectUnknown"
        }
    }

    static func failure(_ code: String) -> String {
        switch code {
        case "INVALID_VERIFICATION_APPLICATION", "INVALID_VERIFICATION_SUBJECT", "INVALID_VERIFICATION_APPEAL":
            "verification.invalid"
        case "VERIFICATION_SUBJECT_FORBIDDEN": "verification.subjectForbidden"
        case "RESOURCE_STEWARDSHIP_REQUIRED": "verification.stewardshipRequired"
        case "VERIFICATION_ATTACHMENT_NOT_CLEAN": "verification.fileNotReady"
        case "VERIFICATION_APPLICATION_OPEN": "verification.applicationOpen"
        case "VERIFICATION_APPEAL_FORBIDDEN", "VERIFICATION_APPEAL_NOT_AVAILABLE", "VERIFICATION_APPLICATION_NOT_FOUND":
            "verification.appealUnavailable"
        case "VERIFICATION_APPEAL_OPEN": "verification.appealOpen"
        case "INVALID_EXACT_PUBLIC_ADDRESS": "verification.addressInvalid"
        case "EXACT_ADDRESS_REQUEST_OPEN": "verification.addressOpen"
        default: OrganizationsCopy.failure(code)
        }
    }
}
