import SwiftUI

/// The private connection to the other person of an active connection. It opens only when the person presses the
/// button, and leaving this screen or the app ends it.
struct LocationView: View {
    let member: Member
    let connection: String
    /// How the screens call the other person.
    let name: String
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    private var sharing: LocationSharing { member.location }
    private var state: LocationState { sharing.state }

    var body: some View {
        List {
            Section {
                Text("location.with \(name)").accessibilityIdentifier("location.with")
                // Above everything that can grow, so it never moves away.
                if state.running {
                    Button("location.stop", role: .destructive) { sharing.stop() }
                        .accessibilityIdentifier("location.stop")
                }
                if let status { Text(LocalizedStringKey(status)).accessibilityIdentifier("location.status") }
                if let left = state.secondsLeft {
                    let time = Duration.seconds(left).formatted(.time(pattern: .minuteSecond).locale(locale))
                    Text("location.timeLeft \(time)").monospacedDigit().accessibilityIdentifier("location.left")
                }
                if state.arrived { Text("location.arrived").accessibilityIdentifier("location.arrived") }
            }
            // Without a relay there is nothing to try again.
            if !state.running && state.ending != .unavailable {
                Section {
                    Text("location.notYet")
                    Text("location.about")
                    Text("location.times")
                    Text("location.ends")
                    Button("location.start") {
                        sharing.start(on: LocationAPI(api: member.api, connection: connection), with: WebRtcPeers())
                    }
                    .accessibilityIdentifier("location.start")
                }
            }
        }
        .navigationTitle(Text("location.title"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        .onChange(of: status) { _, status in
            guard let status else { return }
            let words = String.LocalizationValue(status)
            AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale))).post()
        }
        // Locking the phone counts too. A banner or the control center does not.
        .onChange(of: scenePhase) { _, phase in if phase == .background { leave() } }
        .onDisappear { sharing.close() }
    }

    /// iOS stops the app soon after this. It is asked to wait until the server knows.
    private func leave() {
        guard state.running else { return }
        sharing.leave()
        let app = UIApplication.shared
        var pause = UIBackgroundTaskIdentifier.invalid
        let done = {
            app.endBackgroundTask(pause)
            pause = .invalid
        }
        pause = app.beginBackgroundTask(expirationHandler: done)
        Task {
            await sharing.settled()
            done()
        }
    }

    /// A catalog key.
    private var status: String? {
        switch state.phase {
        case .idle: nil
        case .agreeing: "location.agreeing"
        case .waiting: "location.waiting"
        case .connecting: "location.connecting"
        case .confirmed: "location.connected"
        case .ended: state.ending.map(ended)
        }
    }

    private func ended(_ ending: LocationState.Ending) -> String {
        switch ending {
        case .stopped: "location.endedStopped"
        case .left: "location.endedLeft"
        case .unavailable: "location.unavailable"
        case .paused: "location.endedPaused"
        case .notAllowed: "location.endedNotAllowed"
        case .offline: "location.endedOffline"
        case .nobodyCame: "location.endedNobody"
        case .sessionOver: "location.endedSession"
        case .expired: "location.endedExpired"
        case .timedOut: "location.endedTimeLimit"
        case .interrupted: "location.endedInterrupted"
        case .failed: "location.endedFailed"
        case .invalidData: "location.endedInvalid"
        }
    }
}
