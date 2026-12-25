import Foundation

/// One line of activity. The title and summary are the server's, in the language saved for the account.
struct InboxEntry: Decodable, Equatable, Identifiable {
    /// What the entry is about, as far as the app reads it.
    struct About: Decodable, Equatable {
        let requestUri, offerId, conversationId, kind: String?
    }

    let id, type, title, summary, actionUrl, occurredAt: String
    let readAt: String?
    let metadata: About

    var unread: Bool { readAt == nil }
}

/// Somewhere an entry leads.
enum InboxPlace: Hashable {
    case post(String), connection(String)
    case groups, organizations
    case chat(String)
    /// Something the app cannot show yet.
    case website
}

/// What one read of the inbox holds.
struct Inbox: Equatable {
    /// The server sends the newest entries only, and has no way to ask for older ones.
    static let limit = 100

    let entries: [InboxEntry]
    let unread: Int
    let connections: [Agreement]
    /// Which post each offer or ask was about.
    let offerPosts: [String: String]
    /// Verified handles of the other people. An account without one is not in it.
    let handles: [String: String]

    func connection(_ id: String) -> Agreement? { connections.first { $0.id == id } }
    func name(of did: String) -> String { handles[did].map { "@\($0)" } ?? shortDID(did) }

    /// Where `entry` leads. Its address is the website's, so only the ones listed here are followed.
    func place(_ entry: InboxEntry) -> InboxPlace? {
        let address = entry.actionUrl
        guard address.hasPrefix("/"), !address.hasPrefix("//"), let parts = URLComponents(string: address) else {
            return nil
        }
        func value(_ name: String) -> String? { parts.queryItems?.first { $0.name == name }?.value }
        switch parts.percentEncodedPath {
        case "/inbox", "/scheduling":
            if let id = value("connection"), connection(id) != nil { return .connection(id) }
            let uri = value("uri") ?? entry.metadata.requestUri ?? entry.metadata.offerId.flatMap { offerPosts[$0] }
            guard let uri, uri.wholeMatch(of: #/at://did:[^/]+/app\.patchwork\.aid\.post/[^/]+/#) != nil else {
                return nil
            }
            return .post(uri)
        case "/groups": return .groups
        case "/organizations": return .organizations
        // A kind of conversation this version does not know is left to the website.
        case "/chat":
            guard ChatKind(rawValue: entry.metadata.kind ?? "") != nil,
                  let id = entry.metadata.conversationId else { return .website }
            return .chat(id)
        case "/verification": return .website
        default: return nil
        }
    }
}

extension Agreement {
    /// A status this version of the app does not know allows nothing.
    var active: Bool { status == "active" }

    /// It names this person and the other one.
    func joins(_ did: String) -> Bool {
        requesterDid == did && counterpartDid == helperDid || helperDid == did && counterpartDid == requesterDid
    }
}

enum ConnectionStep: String {
    case complete, cancel

    /// The status the connection has afterwards.
    var status: String { self == .complete ? "completed" : "cancelled" }
}

/// Requests for the inbox, as the signed-in member. They throw `RequestFailure`. Each change takes the key that
/// the server applies once.
struct InboxAPI {
    let api: MemberAPI
    let did: String

    private var offers: OffersAPI { OffersAPI(api: api, did: did) }

    private struct Listed: Decodable {
        let items: [InboxEntry]
        let unread: Int
    }
    private struct Read: Encodable { let itemId: String }
    private struct Marked: Decodable { let itemId, readAt: String }
    private struct Change: Encodable { let connectionId, action: String }
    private struct Changed: Decodable { let connection: Agreement }

    /// The accepted connections, and which post each offer or ask was about.
    func connections() async throws -> (all: [Agreement], offerPosts: [String: String]) {
        let mine = try await offers.mine()
        // A connection that does not name this person is never shown.
        try confirm(mine.connections.allSatisfy { $0.joins(did) })
        return (mine.connections, Dictionary(mine.offers.map { ($0.id, $0.requestUri) }) { $1 })
    }

    /// The entries, newest first, and how many of them are unread.
    func entries(unreadOnly: Bool) async throws -> (items: [InboxEntry], unread: Int) {
        let listed: Listed = try await api.get("/inbox", query: [URLQueryItem(name: "unread", value: String(unreadOnly))])
        return (listed.items, listed.unread)
    }

    func handles(_ connections: [Agreement]) async throws -> [String: String] {
        try await api.handles(of: connections.map(\.counterpartDid))
    }

    /// The post a connection is about, or nil when the server does not show it to this person.
    func post(_ uri: String) async throws -> AidPost? {
        try await offers.post(uri)
    }

    func markRead(_ id: String, key: String) async throws {
        let marked: Marked = try await api.send("POST", "/inbox/read", body: Read(itemId: id), idempotencyKey: key)
        try confirm(marked.itemId == id)
    }

    func change(_ id: String, _ step: ConnectionStep, key: String) async throws {
        let changed: Changed = try await api.send("POST", "/coordination/connections",
                                                  body: Change(connectionId: id, action: step.rawValue),
                                                  idempotencyKey: key)
        try confirm(changed.connection.id == id && changed.connection.status == step.status)
    }

    /// An answer about something else than what was asked proves nothing.
    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
