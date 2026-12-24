import Foundation
import Observation

/// What happened to a change. A notice about one message is shown with that message.
struct ChatNotice: Equatable {
    /// A catalog key.
    let key: String
    var message: String?
}

/// One open conversation. Its messages and the unsent text are held here only. They go when the screen is
/// popped, which releases this object, when the session ends, or when the server no longer shows the
/// conversation to this person. Another tab or app in front keeps them.
@MainActor @Observable
final class ChatModel: CustomReflectable {
    /// How long the open screen reads again by itself, before it waits for the member.
    static let refreshSeconds = 600
    static let pageSize = 30
    /// Counted as the server counts it, in UTF-16 units.
    static let messageLimit = 2000

    /// Nil until the server has shown the conversation to this person, and again once it no longer does.
    private(set) var conversation: ChatConversation?
    /// Verified handles of the people in it, by account. One without a handle is not here.
    private(set) var handles: [String: String] = [:]
    /// Oldest first, with nothing missing between the first and the last.
    private(set) var messages: [ChatMessage] = []
    /// What to ask for older messages with.
    private(set) var older: Int?
    private(set) var loadingOlder = false
    private(set) var olderFailed = false
    /// A catalog key that says why there is nothing to show.
    private(set) var loadFailure: String?
    /// The messages on screen could not be checked and may be out of date.
    private(set) var stale = false
    private(set) var paused = false
    private(set) var sending = false
    private(set) var changing = false
    /// The last send got no answer, so the next one repeats its key.
    private(set) var unconfirmed = false
    private(set) var notice: ChatNotice?
    /// How many messages the server has confirmed since the screen opened.
    private(set) var sentCount = 0
    /// Goes up each time the member asks to start over.
    private(set) var restarts = 0
    var draft = ""

    /// The conversation could not be kept: only the member can ask again.
    @ObservationIgnored private var lost = false
    /// The server's answer to opening, kept while the rest of it is still being read.
    @ObservationIgnored private var id: String?
    /// The accounts whose handle the server has answered for.
    @ObservationIgnored private var lookedUp: Set<String> = []
    @ObservationIgnored private var sendKey: String?
    /// One key for each removal or report until the server has answered for it.
    @ObservationIgnored private var changeKeys: [String: String] = [:]
    @ObservationIgnored private var readThrough = 0
    /// The newest message there was when the conversation opened.
    @ObservationIgnored private var openedAt = 0
    /// Messages that stayed on screen.
    @ObservationIgnored private var seen: Set<String> = []
    @ObservationIgnored private var marking = false
    /// Only the answer to the newest read is shown.
    @ObservationIgnored private var asked = 0
    /// Goes up when everything is forgotten. An answer from before that is dropped.
    @ObservationIgnored private var generation = 0
    private let api: ChatAPI
    private let target: ChatTarget
    private let pause: (Duration) async throws -> Void

    init(api: ChatAPI, target: ChatTarget,
         pause: @escaping (Duration) async throws -> Void = { try await Task.sleep(for: $0) }) {
        self.api = api
        self.target = target
        self.pause = pause
    }

    /// A dump of this object shows nothing of the conversation.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    var loading: Bool { conversation == nil && loadFailure == nil }
    var kind: ChatKind? { conversation?.known }
    var text: String { draft.trimmingCharacters(in: .whitespacesAndNewlines) }
    var canSend: Bool {
        conversation != nil && !sending && !changing && !text.isEmpty && text.utf16.count <= Self.messageLimit
    }
    /// Messages from the other person since the screen opened.
    var arrived: Int { messages.filter { $0.sequence > openedAt && !own($0) }.count }
    /// The first message this person has not read.
    var firstUnread: String? { messages.first { $0.sequence > readThrough && !own($0) }?.id }

    func own(_ message: ChatMessage) -> Bool { message.authorDid == api.did }
    /// This account's handle with its "@", or nil when the server knows none.
    func handle(of did: String) -> String? { handles[did].map { "@\($0)" } }

    /// Reads now and then every 10 seconds, for `refreshSeconds`. It ends when its task is cancelled: the
    /// screen is out of sight, or the app left the foreground.
    func watch() async {
        paused = false
        var waited = 0
        while !Task.isCancelled && !lost {
            // A change reads for itself when it is done.
            if !sending && !changing { await read() }
            if lost { return }
            if waited >= Self.refreshSeconds {
                paused = true
                return
            }
            // A long history takes several requests to read again, so it is read less often.
            let wait = 10 * max(1, (messages.count + ChatAPI.largestPage - 1) / ChatAPI.largestPage)
            do { try await pause(.seconds(wait)) } catch { return }
            waited += wait
        }
    }

    func reload() {
        lost = false
        loadFailure = nil
        notice = nil
        restarts += 1
    }

    func loadOlder() async {
        guard older != nil, !loadingOlder else { return }
        loadingOlder = true
        olderFailed = false
        await read()
    }

    func send() async {
        guard canSend, let id = conversation?.id else { return }
        let text = self.text, started = generation, retrying = unconfirmed
        let key = sendKey ?? Self.newKey()
        sendKey = key
        sending = true
        notice = nil
        defer { if started == generation { sending = false } }
        var confirmed = false
        do {
            let sent = try await api.send(id, text: text, key: key)
            guard started == generation else { return }
            sendKey = nil
            unconfirmed = false
            // A key the server already used keeps the message it made then.
            if !sent.created && sent.message.text != text {
                notice = ChatNotice(key: "chat.sentEarlier")
            } else {
                draft = ""
                confirmed = true
                notice = ChatNotice(key: "chat.sent")
            }
        } catch {
            guard started == generation else { return }
            let failure = Self.failed(error)
            if Self.endsAccess(failure) { return lose(failure) }
            // The same key with other words: the first words arrived, so these were not sent.
            let earlier = failure.code == "IDEMPOTENCY_KEY_REUSED"
            // A refusal of the conversation or the message comes after the server looked for the key, so the
            // first try did not arrive either. Any other refusal of a retry says nothing about that try.
            if earlier || failure.code.hasPrefix("CHAT_") || failure.code == "INVALID_CHAT_MESSAGE"
                || (failure.changedNothing && !retrying) {
                sendKey = nil
                unconfirmed = false
                notice = ChatNotice(key: earlier ? "chat.sentEarlier" : Self.refusal(failure.code))
            } else {
                unconfirmed = true
                notice = ChatNotice(key: "chat.unconfirmed")
            }
        }
        await read()
        // The screen moves to the end once the message is on it.
        if confirmed && started == generation { sentCount += 1 }
    }

    /// Only this person's own message can be removed.
    func remove(_ message: ChatMessage) async {
        guard let id = conversation?.id,
              messages.contains(where: { $0.id == message.id && own($0) && $0.text != nil }) else { return }
        await change("remove", message.id, done: "chat.removed") { key in
            let removed = try await api.remove(message.id, in: id, key: key)
            // The text goes at once, whether or not the next read works.
            return { self.messages = self.messages.map { $0.id == removed.id ? removed : $0 } }
        }
    }

    /// Only the other person's message can be reported.
    func report(_ message: ChatMessage) async {
        guard let id = conversation?.id,
              messages.contains(where: { $0.id == message.id && !own($0) && $0.text != nil }) else { return }
        await change("report", message.id, done: "chat.reported") { key in
            try await api.report(message.id, in: id, key: key)
            return {}
        }
    }

    /// The screen calls this with the messages that stayed on it for a moment. Nothing else is marked as read,
    /// and never past an unread message that was not shown.
    func saw(_ ids: Set<String>) async {
        seen.formUnion(ids)
        // While older unread messages may not be loaded, nothing can be marked.
        guard let id = conversation?.id, !marking,
              older == nil || messages.contains(where: { $0.sequence <= readThrough }) else { return }
        var last: ChatMessage?
        for message in messages where message.sequence > readThrough && !own(message) {
            if !seen.contains(message.id) { break }
            last = message
        }
        guard let through = last else { return }
        let started = generation
        marking = true
        defer { if started == generation { marking = false } }
        do {
            let marked = try await api.markRead(id, through: through.id, key: Self.newKey())
            guard started == generation else { return }
            readThrough = max(readThrough, marked)
        } catch {
            guard started == generation else { return }
            let failure = Self.failed(error)
            if Self.endsAccess(failure) { lose(failure) }
        }
    }

    /// Makes a removal or a report. `request` answers with what to change on screen once the server agreed.
    private func change(_ step: String, _ message: String, done: String,
                        _ request: (String) async throws -> () -> Void) async {
        guard !sending, !changing else { return }
        let name = "\(step):\(message)", started = generation
        let key = changeKeys[name] ?? Self.newKey()
        changeKeys[name] = key
        changing = true
        notice = nil
        defer { if started == generation { changing = false } }
        do {
            let apply = try await request(key)
            guard started == generation else { return }
            apply()
            changeKeys[name] = nil
            notice = ChatNotice(key: done, message: message)
        } catch {
            guard started == generation else { return }
            let failure = Self.failed(error)
            if Self.endsAccess(failure) { return lose(failure) }
            if failure.changedNothing || failure.code.hasPrefix("CHAT_") {
                changeKeys[name] = nil
                notice = ChatNotice(key: Self.refusal(failure.code), message: message)
            } else {
                notice = ChatNotice(key: "chat.changeUnconfirmed", message: message)
            }
        }
        await read()
    }

    /// Reads the newest messages and every older one down to the oldest on screen, as they are now. A message
    /// removed since, however old, loses its text, and no gap can open between what was shown and what is new.
    private func read() async {
        asked += 1
        let ticket = asked, more = loadingOlder, oldest = messages.first?.sequence
        do {
            var opened = conversation
            if opened == nil {
                let found = try await api.conversation(try await opening())
                if !found.isAt(target) { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
                opened = found
            }
            guard ticket == asked, let shown = opened else { return }
            let part = try await history(of: shown.id, downTo: oldest, andOlder: more)
            // Who wrote is named as soon as it is shown.
            let people = part.messages.compactMap(\.authorDid) + [shown.counterpartDid].compactMap { $0 }
            let unnamed = Set(people).subtracting(lookedUp).subtracting([api.did])
            let found = try await names(of: unnamed)
            guard ticket == asked else { return }
            if let found {
                handles.merge(found) { $1 }
                lookedUp.formUnion(unnamed)
            }
            if conversation == nil {
                readThrough = shown.lastReadSequence
                openedAt = part.messages.last?.sequence ?? 0
            }
            conversation = shown
            messages = part.messages
            older = part.older
            if more { loadingOlder = false }
            loadFailure = nil
            stale = false
        } catch is CancellationError {
            // The screen went out of sight, or the app left the foreground.
        } catch {
            guard ticket == asked else { return }
            let failure = Self.failed(error)
            // Offline, too many requests or a server fault says nothing about who may read this.
            guard failure.status == 0 || failure.status == 429 || failure.status >= 500 else { return lose(failure) }
            if more {
                loadingOlder = false
                olderFailed = true
            }
            if conversation == nil {
                loadFailure = Self.failure(failure.code)
            } else {
                stale = true
            }
        }
    }

    private func opening() async throws -> String {
        if let id { return id }
        let opened = try await api.open(target, key: Self.newKey())
        id = opened
        return opened
    }

    /// Nil when there is nobody to ask about, or they could not be read: the conversation works without names.
    /// A refused session is never passed over.
    private func names(of dids: Set<String>) async throws -> [String: String]? {
        guard !dids.isEmpty else { return nil }
        do {
            return try await api.handles(Array(dids))
        } catch let failure as RequestFailure where ![401, 403].contains(failure.status) {
            return nil
        }
    }

    private func history(of id: String, downTo oldest: Int?,
                         andOlder: Bool) async throws -> (messages: [ChatMessage], older: Int?) {
        var page = try await api.messages(id, limit: oldest == nil ? Self.pageSize : ChatAPI.largestPage)
        var messages = page.messages
        while let oldest, let cursor = page.nextCursor, cursor > oldest {
            page = try await api.messages(id, before: cursor, limit: ChatAPI.largestPage)
            messages.insert(contentsOf: page.messages, at: 0)
        }
        var next = page.nextCursor
        // The last page can reach further back than what was on screen. That part waits to be asked for.
        if let oldest, let start = messages.firstIndex(where: { $0.sequence >= oldest }), start > 0 {
            messages.removeFirst(start)
            next = messages.first?.sequence
        }
        if andOlder, let cursor = next {
            page = try await api.messages(id, before: cursor, limit: Self.pageSize)
            messages.insert(contentsOf: page.messages, at: 0)
            next = page.nextCursor
        }
        return (messages, next)
    }

    private func lose(_ failure: RequestFailure) {
        forget()
        lost = true
        loadFailure = Self.failure(failure.code)
    }

    private func forget() {
        generation += 1
        asked += 1
        id = nil
        conversation = nil
        handles = [:]
        lookedUp = []
        messages = []
        older = nil
        loadingOlder = false
        olderFailed = false
        stale = false
        sending = false
        changing = false
        unconfirmed = false
        notice = nil
        draft = ""
        sendKey = nil
        changeKeys = [:]
        readThrough = 0
        openedAt = 0
        seen = []
        marking = false
    }

    private static func newKey() -> String { UUID().uuidString.lowercased() }

    private static func failed(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    /// A refusal that is about this person and this conversation, not about one message or one try.
    private static func endsAccess(_ failure: RequestFailure) -> Bool {
        let aboutOneMessage = ["CHAT_RATE_LIMITED", "CHAT_DUPLICATE_UNAVAILABLE", "CHAT_MESSAGE_NOT_FOUND",
                               "CHAT_MESSAGE_NOT_REDACTABLE", "CHAT_MESSAGE_NOT_REPORTABLE"]
        return [401, 403].contains(failure.status)
            || [404, 409].contains(failure.status) && aboutTheConversation(failure.code)
                && !aboutOneMessage.contains(failure.code)
    }

    /// The server says `GROUP_NOT_FOUND` about the conversation on a request to join.
    private static func aboutTheConversation(_ code: String) -> Bool {
        code.hasPrefix("CHAT_") || code == "GROUP_NOT_FOUND"
    }

    /// Why the conversation cannot be shown. Every refusal of the conversation reads the same, so none of them
    /// says what someone else did, or that there is a conversation to be kept out of.
    static func failure(_ code: String) -> String {
        aboutTheConversation(code) ? "chat.unavailable" : OffersModel.failure(code)
    }

    /// Why the server said no. Nothing was changed.
    static func refusal(_ code: String) -> String {
        switch code {
        case "CHAT_RATE_LIMITED": "chat.refusedLimit"
        case "RATE_LIMITED": "chat.refusedBusy"
        case "INVALID_CHAT_MESSAGE": "chat.refusedInvalid"
        case "CHAT_MESSAGE_NOT_REDACTABLE": "chat.refusedRemove"
        case "CHAT_MESSAGE_NOT_REPORTABLE": "chat.refusedReport"
        default: failure(code)
        }
    }
}
