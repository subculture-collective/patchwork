import Foundation

// What a reviewer of verification sees. All of it is other people's private information: none of it
// prints itself, and none of it is written to the phone.

struct ReviewApplication: Decodable, Hashable, Identifiable, Unprinted {
    let id, applicantDid, subjectType, subjectRef, status, submittedAt, updatedAt: String
    let organizationId, expiresAt: String?

    /// Nil for a kind this app does not know.
    var subject: VerificationSubject? { VerificationSubject(rawValue: subjectType) }
}

struct ReviewFile: Decodable, Hashable, Unprinted {
    enum Status: String, TransportState {
        case authorized, uploaded, scanning, retry, clean, quarantined
        case deleting = "deletion-pending", deleted, unknown

        /// The catalog key that says it.
        var words: String {
            switch self {
            case .authorized: "attachments.statusNotUploaded"
            case .uploaded: "attachments.statusWaiting"
            case .scanning: "attachments.statusScanning"
            case .retry: "attachments.statusRetry"
            case .clean: "attachments.statusReady"
            case .quarantined: "attachments.statusQuarantined"
            case .deleting, .deleted: "attachments.statusRemoving"
            case .unknown: "attachments.statusUnknown"
            }
        }
    }

    let id: String
    let status: Status

    /// Without the steps that would change nothing.
    var offered: [EvidenceChoice] {
        switch status {
        case .clean: [.quarantine, .rescan, .deleteFile]
        case .quarantined: [.rescan, .deleteFile]
        // The scan runs without being asked.
        case .uploaded, .scanning, .retry: [.quarantine, .deleteFile]
        case .authorized, .deleting, .deleted, .unknown: []
        }
    }
}

struct ReviewEvidence: Decodable, Hashable, Identifiable, Unprinted {
    enum Kind: String, TransportState {
        case identity, registration = "organization-registration", authorization = "service-authorization"
        case community = "community-reference", training, other, unknown

        var words: String {
            switch self {
            case .identity: "evidence.kindIdentity"
            case .registration: "evidence.kindRegistration"
            case .authorization: "evidence.kindAuthorization"
            case .community: "evidence.kindCommunity"
            case .training: "evidence.kindTraining"
            case .other: "evidence.kindOther"
            case .unknown: "moderation.unknown"
            }
        }
    }

    let id, applicationId, label: String
    let kind: Kind
    let issuer, issuedAt, privateNotes: String?
    let attachment: ReviewFile?
}

/// The server sends only what the applicant wrote: not the earlier decision, and no evidence.
struct ReviewAppeal: Decodable, Hashable, Identifiable, Unprinted {
    let id, applicationId, applicantDid, reason, status, submittedAt: String
}

/// A request to show an exact address, without the address.
struct ReviewAddress: Decodable, Hashable, Identifiable, Unprinted {
    let id, organizationId, resourceUri, applicantDid, status, requestedAt, updatedAt: String
    let confidentialFacility: Bool
}

/// Read only for the request that is open.
struct ExactAddress: Decodable, Hashable, Unprinted {
    let streetAddress: String
    let latitude, longitude: Double
}

/// The lists.
struct EvidenceQueue: Unprinted {
    let applications: [ReviewApplication]
    let appeals: [ReviewAppeal]
    let addresses: [ReviewAddress]
}

/// Which case to open. Opening reads it again.
enum EvidenceRef: Hashable { case application(String), appeal(String), address(String) }

/// One open case, as the server said it last.
enum EvidenceCase: Hashable, Unprinted {
    case application(ReviewApplication, [ReviewEvidence])
    case appeal(ReviewAppeal)
    case address(ReviewAddress, ExactAddress)

    var applicant: String {
        switch self {
        case .application(let item, _): item.applicantDid
        case .appeal(let item): item.applicantDid
        case .address(let item, _): item.applicantDid
        }
    }

    /// Nothing for a state that this app does not know.
    var offered: [EvidenceChoice] {
        switch self {
        case .application(let item, _):
            switch item.status {
            case _ where item.subject == nil: []
            case "pending", "under-review": [.approve, .deny]
            // Only approvals that end soon are listed.
            case "approved": [.renew, .revoke]
            default: []
            }
        case .appeal(let item):
            ["pending", "under-review"].contains(item.status) ? [.uphold, .rejectAppeal] : []
        case .address(let item, _):
            if !["pending", "quarantined"].contains(item.status) {
                []
            } else {
                // The server never publishes the address of a confidential facility.
                item.confidentialFacility ? [.rejectAddress] : [.approveAddress, .rejectAddress]
            }
        }
    }

    /// The catalog key that says who gains or loses what.
    func effect(of choice: EvidenceChoice) -> String {
        switch choice {
        case .approve: "evidence.approveEffect"
        case .deny: "evidence.denyEffect"
        case .renew: "evidence.renewEffect"
        case .revoke:
            switch self {
            case .application(let item, _) where item.subject == .volunteer: "evidence.revokeVolunteerEffect"
            case .application(let item, _) where item.subject == .organization: "evidence.revokeOrganizationEffect"
            default: "evidence.revokeListingEffect"
            }
        case .uphold: "evidence.upholdEffect"
        case .rejectAppeal: "evidence.rejectAppealEffect"
        case .approveAddress: "evidence.approveAddressEffect"
        case .rejectAddress: "evidence.rejectAddressEffect"
        case .quarantine: "evidence.quarantineEffect"
        case .rescan: "evidence.rescanEffect"
        case .deleteFile: "evidence.deleteFileEffect"
        }
    }
}

enum EvidenceChoice: Hashable {
    case approve, deny, renew, revoke
    case uphold, rejectAppeal
    case approveAddress, rejectAddress
    case quarantine, rescan, deleteFile

    var words: String {
        switch self {
        case .approve: "evidence.approve"
        case .deny: "evidence.deny"
        case .renew: "evidence.renew"
        case .revoke: "evidence.revoke"
        case .uphold: "evidence.uphold"
        case .rejectAppeal: "evidence.rejectAppeal"
        case .approveAddress: "evidence.approveAddress"
        case .rejectAddress: "evidence.rejectAddress"
        case .quarantine: "evidence.quarantine"
        case .rescan: "evidence.rescan"
        case .deleteFile: "evidence.deleteFile"
        }
    }

    /// What the server calls it.
    var action: String {
        switch self {
        case .approve, .approveAddress: "approve"
        case .deny: "deny"
        case .renew: "renew"
        case .revoke: "revoke"
        case .uphold: "upheld"
        case .rejectAppeal: "denied"
        case .rejectAddress: "reject"
        case .quarantine: "quarantine"
        case .rescan: "release-for-rescan"
        case .deleteFile: "delete"
        }
    }

    /// The state the server answers with once it has done it.
    var leads: String {
        switch self {
        case .approve, .renew, .approveAddress: "approved"
        case .deny, .rejectAppeal: "denied"
        case .revoke: "revoked"
        case .uphold: "upheld"
        case .rejectAddress: "rejected"
        case .quarantine: "quarantined"
        case .rescan: "retry"
        case .deleteFile: "deletion-pending"
        }
    }
}

/// One confirmed decision. It never changes, so sending it again after a lost answer is the same request.
/// It names the case as the reviewer saw it, and the server refuses it if that is no longer so.
struct EvidenceDecision: Unprinted {
    let path: String
    let body: [String: String]
    let leads: String
    /// The file it is about, and the state that file was in.
    var file: (id: String, was: ReviewFile.Status)?
    let key = UUID().uuidString.lowercased()

    /// The server applies it once however often it is sent. A decision about a file has no such promise.
    var repeatable: Bool { file == nil }

    init?(_ choice: EvidenceChoice, about item: EvidenceCase, file evidence: ReviewEvidence?, reason: String) {
        leads = choice.leads
        if let evidence {
            guard let attachment = evidence.attachment, attachment.offered.contains(choice) else { return nil }
            path = "/attachments/review"
            body = ["attachmentId": attachment.id, "action": choice.action, "reason": reason,
                    "expectedStatus": attachment.status.rawValue]
            file = (attachment.id, attachment.status)
            return
        }
        guard item.offered.contains(choice) else { return nil }
        switch item {
        case .application(let item, _):
            path = "/verification/decisions"
            body = ["applicationId": item.id, "action": choice.action, "reason": reason,
                    "expectedUpdatedAt": item.updatedAt]
        case .appeal(let item):
            path = "/verification/appeal-decisions"
            body = ["appealId": item.id, "decision": choice.action, "resolutionNote": reason]
        case .address(let item, _):
            path = "/verification/exact-address/decisions"
            body = ["requestId": item.id, "decision": choice.action, "reason": reason,
                    "expectedUpdatedAt": item.updatedAt]
        }
    }
}

/// A reviewer's requests. The server checks the role for each. They throw `RequestFailure`.
struct EvidenceReviewAPI {
    /// The case is not as the reviewer saw it, or is gone. Nothing was recorded.
    static let outdated: Set = [
        "VERIFICATION_APPLICATION_CHANGED", "VERIFICATION_DECISION_CONFLICT", "VERIFICATION_RENEWAL_CONFLICT",
        "VERIFICATION_APPLICATION_NOT_FOUND", "VERIFICATION_APPEAL_NOT_FOUND", "EXACT_ADDRESS_REQUEST_CHANGED",
        "EXACT_ADDRESS_REQUEST_NOT_FOUND", "ATTACHMENT_CHANGED", "ATTACHMENT_NOT_FOUND",
    ]
    static let needsAnother = "INDEPENDENT_REVIEW_REQUIRED"

    let api: MemberAPI

    private struct Cases: Decodable {
        let applications: [ReviewApplication]
        let evidence: [ReviewEvidence]
        let appeals: [ReviewAppeal]
    }
    private struct Requests: Decodable { let requests: [ReviewAddress] }
    private struct Addresses: Decodable { let requests: [ExactAddress] }

    /// False once this person's session ended. What arrives after that is not used.
    @MainActor var signedIn: Bool { api.token() != nil }

    func queue() async throws -> EvidenceQueue {
        let cases: Cases = try await api.get("/verification/review")
        let waiting: Requests = try await api.get("/verification/exact-address/review")
        return EvidenceQueue(applications: cases.applications, appeals: cases.appeals, addresses: waiting.requests)
    }

    /// Nil when it no longer waits for a decision.
    func read(_ ref: EvidenceRef) async throws -> EvidenceCase? {
        switch ref {
        case .application(let id):
            let cases: Cases = try await api.get("/verification/review")
            return cases.applications.first { $0.id == id }.map { item in
                .application(item, cases.evidence.filter { $0.applicationId == id })
            }
        case .appeal(let id):
            let cases: Cases = try await api.get("/verification/review")
            return cases.appeals.first { $0.id == id }.map(EvidenceCase.appeal)
        case .address(let id):
            struct Both: Decodable {
                let found: (ReviewAddress, ExactAddress)?

                init(from decoder: Decoder) throws {
                    let requests = try Requests(from: decoder).requests
                    let addresses = try Addresses(from: decoder).requests
                    let wanted = decoder.userInfo[.wanted] as? String
                    found = requests.firstIndex { $0.id == wanted }.map { (requests[$0], addresses[$0]) }
                }
            }
            let data = try await api.download("/verification/exact-address/review")
            let decoder = JSONDecoder()
            decoder.userInfo[.wanted] = id
            // The decoder's own error can quote what it read.
            guard let answer = try? decoder.decode(Both.self, from: data) else {
                throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
            }
            return answer.found.map { .address($0.0, $0.1) }
        }
    }

    /// The state that the server answers with.
    func decide(_ decision: EvidenceDecision) async throws -> String {
        struct Stated: Decodable { let status: String }
        struct Answer: Decodable { let application, appeal, request: Stated?; let status: String? }
        let answer: Answer = try await api.send("POST", decision.path, body: decision.body, idempotencyKey: decision.key)
        let stated = answer.application ?? answer.appeal ?? answer.request
        guard let status = stated?.status ?? answer.status else {
            throw RequestFailure(code: "INVALID_RESPONSE", status: 200)
        }
        return status
    }
}

private extension CodingUserInfoKey {
    static let wanted = CodingUserInfoKey(rawValue: "wantedRequest")!
}
