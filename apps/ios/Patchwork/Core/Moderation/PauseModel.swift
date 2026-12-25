import Foundation
import Observation

enum PauseCommand { case pause, resume }

/// What became of the last command. Where the service stands is only ever `PauseModel.service`.
enum PauseNotice: Equatable {
    case sent, unclear, signInTooOld, override, refused, noPasscode, notUnlocked

    /// The catalog key that says it.
    var words: String {
        switch self {
        case .sent: "moderation.pauseSent"
        case .unclear: "moderation.pauseUnclear"
        case .signInTooOld: "moderation.pauseStepUp"
        case .override: "moderation.pauseOverride"
        case .refused: "moderation.refused"
        case .noPasscode: "moderation.noPasscode"
        case .notUnlocked: "moderation.notUnlocked"
        }
    }
}

/// Pausing and resuming all of Patchwork.
@MainActor @Observable
final class PauseModel {
    /// How recent a sign-in the server asks for.
    static let signInWindow: TimeInterval = 300

    /// What the server said last. Nil until it was asked, and again once a command makes that worthless.
    private(set) var service: Maintenance?
    private(set) var loading = false
    private(set) var working = false
    /// Why the state could not be read.
    private(set) var failure: RequestFailure?
    private(set) var reasons: Set<PauseReason> = []
    /// Nil until the person changes the suggested message.
    private(set) var message: String?
    /// The command to confirm.
    private(set) var asking: PauseCommand?
    private(set) var notice: PauseNotice?
    /// Why the server refused.
    private(set) var refusal: RequestFailure?

    private let api: ModerationAPI
    private let gate: UnlockGate
    private let denied: () -> Void

    init(api: ModerationAPI, gate: UnlockGate, denied: @escaping () -> Void) {
        self.api = api
        self.gate = gate
        self.denied = denied
    }

    /// The catalog key that says where the service stands.
    var words: String {
        if loading { return "moderation.pauseReading" }
        guard let service else { return "moderation.pauseUnread" }
        return service.active ? "moderation.pauseActive" : "moderation.pauseRunning"
    }

    func read() async {
        guard !loading, !working else { return }
        (loading, service, failure) = (true, nil, nil)
        defer { loading = false }
        do { service = try await api.maintenance() } catch let failure as RequestFailure {
            if failure.deniesRole { denied() } else { self.failure = failure }
        } catch {
            // The screen closed.
        }
    }

    func choose(_ reason: PauseReason, _ chosen: Bool) {
        guard !working else { return }
        if chosen { reasons.insert(reason) } else { reasons.remove(reason) }
    }

    func edit(_ message: String) {
        if !working { self.message = message }
    }

    static func written(_ message: String) -> String { message.trimmingCharacters(in: .whitespacesAndNewlines) }

    func canPause(_ message: String) -> Bool {
        !working && !reasons.isEmpty && 1...ModerationAPI.messageLimit ~= Self.written(message).utf16.count
    }

    /// `message` is what the person saw in the field, which starts with a suggestion.
    func ask(_ command: PauseCommand, message: String = "") {
        guard let service, !working, !service.environmentOverride, service.active == (command == .resume) else { return }
        if command == .pause {
            guard canPause(message) else { return }
            self.message = message
        }
        (asking, notice, refusal) = (command, nil, nil)
    }

    /// Closes the question. A command that has left cannot be taken back this way.
    func cancel() {
        guard !working else { return }
        gate.cancel()
        asking = nil
    }

    /// `reason` is what the phone's prompt says.
    func confirm(unlock reason: String) async {
        guard let command = asking, !working else { return }
        let unlocked = await gate.pass(reason: reason)
        guard unlocked == .passed else {
            if unlocked != .cancelled { (asking, notice) = (nil, unlocked == .noPasscode ? .noPasscode : .notUnlocked) }
            return
        }
        working = true
        do {
            if command == .pause {
                try await api.pause(reasons, message: Self.written(message ?? ""))
            } else {
                try await api.resume()
            }
            (notice, reasons, message) = (.sent, [], nil)
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            switch failure.code {
            case _ where failure.deniesRole:
                (working, asking) = (false, nil)
                return denied()
            case ModerationAPI.signInTooOld: notice = .signInTooOld
            case ModerationAPI.override: notice = .override
            case _ where failure.unclear: notice = .unclear
            default: (notice, refusal) = (.refused, failure)
            }
        }
        (working, asking) = (false, nil)
        // Whatever the answer was, only a new reading says where the service stands.
        await read()
    }
}
