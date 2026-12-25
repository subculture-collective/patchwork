import Foundation

/// One entry of an administrator's list. The server never lists the code of an invitation or a link, only that it
/// exists.
protocol AdminItem: Decodable, Identifiable, Equatable, Unprinted {
    var id: String { get }
    /// True while the entry's address works, so that it can be taken back.
    var open: Bool { get }
}

struct InvitationLink: AdminItem {
    enum Status: String, TransportState {
        case active, expired, revoked, unknown

        var words: String {
            switch self {
            case .active: "invites.active"
            case .expired: "invites.expired"
            case .revoked: "invites.revoked"
            case .unknown: "moderation.unknown"
            }
        }
    }

    let id, expiresAt: String
    let signups: Int
    let status: Status

    enum CodingKeys: String, CodingKey { case id = "inviteId", expiresAt, signups = "successfulUseCount", status }

    var open: Bool { status == .active }
}

struct ProviderLink: AdminItem {
    enum Status: String, TransportState, CaseIterable {
        case waiting, confirmed, corrected, revoked, expired, unknown

        var words: String {
            switch self {
            case .waiting: "provider.waiting"
            case .confirmed: "provider.confirmed"
            case .corrected: "provider.corrected"
            case .revoked: "provider.revoked"
            case .expired: "provider.expired"
            case .unknown: "moderation.unknown"
            }
        }
    }

    let id, recipient, page, createdAt, expiresAt: String
    let status: Status

    enum CodingKeys: String, CodingKey { case id, recipient, page = "recipientUrl", createdAt, expiresAt, status }

    var open: Bool { status == .waiting || status == .confirmed }
}

/// An organization that receives donations.
struct DonationRecipient: AdminItem {
    enum Status: String, TransportState {
        case onboarding, active, suspended, closed, unknown

        var words: String {
            switch self {
            case .onboarding: "donations.onboarding"
            case .active: "donations.active"
            case .suspended: "donations.suspended"
            case .closed: "donations.closed"
            case .unknown: "moderation.unknown"
            }
        }
    }

    let id, name: String
    let status: Status
    /// Why they are suspended.
    let reason: String?
    let monthlyGifts: Int
    let updatedAt: String

    enum CodingKeys: String, CodingKey {
        case id = "recipientId", name = "displayName", status, reason = "suspensionReason",
             monthlyGifts = "activeMonthlyGifts", updatedAt
    }

    var open: Bool { false }

    /// The decision that is possible now. Nothing can be decided about a state from a newer server.
    func decision(_ reason: String) -> AdminAct? {
        switch status {
        case .suspended: .restore(self, reason: reason)
        case .active, .onboarding: .suspend(self, reason: reason)
        case .closed, .unknown: nil
        }
    }
}

/// What an administrator asks for, exactly as they confirm it.
enum AdminAct: Equatable, Unprinted {
    case createInvitation(hours: Int)
    case createLink(listing: String, recipient: String, page: String)
    case revokeInvitation(InvitationLink)
    case revokeLink(ProviderLink)
    case suspend(DonationRecipient, reason: String)
    case restore(DonationRecipient, reason: String)

    /// Whether it makes a new address.
    var creates: Bool {
        switch self {
        case .createInvitation, .createLink: true
        default: false
        }
    }

    func revokes(_ id: String?) -> Bool {
        switch self {
        case .revokeInvitation(let invitation): invitation.id == id
        case .revokeLink(let link): link.id == id
        default: false
        }
    }
}

/// The address that the server gives out once. Whoever has it can use it, so it is held in memory only.
struct OneTimeAddress: Equatable, Unprinted {
    /// Its entry in the list.
    let id: String
    let url: String
}

enum AdminAnswer: Equatable, Unprinted {
    case done, made(OneTimeAddress)
    /// The server kept an earlier suspension with its reason, and recorded nothing new.
    case alreadySuspended
}

/// The server checks the role for each request. None of these routes replays a change by its key.
struct AdminToolsAPI {
    /// The server runs without this service, so nothing was changed and there is no list.
    static let off: Set<String> = ["SIGNUP_INVITATIONS_UNAVAILABLE", "PAYMENTS_UNAVAILABLE"]

    let api: MemberAPI
    /// The web app, where a provider opens their link.
    let web: URL

    /// The newest 100.
    func invitations() async throws -> [InvitationLink] {
        struct Answer: Decodable { let invitations: [InvitationLink] }
        let answer: Answer = try await api.get("/admin/signup-invitations")
        return answer.invitations
    }

    /// The newest 20 for one listing.
    func links(_ listing: String) async throws -> [ProviderLink] {
        struct Answer: Decodable { let links: [ProviderLink] }
        let answer: Answer = try await api.get("/resource-corrections/links",
                                               query: [URLQueryItem(name: "resourceUri", value: listing)])
        return answer.links
    }

    func recipients() async throws -> [DonationRecipient] {
        struct Answer: Decodable { let recipients: [DonationRecipient] }
        let answer: Answer = try await api.get("/moderation/payment-recipients")
        return answer.recipients
    }

    func perform(_ act: AdminAct) async throws -> AdminAnswer {
        switch act {
        case .createInvitation(let hours):
            struct Answer: Decodable { let invitation: InvitationLink; let url: String }
            let answer: Answer = try await post("/admin/signup-invitations", ["validForHours": hours])
            return .made(try address(answer.invitation.id, answer.url))
        case .createLink(let listing, let recipient, let page):
            struct Answer: Decodable { let id, token: String }
            let answer: Answer = try await post("/resource-corrections/links", [
                "resourceUri": listing, "recipient": recipient, "recipientUrl": page])
            // The part after "#" is not sent to a server when the provider opens the page.
            return .made(try address(answer.id, web.appending(path: "confirm-listing").absoluteString
                + "#token=\(answer.token)"))
        case .revokeInvitation(let invitation):
            struct Answer: Decodable { let invitation: InvitationLink }
            let answer: Answer = try await post("/admin/signup-invitations/revoke", ["inviteId": invitation.id])
            try expect(answer.invitation.status == .revoked)
        case .revokeLink(let link):
            struct Answer: Decodable { let revoked: Bool }
            let answer: Answer = try await post("/resource-corrections/links/revoke", ["id": link.id])
            try expect(answer.revoked)
        case .suspend(let recipient, let reason):
            let now = try await decide("suspend", recipient, reason)
            try expect(now.status == .suspended)
            if now.reason != reason { return .alreadySuspended }
        case .restore(let recipient, let reason):
            try expect(try await decide("restore", recipient, reason).status != .suspended)
        }
        return .done
    }

    private func decide(_ action: String, _ recipient: DonationRecipient,
                        _ reason: String) async throws -> DonationRecipient {
        struct Answer: Decodable { let recipient: DonationRecipient }
        let answer: Answer = try await post("/moderation/payment-recipients/\(action)",
                                            ["recipientId": recipient.id, "reason": reason])
        return answer.recipient
    }

    private func post<Answer: Decodable>(_ path: String, _ body: some Encodable) async throws -> Answer {
        try await api.send("POST", path, body: body, idempotencyKey: UUID().uuidString)
    }

    private func address(_ id: String, _ url: String) throws -> OneTimeAddress {
        try expect(URL(string: url)?.host()?.isEmpty == false)
        return OneTimeAddress(id: id, url: url)
    }

    private func expect(_ answered: Bool) throws {
        if !answered { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
