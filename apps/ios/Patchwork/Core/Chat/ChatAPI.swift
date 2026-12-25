import Foundation

/// Private correspondence does not print itself: what is said, and who it is with.
protocol Unprinted: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {}

extension Unprinted {
    var description: String { "\(Self.self)(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// Where a conversation is opened from: an accepted connection, a group's room, or one that exists already,
/// such as the one about a request to join a group.
enum ChatTarget: Hashable {
    case connection(String), room(String), conversation(String)
}

/// The kinds of conversation this version of the app knows. It opens no other.
enum ChatKind: String {
    case direct, room = "group", application = "join-request"
}

/// A conversation as the server lists it.
struct ChatConversation: Decodable, Equatable, Identifiable, Unprinted {
    let id, kind: String
    /// The server's name for a room or a request to join. A direct one is named after the other person.
    let title: String
    let connectionId, roomId, counterpartDid: String?
    /// The newest message this person has read, by its place in the conversation.
    let lastReadSequence: Int

    /// Nil for a kind this version does not know, and for a direct one without its other person.
    var known: ChatKind? {
        let known = ChatKind(rawValue: kind)
        return known == .direct && counterpartDid == nil ? nil : known
    }

    func isAt(_ target: ChatTarget) -> Bool {
        switch target {
        case .connection(let id): known == .direct && connectionId == id
        case .room(let id): known == .room && roomId == id
        case .conversation(let id): self.id == id
        }
    }
}

struct ChatMessage: Decodable, Equatable, Identifiable, Unprinted {
    let id, conversationId: String
    let sequence: Int
    /// Nil once the account that wrote it is gone.
    let authorDid: String?
    let body: String?
    let status: String
    let deliveryState: String?
    let createdAt: String

    /// A removed message has no text, and one in a state this version does not know shows none.
    var text: String? { status == "active" ? body : nil }
    var removed: Bool { status == "redacted" }
}

/// Part of a conversation, oldest first.
struct ChatPage: Decodable {
    let messages: [ChatMessage]
    /// What to ask for older messages with, or nil when there are none.
    let nextCursor: Int?
}

/// Requests for conversations, as the signed-in member. They throw `RequestFailure`. Each change takes the key
/// that the server applies once.
struct ChatAPI {
    /// The most messages the server sends at once.
    static let largestPage = 100

    let api: MemberAPI
    let did: String

    private struct Open: Encodable {
        let kind: String
        var connectionId, roomId: String?
    }
    private struct Opened: Decodable { let conversation: ChatConversation }
    private struct Listed: Decodable { let conversations: [ChatConversation] }
    private struct Send: Encodable { let conversationId, clientMessageId, body: String }
    struct Sent: Decodable {
        let message: ChatMessage
        /// False when the server already had a message for this key.
        let created: Bool
    }
    private struct Mark: Encodable { let conversationId, throughMessageId: String }
    private struct Marked: Decodable {
        let conversationId: String
        let lastReadSequence: Int
    }
    private struct Named: Encodable { let conversationId, messageId: String }
    private struct Removed: Decodable { let message: ChatMessage }
    private struct Report: Encodable { let conversationId, messageId, reason: String }
    private struct Reported: Decodable {
        struct Receipt: Decodable { let id: String }
        let report: Receipt
    }

    /// The ID of the conversation at `target`. The server starts one for a connection or a room the first time.
    func open(_ target: ChatTarget, key: String) async throws -> String {
        let body: Open
        switch target {
        case .conversation(let id): return id
        case .connection(let id): body = Open(kind: ChatKind.direct.rawValue, connectionId: id)
        case .room(let id): body = Open(kind: ChatKind.room.rawValue, roomId: id)
        }
        let opened: Opened = try await api.send("POST", "/chat/conversations", body: body, idempotencyKey: key)
        try confirm(opened.conversation.isAt(target))
        return opened.conversation.id
    }

    /// The server lists only what this person may open, and says how far they have read.
    func conversation(_ id: String) async throws -> ChatConversation {
        let listed: Listed = try await api.get("/chat/conversations")
        guard let found = listed.conversations.first(where: { $0.id == id && $0.known != nil }) else {
            throw RequestFailure(code: "CHAT_CONVERSATION_NOT_FOUND", status: 404)
        }
        return found
    }

    /// Verified handles of these accounts. One without a handle is left out.
    func handles(_ dids: [String]) async throws -> [String: String] {
        try await api.handles(of: dids)
    }

    /// The newest messages, or the newest of those before `before`.
    func messages(_ conversation: String, before: Int? = nil, limit: Int) async throws -> ChatPage {
        var query = [URLQueryItem(name: "conversationId", value: conversation),
                     URLQueryItem(name: "limit", value: String(limit))]
        if let before { query.append(URLQueryItem(name: "before", value: String(before))) }
        let page: ChatPage = try await api.get("/chat/messages", query: query)
        let sequences = page.messages.map(\.sequence)
        // A page that is not what was asked for could leave a gap, or never end.
        try confirm(page.messages.allSatisfy { $0.conversationId == conversation })
        try confirm(zip(sequences, sequences.dropFirst()).allSatisfy { $0 < $1 })
        try confirm(sequences.allSatisfy { $0 < before ?? .max })
        try confirm(page.nextCursor == nil || page.nextCursor == sequences.first)
        return page
    }

    func send(_ conversation: String, text: String, key: String) async throws -> Sent {
        let sent: Sent = try await api.send("POST", "/chat/messages",
                                            body: Send(conversationId: conversation, clientMessageId: key, body: text),
                                            idempotencyKey: key)
        try confirm(sent.message.conversationId == conversation && sent.message.authorDid == did)
        return sent
    }

    /// How far this person has read afterwards.
    func markRead(_ conversation: String, through message: String, key: String) async throws -> Int {
        let marked: Marked = try await api.send("POST", "/chat/read",
                                                body: Mark(conversationId: conversation, throughMessageId: message),
                                                idempotencyKey: key)
        try confirm(marked.conversationId == conversation)
        return marked.lastReadSequence
    }

    /// The message as it is afterwards, without its text.
    func remove(_ message: String, in conversation: String, key: String) async throws -> ChatMessage {
        let removed: Removed = try await api.send("POST", "/chat/messages/redactions",
                                                  body: Named(conversationId: conversation, messageId: message),
                                                  idempotencyKey: key)
        try confirm(removed.message.id == message && removed.message.body == nil)
        return removed.message
    }

    /// The report names the message. Its text is not sent.
    func report(_ message: String, in conversation: String, key: String) async throws {
        let _: Reported = try await api.send("POST", "/chat/reports",
                                             body: Report(conversationId: conversation, messageId: message,
                                                          reason: "other"),
                                             idempotencyKey: key)
    }

    /// An answer about something else than what was asked proves nothing.
    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
