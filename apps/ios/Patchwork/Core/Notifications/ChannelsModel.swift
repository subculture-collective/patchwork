import Foundation
import Observation

/// What this phone can say about notifications on it.
enum PhoneStatus {
    /// This build has no push.
    case notInBuild
    case off
    /// Off, because push was turned off for the whole account somewhere else.
    case offElsewhere
    /// Off, and the phone's settings do not allow it to be turned on.
    case denied
    case on
    /// On, but the server has not confirmed this phone since the app started.
    case unconfirmed
    /// On and registered, but Patchwork does not send to this phone yet.
    case notSent
    /// On, but turned off later in the phone's settings.
    case heldBack
}

/// Where notifications go: email for the account, and this phone. What is typed is never saved.
@MainActor @Observable
final class ChannelsModel {
    /// Nil until the first answer.
    private(set) var channels: NotificationChannels?
    /// Nil until iOS has answered.
    private(set) var permission: PushPermission?
    private(set) var busy = false
    /// Catalog keys that say what happened.
    private(set) var failure: String?
    private(set) var emailNotice: String?
    private(set) var phoneNotice: String?
    var email = "" { didSet { if email.count > 320 { email = String(email.prefix(320)) } } }
    var code = "" { didSet { if code.count > 2000 { code = String(code.prefix(2000)) } } }

    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: NotificationsAPI
    private let did: String
    private let push: PushInstallation

    init(api: NotificationsAPI, did: String, push: PushInstallation) {
        self.api = api
        self.did = did
        self.push = push
    }

    var phone: PhoneStatus? {
        guard push.isInBuild else { return .notInBuild }
        guard let permission else { return nil }
        guard push.owner == did else {
            if permission == .denied { return .denied }
            return push.offElsewhere == did ? .offElsewhere : .off
        }
        if permission == .denied { return .heldBack }
        guard let registration = push.registration else { return .unconfirmed }
        return registration.deliveryAvailable ? .on : .notSent
    }

    func reload() async { await work { try await self.refresh() } }

    /// Also when the person comes back from the phone's settings, where they may have changed something.
    func look() async { if push.isInBuild { permission = await push.permission() } }

    // MARK: Email

    func addEmail() async {
        let address = email.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !address.isEmpty else { return }
        await changeEmail("add:\(address)", done: "notifications.emailSent", on: true) {
            try await self.api.addEmail(address, key: $0)
        }
    }

    func confirmEmail() async {
        guard !busy else { return }
        guard let token = emailToken(code) else {
            emailNotice = "notifications.codeInvalid"
            return
        }
        // Mail needs a confirmed address and the account's choice. The first try at the choice may have failed.
        await changeEmail("confirm:\(token)", done: "notifications.emailConfirmed", on: true) {
            try await self.api.confirmEmail(token, key: $0)
        }
    }

    func removeEmail() async {
        await changeEmail("remove", done: "notifications.emailRemoved", on: false) {
            try await self.api.removeEmail(key: $0)
        }
    }

    private func changeEmail(_ name: String, done: String, on: Bool,
                             _ request: @escaping (String) async throws -> Void) async {
        await work {
            let key = self.keys[name] ?? UUID().uuidString
            self.keys[name] = key
            var said = done
            do {
                try await request(key)
                self.keys = [:]
                self.email = ""
                self.code = ""
                try await self.api.choose(\.email, on)
            } catch let failure as RequestFailure { said = notificationFailure(failure.code) }
            self.emailNotice = said
            try await self.refresh()
        }
    }

    // MARK: This phone

    /// The member pressed the button. Only this shows the system's question.
    func turnOn() async {
        await work {
            var allowed = await self.push.permission()
            if allowed == .notAsked { allowed = await self.push.ask() }
            self.permission = allowed
            // The screen then says what the person can do in the phone's settings.
            guard allowed == .allowed else { return }
            try await self.changePhone { try await self.push.turnOn(self.did, self.api) }
        }
    }

    func turnOff() async {
        await work {
            try await self.changePhone {
                await self.push.turnOff(self.did, self.api)
                self.phoneNotice = "notifications.phoneStopped"
            }
        }
    }

    func retry() async {
        await work { try await self.changePhone { try await self.push.register(self.did, self.api) } }
    }

    private func changePhone(_ change: () async throws -> Void) async throws {
        do { try await change() } catch let failure as RequestFailure {
            // The status says it when push is off for the whole account.
            if failure.code != "PUSH_OPT_IN_REQUIRED" { phoneNotice = notificationFailure(failure.code) }
        }
        try await refresh()
    }

    private func refresh() async throws {
        await look()
        let channels = try await api.channels()
        self.channels = channels
        if !channels.preferences.push { push.turnedOffElsewhere(did) }
    }

    private func work(_ step: @MainActor () async throws -> Void) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        (failure, emailNotice, phoneNotice) = (nil, nil, nil)
        do { try await step() } catch is CancellationError {
            // The screen closed.
        } catch { failure = notificationFailure((error as? RequestFailure)?.code ?? "REQUEST_FAILED") }
    }
}
