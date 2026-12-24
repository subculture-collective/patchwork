import Foundation
import Observation

/// How many notifications the signed-in member has not read. It belongs to that member, not to one screen.
@MainActor @Observable
final class UnreadCount {
    /// Nil until the server has said it.
    var value: Int?

    /// A failure keeps the last number, since nobody asked.
    func load(_ api: NotificationsAPI) async {
        if let page = try? await api.list(.unread, limit: 1) { value = page.unread }
    }
}

/// The member's notifications, for one open screen. Nothing in it is saved.
@MainActor @Observable
final class NotificationsModel {
    private(set) var filter = NotificationFilter.active
    /// Nil until the first answer for this filter.
    private(set) var items: [MemberNotification]?
    private(set) var total = 0
    private(set) var busy = false
    /// Catalog keys that say what happened.
    private(set) var failure: String?
    private(set) var notice: String?
    /// A page of the website that a notification leads to and this app does not have.
    private(set) var website: String?
    /// The screen that a notification opened.
    var target: LinkTarget?
    private(set) var next: String?
    let unread: UnreadCount

    /// One key for each change until it succeeds. The change itself is in the name.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: NotificationsAPI
    private let did: String

    init(api: NotificationsAPI, did: String, unread: UnreadCount) {
        self.api = api
        self.did = did
        self.unread = unread
    }

    func reload() async { await work { try await self.refresh() } }

    func show(_ filter: NotificationFilter) async {
        guard !busy, filter != self.filter else { return }
        self.filter = filter
        items = nil
        next = nil
        await reload()
    }

    func more() async {
        guard let next else { return }
        await work {
            let page = try await self.api.list(self.filter, cursor: next)
            // Something can have moved between two pages while they were read.
            let known = self.items ?? []
            self.show(page, known + page.items.filter { new in !known.contains { $0.id == new.id } })
        }
    }

    func mark(_ item: MemberNotification, read: Bool) async {
        await change(Self.markName(item.id, read), done: read ? "notifications.markedRead" : "notifications.markedUnread") {
            try await self.api.mark(item.id, read: read, key: $0)
        }
    }

    func markAllRead() async {
        await change("readAll", done: "notifications.markedAll") { try await self.api.markAllRead(key: $0) }
    }

    func archive(_ item: MemberNotification) async {
        await change("archive:\(item.id)", done: "notifications.archived") {
            try await self.api.archive(item.id, key: $0)
        }
    }

    /// Opens what a notification in the list is about, and marks it read.
    func open(_ item: MemberNotification) async { await work { await self.go(item) } }

    /// The person tapped a notification of the phone. The tap says only which one, so its screen comes from the
    /// member's own list. `owner` is whose notification it was, when the phone knows.
    func tapped(_ id: String, owner: String?) async {
        await work {
            let another = owner != nil && owner != self.did
            let found = another ? nil : try await self.api.find(id)
            if let found { await self.go(found) }
            try await self.refresh()
            if found == nil { self.notice = another ? "notifications.otherAccount" : "notifications.gone" }
        }
    }

    private func go(_ item: MemberNotification) async {
        let path = item.actionUrl.flatMap { $0.isEmpty ? nil : $0 }
        switch path.flatMap(AppLinks.notificationTarget) {
        case .notifications?: break
        case nil, .settings?:
            notice = path == nil ? "notifications.noScreen" : "notifications.onWebsite"
            website = path
        case let target?: self.target = target
        }
        guard !item.read else { return }
        let name = Self.markName(item.id, true)
        // The screen opens whether or not this works.
        guard (try? await api.mark(item.id, read: true, key: key(name))) != nil else { return }
        keys[name] = nil
        unread.value = unread.value.map { max(0, $0 - 1) }
        if let index = items?.firstIndex(where: { $0.id == item.id }) { items?[index].read = true }
    }

    private func change(_ name: String, done: String, _ request: @escaping (String) async throws -> Void) async {
        await work {
            var said = done
            do {
                try await request(self.key(name))
                // Earlier tries are settled now. Doing one of them again is a new change.
                self.keys = [:]
            } catch let failure as RequestFailure { said = Self.message(failure.code) }
            // Whatever the server answered, its list is what counts.
            try await self.refresh()
            self.notice = said
        }
    }

    private func refresh() async throws {
        let page = try await api.list(filter)
        show(page, page.items)
    }

    private func show(_ page: NotificationPage, _ items: [MemberNotification]) {
        self.items = items
        total = page.total
        unread.value = page.unread
        next = page.nextCursor
    }

    /// Runs one thing at a time. What was shown stays when the server cannot be reached.
    private func work(_ step: @MainActor () async throws -> Void) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        (failure, notice, website) = (nil, nil, nil)
        do { try await step() } catch is CancellationError {
            // The screen closed.
        } catch {
            let code = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
            failure = Self.message(code)
            // A refusal may mean that it can no longer be seen.
            if code != "OFFLINE" { items = nil }
        }
    }

    private func key(_ name: String) -> String {
        let key = keys[name] ?? UUID().uuidString
        keys[name] = key
        return key
    }

    private static func markName(_ id: String, _ read: Bool) -> String { "mark:\(id):\(read)" }

    private static func message(_ code: String) -> String {
        code == "NOTIFICATION_NOT_FOUND" ? "notifications.gone" : notificationFailure(code)
    }
}

/// The catalog key for a refusal, on the list and on the screen for email and this phone.
func notificationFailure(_ code: String) -> String {
    switch code {
    case "INVALID_NOTIFICATION_EMAIL": "notifications.emailInvalid"
    case "NOTIFICATION_EMAIL_ALREADY_REGISTERED": "notifications.emailTaken"
    case "EMAIL_DELIVERY_UNAVAILABLE": "notifications.emailUnavailable"
    case "EMAIL_VERIFICATION_DELIVERY_FAILED": "notifications.emailNotSent"
    case "EMAIL_CONFIRMATION_INVALID": "notifications.codeInvalid"
    case "INSTALLATION_OWNERSHIP_CONFLICT": "notifications.phoneTaken"
    case PushInstallation.unavailable: "notifications.phoneService"
    case "OFFLINE": "member.offline"
    case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
    case "SESSION_EXPIRED": "auth.expired"
    default: "member.failed"
    }
}
