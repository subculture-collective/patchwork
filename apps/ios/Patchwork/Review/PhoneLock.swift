import LocalAuthentication
import SwiftUI

/// Face ID or Touch ID, with the phone's passcode as the other way.
@MainActor
final class PhoneLock: DeviceLock {
    private var context: LAContext?

    /// Interface tests cannot unlock a phone. Other builds do not have the stand-in.
    static func standard() -> DeviceLock {
        #if DEBUG
        if UserDefaults.standard.string(forKey: "PatchworkUnlock") == "passes" { return UnlockedPhone() }
        #endif
        return PhoneLock()
    }

    var secure: Bool {
        var error: NSError?
        if LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) { return true }
        return (error as? LAError)?.code != .passcodeNotSet
    }

    func unlock(reason: String) async -> Bool {
        let context = LAContext()
        self.context = context
        return (try? await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)) ?? false
    }

    func cancel() {
        context?.invalidate()
        context = nil
    }
}

#if DEBUG
private final class UnlockedPhone: DeviceLock {
    let secure = true
    func unlock(reason: String) async -> Bool { true }
    func cancel() {}
}
#endif

/// Says why nothing can be decided on a phone without a passcode. It looks again when the person comes back.
struct PasscodeHelp: View {
    let gate: UnlockGate
    @Environment(\.scenePhase) var scenePhase

    var body: some View {
        if scenePhase != .background, !gate.secure {
            Text("moderation.noPasscode").accessibilityIdentifier("review.noPasscode")
        }
    }
}
