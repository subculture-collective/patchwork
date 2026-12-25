import Foundation
import Observation

enum PushPermission { case notAsked, allowed, denied }

/// What iOS can do about notifications on this phone.
@MainActor
protocol PushPhone {
    /// Nil in a build without push. Nothing below is called then.
    var environment: PushEnvironment? { get }
    func permission() async -> PushPermission
    /// Shows the system's question. iOS asks only once.
    func ask() async -> PushPermission
    /// Asks Apple for this phone's token. The answer goes to `PushInstallation.received` or `failed`.
    func register()
    func unregister()
    /// Takes away the notifications that are already shown.
    func clearShown()
}

/// This phone's registration for notifications, and the one account it belongs to. Only that member's own choice in
/// the app starts it. Whatever ends the account's stay on the phone first tells iOS to stop, then forgets the owner.
/// Until an owner is there, iOS is told again whenever the app starts.
@MainActor @Observable
final class PushInstallation: AccountData {
    /// Apple did not answer, or the phone could not keep the choice.
    static let unavailable = "PUSH_SERVICE_UNAVAILABLE"

    private struct Saved: Codable, Equatable {
        /// A secret between this app and the server. Whoever sends it takes over what the server has for this phone,
        /// so it stays until the server confirmed that nothing is left there.
        var id: String
        var owner: String?
        /// The owner's session was refused. Their choice waits for them, but nothing arrives.
        var stopped = false
    }

    private var saved: Saved?
    /// What the server said last. Nil until it has answered since the app started.
    private(set) var registration: PhoneRegistration?
    /// The account that turned push off for all its phones and browsers, so that this phone is off too.
    private(set) var offElsewhere: String?
    /// Goes up when Apple sends another token by itself, so that an open app registers again.
    private(set) var renewals = 0
    /// Goes up when a notification arrives while the app is open.
    private(set) var arrivals = 0

    /// False while the phone cannot say what it saved, for example because it is locked.
    @ObservationIgnored private var loaded = false
    /// In memory only. Apple says not to keep a token.
    @ObservationIgnored private var lastToken: String?
    @ObservationIgnored private var waiting: [Int: CheckedContinuation<String?, Never>] = [:]
    @ObservationIgnored private var asked = 0
    private let file: ProtectedBytes
    private let phone: PushPhone
    private let patience: Duration

    init(file: ProtectedBytes, phone: PushPhone, patience: Duration = .seconds(20)) {
        self.file = file
        self.phone = phone
        self.patience = patience
    }

    /// The member who turned notifications on.
    var owner: String? { saved?.owner }
    /// Notifications for the owner can arrive now. That stays so when their session just runs out, as on the website.
    var listening: Bool { saved?.owner != nil && saved?.stopped == false }
    var isInBuild: Bool { phone.environment != nil }

    func permission() async -> PushPermission { await phone.permission() }
    func ask() async -> PushPermission { await phone.ask() }

    /// Call first, before the app has finished launching.
    func start() {
        load()
        if loaded && !listening { quiet() }
    }

    // MARK: The member's choice

    /// Call only after the member asked for it and iOS allows it. Undone when it does not succeed.
    func turnOn(_ did: String, _ api: NotificationsAPI) async throws {
        load()
        offElsewhere = nil
        do {
            let next = Saved(id: saved?.id ?? UUID().uuidString.lowercased(), owner: did)
            guard loaded, isInBuild, save(next) else { throw RequestFailure(code: Self.unavailable) }
            // The server registers a phone only for an account that wants push.
            try await api.choose(\.push, true)
            try await register(did, api)
        } catch {
            if owner == did { forget() }
            throw error
        }
    }

    /// Removes this phone only. The account's choice stays, because it also covers its other phones and browsers.
    func turnOff(_ did: String, _ api: NotificationsAPI) async {
        guard owner == did, let id = saved?.id else { return }
        forget()
        await remove(id, api)
    }

    /// Tells the server this phone's current token. Does nothing for a member who did not turn this on.
    func register(_ did: String, _ api: NotificationsAPI) async throws {
        load()
        guard owner == did, isInBuild else { return }
        if saved?.stopped == true, var next = saved {
            next.stopped = false
            guard save(next) else { throw RequestFailure(code: Self.unavailable) }
        }
        do {
            do { try await send(did, api) } catch let failure as RequestFailure
                where failure.code == "INSTALLATION_OWNERSHIP_CONFLICT" {
                // Another account registered this token before the app was deleted and installed again. Apple may
                // give out another one now.
                phone.unregister()
                try await send(did, api)
            }
        } catch let failure as RequestFailure where failure.code == "PUSH_OPT_IN_REQUIRED" {
            turnedOffElsewhere(did)
            throw failure
        }
    }

    /// The account no longer wants push anywhere.
    func turnedOffElsewhere(_ did: String) {
        guard owner == did else { return }
        forget()
        offElsewhere = did
    }

    private func send(_ did: String, _ api: NotificationsAPI) async throws {
        guard let environment = phone.environment, let token = await self.token() else {
            throw RequestFailure(code: Self.unavailable)
        }
        // The member may have signed out while the phone waited for Apple.
        guard owner == did, listening, let id = saved?.id else { return }
        lastToken = token
        let answer = try await api.register(id, environment, token: token)
        if owner == did, listening { registration = answer }
    }

    // MARK: What iOS says

    func received(_ data: Data) {
        let token = data.map { String(format: "%02x", $0) }.joined()
        if !waiting.isEmpty { return answer(token) }
        // It can still arrive after the person left.
        if loaded && !listening { return quiet() }
        if token != lastToken { renewals += 1 }
    }

    func failed() { answer(nil) }

    /// A notification arrived while the app is open. False when nobody here wants it.
    func arrived() -> Bool {
        if listening { arrivals += 1 }
        return listening
    }

    private func token() async -> String? {
        asked += 1
        let ticket = asked
        return await withCheckedContinuation { waiter in
            waiting[ticket] = waiter
            Task { [weak self, patience] in
                try? await Task.sleep(for: patience)
                self?.waiting.removeValue(forKey: ticket)?.resume(returning: nil)
            }
            phone.register()
        }
    }

    private func answer(_ token: String?) {
        let waiters = waiting.values
        waiting = [:]
        waiters.forEach { $0.resume(returning: token) }
    }

    // MARK: The account's stay on this phone

    /// Before the session goes: what still has to be asked of the server with it.
    func farewell() -> ((MemberAPI) async -> Void)? {
        guard let saved, saved.owner != nil else { return nil }
        return { [weak self] api in await self?.remove(saved.id, NotificationsAPI(api: api)) }
    }

    func forget() {
        load()
        offElsewhere = nil
        guard !loaded || saved?.owner != nil else { return }
        quiet()
        // Ending must not fail because the phone cannot save. Without a record there is no owner either.
        if let saved, save(Saved(id: saved.id)) { return }
        drop()
        loaded = true
    }

    func keepOnly(_ did: String) {
        load()
        if !loaded || (owner != nil && owner != did) { forget() }
    }

    func sessionRefused() {
        load()
        guard loaded else { return forget() }
        guard var next = saved, next.owner != nil else { return }
        quiet()
        next.stopped = true
        if !save(next) { drop() }
    }

    /// Without the server's word the ID stays, so that the next member on this phone replaces what is left there.
    private func remove(_ id: String, _ api: NotificationsAPI) async {
        guard (try? await api.unregister(id)) == true, saved?.id == id, owner == nil else { return }
        drop()
    }

    /// Nothing more is to be shown. This needs no connection.
    private func quiet() {
        registration = nil
        lastToken = nil
        answer(nil)
        guard isInBuild else { return }
        phone.unregister()
        phone.clearShown()
    }

    // MARK: The record

    private func load() {
        guard !loaded else { return }
        do {
            // A record that cannot be understood has no owner.
            saved = try file.read().flatMap { try? JSONDecoder().decode(Saved.self, from: $0) }
            loaded = true
        } catch {
            // Asked again at the next use.
        }
    }

    /// False when the phone could not keep it. Then nothing changed.
    private func save(_ next: Saved) -> Bool {
        guard let content = try? JSONEncoder().encode(next), (try? file.write(content)) != nil else { return false }
        saved = next
        return true
    }

    private func drop() {
        saved = nil
        try? file.delete()
    }
}
