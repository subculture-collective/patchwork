import Foundation

/// One notification as the server wrote it. It may say something private.
struct MemberNotification: Decodable, Equatable, Identifiable, Unprinted {
    let id, title, body, createdAt: String
    var read: Bool
    let archived: Bool
    /// Where the website leads. Only `AppLinks` may turn it into a screen.
    let actionUrl: String?
}

struct NotificationPage: Decodable, Equatable {
    let items: [MemberNotification]
    /// Counts what is not archived, whatever the filter is.
    let total: Int
    let unread: Int
    /// Missing on the last page.
    let nextCursor: String?
}

enum NotificationFilter: String, CaseIterable {
    case active = "all", unread, read, archived
}

/// Where the account's notifications go, besides this app.
struct NotificationChannels: Decodable, Equatable, Unprinted {
    struct Email: Decodable, Equatable, Unprinted {
        let address: String
        let verified: Bool
    }

    /// The account's choice. Push covers all its phones and browsers.
    let preferences: AccountPreferences.Channels
    let email: Email?
}

/// The server's answer for a registered phone. False means that it does not send to this phone yet.
struct PhoneRegistration: Decodable, Equatable {
    let deliveryAvailable: Bool
}

/// The server Apple uses for this build. The build's entitlement and the server call the same one by different names.
enum PushEnvironment: String, Encodable {
    case sandbox, production

    /// `value` is the `aps-environment` entitlement. Nil for a build without one, or with a word Apple does not have.
    init?(entitlement value: String) {
        switch value {
        case "development": self = .sandbox
        case "production": self = .production
        default: return nil
        }
    }
}

struct NotificationsAPI {
    static let page = 20
    private static let searchedPages = 10

    let api: MemberAPI

    func list(_ filter: NotificationFilter, cursor: String? = nil, limit: Int = page) async throws -> NotificationPage {
        var query = [URLQueryItem(name: "filter", value: filter.rawValue), URLQueryItem(name: "limit", value: String(limit))]
        if let cursor { query.append(URLQueryItem(name: "cursor", value: cursor)) }
        return try await api.get("/notifications", query: query)
    }

    /// The server answers no request for one notification, so this looks through the list and then the archive.
    func find(_ id: String) async throws -> MemberNotification? {
        for filter in [NotificationFilter.active, .archived] {
            var cursor: String?
            for _ in 0..<Self.searchedPages {
                let page = try await list(filter, cursor: cursor, limit: 100)
                if let found = page.items.first(where: { $0.id == id }) { return found }
                guard let next = page.nextCursor else { break }
                cursor = next
            }
        }
        return nil
    }

    func mark(_ id: String, read: Bool, key: String) async throws {
        struct Body: Encodable { let notificationId: String, read: Bool }
        let _: NoAnswer = try await api.send("POST", "/notifications/read", body: Body(notificationId: id, read: read),
                                             idempotencyKey: key)
    }

    func markAllRead(key: String) async throws {
        let _: NoAnswer = try await api.send("POST", "/notifications/read-all", body: Empty(), idempotencyKey: key)
    }

    func archive(_ id: String, key: String) async throws {
        let _: NoAnswer = try await api.send("POST", "/notifications/archive", body: ["notificationId": id],
                                             idempotencyKey: key)
    }

    func channels() async throws -> NotificationChannels { try await api.get("/notifications/channels") }

    func addEmail(_ address: String, key: String) async throws {
        let _: NoAnswer = try await api.send("POST", "/notifications/email", body: ["email": address], idempotencyKey: key)
    }

    func confirmEmail(_ token: String, key: String) async throws {
        let _: NoAnswer = try await api.send("POST", "/notifications/email/confirm", body: ["token": token],
                                             idempotencyKey: key)
    }

    func removeEmail(key: String) async throws {
        let _: NoAnswer = try await api.send("DELETE", "/notifications/email", body: Empty(), idempotencyKey: key)
    }

    /// Changes one channel of the account's preferences and leaves every other preference as it is. A retry reads
    /// them again and can send something else, so each try has its own key. Sending the same choice twice is harmless.
    func choose(_ channel: WritableKeyPath<AccountPreferences.Channels, Bool>, _ on: Bool) async throws {
        let answer: PreferencesEnvelope = try await api.get("/account/preferences")
        var next = answer.preferences
        guard next.notifications[keyPath: channel] != on else { return }
        next.notifications[keyPath: channel] = on
        let _: NoAnswer = try await api.send("PUT", "/account/preferences", body: PreferencesEnvelope(preferences: next),
                                             idempotencyKey: UUID().uuidString)
    }

    /// Registering again replaces the earlier registration, so each try has its own key.
    func register(_ installation: String, _ environment: PushEnvironment, token: String) async throws -> PhoneRegistration {
        struct Body: Encodable {
            let platform = "apns"
            let environment: PushEnvironment
            let installationId, token: String
        }
        return try await api.send("POST", "/notifications/installations",
                                  body: Body(environment: environment, installationId: installation, token: token),
                                  idempotencyKey: UUID().uuidString)
    }

    /// Whether the server had this phone for this account and removed it.
    func unregister(_ installation: String) async throws -> Bool {
        struct Answer: Decodable { let revoked: Int }
        let answer: Answer = try await api.send("DELETE", "/notifications/installations",
                                                body: ["installationId": installation], idempotencyKey: UUID().uuidString)
        return answer.revoked > 0
    }

    private struct Empty: Encodable {}
}

/// The confirmation code in `input`: the code itself, or the link from the email that holds it.
func emailToken(_ input: String) -> String? {
    var code = input.trimmingCharacters(in: .whitespacesAndNewlines)
    if code.contains("://") {
        let found = URLComponents(string: code)?.queryItems?.filter { $0.name == "emailToken" } ?? []
        guard found.count == 1, let value = found[0].value else { return nil }
        code = value
    }
    return code.wholeMatch(of: #/[A-Za-z0-9_-]{43}/#) == nil ? nil : code
}
