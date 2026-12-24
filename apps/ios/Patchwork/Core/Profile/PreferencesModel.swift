import Foundation
import Observation

/// What `/account/preferences` holds. The values stay the server's strings, so that one this version does not
/// know is kept until the person chooses another.
struct AccountPreferences: Codable, Equatable {
    struct Channels: Codable, Equatable {
        let inApp, email, push: Bool
    }

    struct Place: Codable, Equatable {
        var sharing: String
        var noPermanentAddress: Bool
    }

    static let audiences = ["public", "authenticated", "hidden"]
    static let sharings = ["approximate", "hidden"]
    /// The languages the account can use for the interface and for notifications.
    static let languages = ["en", "es"]

    var audience: String
    var notifications: Channels
    var language: String
    var location: Place
}

private struct PreferencesEnvelope: Codable, Equatable {
    let preferences: AccountPreferences
}

/// The account preferences of one signed-in person, for their screen only.
@MainActor @Observable
final class PreferencesModel {
    /// What is on screen. Nil until the server has answered.
    private(set) var shown: AccountPreferences?
    private(set) var busy = false
    /// Why the last step failed.
    private(set) var failure: String?
    private(set) var saved = false
    private var loaded: AccountPreferences?
    @ObservationIgnored private var attempt: (body: PreferencesEnvelope, key: String)?
    private let api: MemberAPI
    /// Switches the app once the account has the new language.
    private let applyLanguage: (String) -> Void

    private static let path = "/account/preferences"

    init(api: MemberAPI, applyLanguage: @escaping (String) -> Void) {
        self.api = api
        self.applyLanguage = applyLanguage
    }

    var unsaved: Bool { shown != loaded }

    /// The catalog key that says why the last step failed.
    var failureMessage: String? {
        guard let failure else { return nil }
        return switch failure {
        case "INVALID_ACCOUNT_PREFERENCES": "preferences.refused"
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }

    func edit(_ values: AccountPreferences) {
        guard !busy, values != shown else { return }
        shown = values
        saved = false
        failure = nil
    }

    func load() async {
        guard loaded == nil, begin() else { return }
        defer { busy = false }
        do {
            let values = try await read()
            loaded = values
            shown = values
        } catch {
            fail(error)
        }
    }

    /// Saves what was edited. The language is saved when it is chosen.
    func save() async { await change(language: nil) }

    func choose(language: String) async {
        guard language != shown?.language else { return }
        await change(language: language)
    }

    private func change(language: String?) async {
        guard let before = loaded, let typed = shown, begin() else { return }
        defer { busy = false }
        do {
            // Read again, so that what was changed elsewhere and not edited here survives.
            var next = try await read()
            if let language {
                next.language = language
            } else {
                next = Self.edits(from: before, to: typed, onto: next)
            }
            let body = PreferencesEnvelope(preferences: next)
            let key = attempt.flatMap { $0.body == body ? $0.key : nil } ?? UUID().uuidString
            attempt = (body, key)
            let answer: PreferencesEnvelope = try await api.send("PUT", Self.path, body: body, idempotencyKey: key)
            // The person signed out while this ran. Their answer must not change the app for anyone else.
            guard api.token() != nil else { return }
            attempt = nil
            let server = answer.preferences
            loaded = server
            // Choosing a language saves nothing else, so other edits stay on screen.
            shown = language == nil ? server : Self.edits(from: before, to: typed, onto: server)
            saved = true
            if language != nil, AccountPreferences.languages.contains(server.language) {
                applyLanguage(server.language)
            }
        } catch {
            fail(error)
        }
    }

    /// `base` with what this person edited. The language is not edited this way.
    private static func edits(from before: AccountPreferences, to typed: AccountPreferences,
                              onto base: AccountPreferences) -> AccountPreferences {
        var next = base
        if typed.audience != before.audience { next.audience = typed.audience }
        if typed.location.sharing != before.location.sharing { next.location.sharing = typed.location.sharing }
        if typed.location.noPermanentAddress != before.location.noPermanentAddress {
            next.location.noPermanentAddress = typed.location.noPermanentAddress
        }
        return next
    }

    private func read() async throws -> AccountPreferences {
        let answer: PreferencesEnvelope = try await api.get(Self.path)
        return answer.preferences
    }

    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        failure = nil
        saved = false
        return true
    }

    private func fail(_ error: Error) {
        if error is CancellationError { return }
        failure = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
    }
}
