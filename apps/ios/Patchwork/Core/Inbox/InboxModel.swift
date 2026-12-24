import Foundation
import Observation

/// The open inbox: the accepted connections and the recent activity. Nothing in it is saved, and it goes away
/// when the screen closes or the session ends.
@MainActor @Observable
final class InboxModel {
    /// How many times the open screen reads again by itself, before it waits for the member.
    static let refreshLimit = 20

    /// Nil until the server has sent it and after it could not be read again. Nothing can be changed without it.
    private(set) var data: Inbox?
    /// The post of the connection on screen.
    private(set) var post: AidPost?
    private(set) var unreadOnly = false
    private(set) var busy = false
    private(set) var paused = false
    /// Catalog keys that say what happened.
    private(set) var loadFailure: String?
    private(set) var notice: String?
    /// Goes up each time the member asks to start over. The screen on top watches again when it changes.
    private(set) var restarts = 0
    /// The connection on screen, or nil for the lists.
    @ObservationIgnored private var open: String?
    /// One key for each change until the server has answered for it.
    @ObservationIgnored private var keys: [String: String] = [:]
    /// Only the answer to the newest read is shown.
    @ObservationIgnored private var asked = 0
    private let api: InboxAPI
    private let pause: () async throws -> Void

    init(api: InboxAPI, pause: @escaping () async throws -> Void = { try await Task.sleep(for: .seconds(30)) }) {
        self.api = api
        self.pause = pause
    }

    var loading: Bool { data == nil && loadFailure == nil }

    /// Reads now and then every 30 seconds, `refreshLimit` times. It ends when its task is cancelled: the
    /// screen is out of sight, or the app left the foreground.
    func watch(_ connection: String? = nil) async {
        if open != connection {
            open = connection
            post = nil
            notice = nil
        }
        paused = false
        for turn in 0...Self.refreshLimit {
            if turn > 0 {
                do { try await pause() } catch { return }
            }
            if Task.isCancelled { return }
            // A change reads for itself when it is done.
            if !busy { await read() }
        }
        paused = true
    }

    func reload() {
        notice = nil
        restarts += 1
    }

    func show(unreadOnly value: Bool) {
        guard !busy, value != unreadOnly else { return }
        unreadOnly = value
        // Entries from the other filter do not stay while the new ones are read.
        asked += 1
        data = nil
        loadFailure = nil
        reload()
    }

    /// Only an entry that is on screen can be marked.
    func markRead(_ entry: InboxEntry) async {
        guard data?.entries.contains(where: { $0.id == entry.id && $0.unread }) == true else { return }
        await perform("read:\(entry.id)", done: "inbox.markedRead", allowed: { true },
                      landed: { data in !data.entries.contains { $0.id == entry.id && $0.unread } }) {
            try await api.markRead(entry.id, key: $0)
        }
    }

    func change(_ connection: Agreement, _ step: ConnectionStep) async {
        guard data?.connection(connection.id)?.active == true else { return }
        await perform("\(step.rawValue):\(connection.id)",
                      done: step == .complete ? "inbox.completed" : "inbox.cancelled",
                      // What is on screen may be old, so the server is asked first.
                      allowed: { try await api.connections().all.contains { $0.id == connection.id && $0.active } },
                      landed: { $0.connection(connection.id)?.status == step.status }) {
            try await api.change(connection.id, step, key: $0)
        }
    }

    /// Makes a change if `allowed` still says so, reads everything again and says what happened. `landed` checks
    /// what the server sends, because the answer to a change can get lost on the way.
    private func perform(_ name: String, done: String, allowed: () async throws -> Bool, landed: (Inbox) -> Bool,
                         _ request: (String) async throws -> Void) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        notice = nil
        // A read already under way would show the state from before.
        asked += 1
        var unchecked: RequestFailure?, failure: RequestFailure?, sending = false
        do { sending = try await allowed() } catch { unchecked = Self.failed(error) }
        if sending {
            let key = keys[name] ?? UUID().uuidString
            keys[name] = key
            do {
                try await request(key)
                keys[name] = nil
            } catch {
                let refused = Self.failed(error)
                if refused.changedNothing { keys[name] = nil }
                failure = refused
            }
        }
        await read()
        if let unchecked {
            notice = OffersModel.failure(unchecked.code)
        } else if let failure, failure.changedNothing {
            notice = Self.refusal(failure.code)
        } else if let data, landed(data) {
            keys[name] = nil
            notice = done
        } else if failure != nil {
            notice = "offers.unconfirmed"
        } else if data != nil {
            notice = "offers.changed"
        } else if sending {
            notice = done
        }
    }

    private func read() async {
        asked += 1
        let ticket = asked, unreadOnly = unreadOnly, open = open
        do {
            let connections = try await api.connections()
            let entries = try await api.entries(unreadOnly: unreadOnly)
            // Names and titles are a convenience: without them the lists still work.
            let handles = try await optional { try await api.handles(connections.all) } ?? [:]
            var post: AidPost?
            if let connection = connections.all.first(where: { $0.id == open }) {
                post = try await optional { try await api.post(connection.requestUri) } ?? nil
            }
            guard ticket == asked else { return }
            data = Inbox(entries: entries.items, unread: entries.unread, connections: connections.all,
                         offerPosts: connections.offerPosts, handles: handles)
            self.post = post
            loadFailure = nil
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard ticket == asked else { return }
            // What was shown may no longer be this person's to see.
            data = nil
            post = nil
            loadFailure = OffersModel.failure(Self.failed(error).code)
        }
    }

    /// Nil when this could not be read. A refused session or account is never passed over.
    private func optional<Answer>(_ request: () async throws -> Answer) async throws -> Answer? {
        do {
            return try await request()
        } catch let failure as RequestFailure where ![401, 403].contains(failure.status) {
            return nil
        }
    }

    private static func failed(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    /// Why the server said no. Nothing was changed.
    static func refusal(_ code: String) -> String {
        switch code {
        case "CONNECTION_NOT_ACTIVE": "inbox.refusedNotActive"
        case "CONNECTION_EXPIRED": "inbox.refusedExpired"
        case "CONNECTION_NOT_FOUND": "inbox.gone"
        case "CONNECTION_FORBIDDEN": "offers.refusedForbidden"
        case "INBOX_ITEM_NOT_FOUND": "inbox.refusedEntry"
        default: OffersModel.refusal(code)
        }
    }
}
