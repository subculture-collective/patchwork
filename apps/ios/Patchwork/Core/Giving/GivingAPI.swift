import Foundation

/// The website's pages for giving and for managing gifts. The app takes no payment and starts none.
enum GivingPages {
    static func give(on webOrigin: URL) -> URL { webOrigin.appending(path: "support") }
    static func manage(on webOrigin: URL) -> URL { webOrigin.appending(path: "settings") }
}

/// The signed-in member's own gifts, as far as the app shows them. All of it is private and only ever in memory.
struct GiftHistory: Decodable, Equatable {
    /// A gift that was made once.
    struct Gift: Decodable, Equatable, Identifiable {
        let donationId, recipientName, currency, status, createdAt: String
        let amountMinor: Int
        var id: String { donationId }
    }

    struct Monthly: Decodable, Equatable, Identifiable {
        let subscriptionId, recipientName, currency, status: String
        let amountMinor: Int
        /// When it renews, or when it stops if `cancelAtPeriodEnd`.
        let currentPeriodEnd: String?
        let cancelAtPeriodEnd: Bool
        var id: String { subscriptionId }
    }

    private struct Managed: Decodable, Equatable { let recipientId: String }

    let donations: [Gift]
    let subscriptions: [Monthly]
    private let manageable: [Managed]
    /// The website has something for this member to manage.
    var canManage: Bool { !manageable.isEmpty }
}

struct GivingAPI {
    let api: MemberAPI

    func history() async throws -> GiftHistory {
        let found: GiftHistory = try await api.get("/account/support")
        // The server's amounts are US cents. Another currency must not be shown as dollars.
        let currencies = found.donations.map(\.currency) + found.subscriptions.map(\.currency)
        guard currencies.allSatisfy({ $0 == "usd" }) else { throw RequestFailure(code: "INVALID_RESPONSE") }
        return found
    }

    /// Whether the server takes gifts now. Anyone may ask, so no session is sent. Throws when it cannot be checked.
    static func enabled(over http: PrivateHTTP) async throws -> Bool {
        struct Answer: Decodable { let paymentsEnabled: Bool }
        let answer: Answer = try await http.call("GET", "/support/tiers")
        return answer.paymentsEnabled
    }
}
