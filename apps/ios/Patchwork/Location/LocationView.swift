import SwiftUI

/// The private connection to the other person of an active connection, and the positions sent over it. It opens only
/// when the person presses the button, and leaving this screen or the app ends it. Another button sends the position.
struct LocationView: View {
    let member: Member
    let connection: String
    /// How the screens call the other person.
    let name: String
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale
    /// The screen is being recorded, or shown on another one. iOS says nothing before a screenshot.
    @Environment(\.isSceneCaptured) private var captured
    /// They can have walked about 80 metres. The Android app says the same.
    private static let receivedFreshSeconds = 60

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
                    Text("location.timeLeft \(minutes(left))").monospacedDigit().accessibilityIdentifier("location.left")
                }
                if captured && state.phase == .confirmed {
                    Text("location.captured").accessibilityIdentifier("location.captured")
                }
            }
            if state.phase == .confirmed { own }
            if let received = state.received, !captured { them(received) }
            // Without a relay there is nothing to try again.
            if !state.running && state.ending != .unavailable {
                Section {
                    Text("location.about")
                    Text("location.separate")
                    Text("location.times")
                    Text("location.ends")
                    Button("location.start") {
                        sharing.start(on: LocationAPI(api: member.api, connection: connection), with: WebRtcPeers(),
                                      positions: PhonePositions())
                    }
                    .accessibilityIdentifier("location.start")
                }
            }
        }
        .navigationTitle(Text("location.title"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        .onChange(of: status) { _, status in announce(status) }
        .onChange(of: ownStatus) { _, status in announce(status) }
        // Locking the phone counts too. A banner or the control center does not.
        .onChange(of: scenePhase) { _, phase in if phase == .background { leave() } }
        .onDisappear { sharing.close() }
    }

    /// This person's own position: what a press sends, what was sent, and why nothing is being sent.
    private var own: some View {
        Section {
            if let ownStatus {
                Text(LocalizedStringKey(ownStatus)).accessibilityIdentifier("location.own")
            }
            if let sent = state.own.sent {
                if !captured {
                    Text("location.sent \(time(sent.capturedAt)) \(minutes(sent.secondsAgo)) \(sent.accuracyMeters)")
                        .monospacedDigit().accessibilityIdentifier("location.sent")
                }
                if state.own.phase == .off { Text("location.sentStays") }
            }
            if state.own.phase != .off {
                Button("location.stopSharing") { sharing.stopSharing() }.accessibilityIdentifier("location.stopSharing")
            } else if state.own.trouble != .enough {
                if let trouble = state.own.trouble, [.refused, .approximate, .takenAway].contains(trouble) {
                    Text("location.settingsHelp")
                    AppSettingsButton().accessibilityIdentifier("location.settings")
                }
                let pause = Int(PositionSharing.sendTime / .seconds(1))
                Text("location.shareAbout \(name) \(pause) \(PositionSharing.sendsAtMost)")
                    .accessibilityIdentifier("location.shareAbout")
                Button("location.share") { sharing.share() }.accessibilityIdentifier("location.share")
            }
        }
    }

    /// The other person's position. It cannot be selected, copied or opened anywhere.
    private func them(_ location: SharedLocation) -> some View {
        Section("location.received") {
            Text(verbatim: String(format: "%.6f, %.6f", location.latitude, location.longitude))
                .monospacedDigit().accessibilityIdentifier("location.position")
            Text(verbatim: time(location.capturedAt))
            Group {
                if state.receivedAge < 3600 {
                    Text("location.receivedAge \(minutes(state.receivedAge))").monospacedDigit()
                } else {
                    Text("location.receivedLongAgo")
                }
            }
            .accessibilityIdentifier("location.age")
            if state.receivedAge >= Self.receivedFreshSeconds {
                Text("location.receivedOld").accessibilityIdentifier("location.old")
            }
            Text("location.cleared").font(.footnote)
        }
    }

    private func minutes(_ seconds: Int) -> String {
        Duration.seconds(seconds).formatted(.time(pattern: .minuteSecond).locale(locale))
    }

    private func time(_ date: Date) -> String {
        date.formatted(Date.FormatStyle(date: .abbreviated, time: .standard, locale: locale))
    }

    /// Only what changes in words. Nothing here says a number.
    private func announce(_ status: String?) {
        guard let status else { return }
        let words = String.LocalizationValue(status)
        AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale))).post()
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

    /// A catalog key.
    private var ownStatus: String? {
        switch state.own.phase {
        case .looking: "location.looking"
        case .sending: "location.sending"
        case .off:
            switch state.own.trouble {
            case .refused: "location.troubleRefused"
            case .approximate: "location.troubleApproximate"
            case .takenAway: "location.troubleTakenAway"
            case .switchedOff: "location.troubleOff"
            case .notFound: "location.troubleNotFound"
            case .enough: "location.troubleEnough"
            case nil: nil
            }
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
