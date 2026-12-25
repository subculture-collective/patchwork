import Foundation

/// The phone's own unlock. Tests stand in for it.
@MainActor
protocol DeviceLock {
    /// False when the phone has no passcode.
    var secure: Bool { get }
    /// Shows the system's prompt, which says `reason`. True once the person has unlocked the phone.
    func unlock(reason: String) async -> Bool
    /// Takes the prompt away.
    func cancel()
}

/// Asks for the phone's unlock when the last one was too long ago. It protects a phone that lies open. It is a
/// check in this app: it tells the server nothing, and the server still checks every action.
@MainActor
final class UnlockGate {
    enum Answer { case passed, noPasscode, notUnlocked, cancelled }

    static let window = Duration.seconds(300)

    private let lock: DeviceLock
    /// This clock also runs while the phone sleeps, and nobody can set it back.
    private let now: () -> ContinuousClock.Instant
    private var unlockedAt: ContinuousClock.Instant?
    private var ticket = 0

    init(lock: DeviceLock, now: @escaping () -> ContinuousClock.Instant = { ContinuousClock.now }) {
        self.lock = lock
        self.now = now
    }

    var secure: Bool { lock.secure }

    func pass(reason: String) async -> Answer {
        cancel()
        guard lock.secure else { return .noPasscode }
        if let unlockedAt, unlockedAt.duration(to: now()) <= Self.window { return .passed }
        let own = ticket
        let unlocked = await lock.unlock(reason: reason)
        // An answer for a question that has closed does nothing, and does not count as an unlock.
        guard own == ticket else { return .cancelled }
        guard unlocked else { return .notUnlocked }
        unlockedAt = now()
        return .passed
    }

    func cancel() {
        ticket += 1
        lock.cancel()
    }
}
