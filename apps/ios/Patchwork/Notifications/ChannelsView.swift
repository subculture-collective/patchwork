import SwiftUI

/// Notifications by email and on this phone.
struct ChannelsView: View {
    @State private var model: ChannelsModel
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    init(member: Member) {
        _model = State(initialValue: ChannelsModel(api: NotificationsAPI(api: member.api), did: member.did,
                                                   push: .onThisPhone))
    }

    var body: some View {
        List {
            Section {
                Text("notifications.privacy")
                if let failure = model.failure {
                    Text(LocalizedStringKey(failure)).accessibilityIdentifier("channels.error")
                    Button("notifications.refresh") { Task { await model.reload() } }
                        .disabled(model.busy)
                        .accessibilityIdentifier("channels.refresh")
                }
                if model.busy { ProgressView { Text("notifications.loading") } }
            }
            Section("notifications.phone") {
                notice(model.phoneNotice, "channels.phone.notice")
                if let phone = model.phone { thisPhone(phone).disabled(model.busy) }
            }
            Section("notifications.email") {
                notice(model.emailNotice, "channels.email.notice")
                if let channels = model.channels { email(channels).disabled(model.busy) }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("notifications.channels"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher(typed: !(model.email + model.code).isEmpty)
        .task { await model.reload() }
        .onChange(of: scenePhase) { _, phase in
            // The person may come back from the phone's settings.
            if phase == .active { Task { await model.look() } }
        }
        .onChange(of: [model.failure, model.phoneNotice, model.emailNotice]) { _, messages in
            for message in messages.compactMap({ $0 }) {
                let words = LocalizedStringResource(String.LocalizationValue(message), locale: locale)
                AccessibilityNotification.Announcement(String(localized: words)).post()
            }
        }
    }

    @ViewBuilder private func notice(_ message: String?, _ identifier: String) -> some View {
        if let message { Text(LocalizedStringKey(message)).accessibilityIdentifier(identifier) }
    }

    @ViewBuilder private func thisPhone(_ phone: PhoneStatus) -> some View {
        Text(sentence(phone)).accessibilityIdentifier("channels.phone")
        switch phone {
        case .notInBuild: EmptyView()
        case .off, .offElsewhere:
            Text("notifications.phoneExplained")
            Button("notifications.phoneTurnOn") { Task { await model.turnOn() } }
                .accessibilityIdentifier("channels.phone.on")
        case .denied: settings
        case .on, .notSent: turnOff
        case .unconfirmed:
            Button("notifications.phoneRetry") { Task { await model.retry() } }
                .accessibilityIdentifier("channels.phone.retry")
            turnOff
        case .heldBack:
            settings
            turnOff
        }
    }

    private var settings: some View { AppSettingsButton().accessibilityIdentifier("channels.phone.settings") }

    private var turnOff: some View {
        Button("notifications.phoneTurnOff") { Task { await model.turnOff() } }
            .accessibilityIdentifier("channels.phone.off")
    }

    private func sentence(_ phone: PhoneStatus) -> LocalizedStringKey {
        switch phone {
        case .notInBuild: "notifications.phoneNotInBuild"
        case .off: "notifications.phoneOff"
        case .offElsewhere: "notifications.phoneOffElsewhere"
        case .denied: "notifications.phoneDenied"
        case .on: "notifications.phoneOn"
        case .unconfirmed: "notifications.phoneUnconfirmed"
        case .notSent: "notifications.phoneNotSent"
        case .heldBack: "notifications.phoneHeldBack"
        }
    }

    @ViewBuilder private func email(_ channels: NotificationChannels) -> some View {
        if let email = channels.email {
            Text(verbatim: email.address).accessibilityIdentifier("channels.email.address")
            let state: LocalizedStringKey = !email.verified ? "notifications.emailUnverified"
                : channels.preferences.email ? "notifications.emailVerified" : "notifications.emailOff"
            Text(state).accessibilityIdentifier("channels.email.state")
            if !email.verified {
                Text("notifications.codeHelp")
                // Works like a password until it is used, so the keyboard learns nothing from it.
                SecureField("notifications.code", text: $model.code)
                    .textContentType(.oneTimeCode)
                    .accessibilityIdentifier("channels.email.code")
                Button("notifications.codeConfirm") { Task { await model.confirmEmail() } }
                    .disabled(isBlank(model.code))
                    .accessibilityIdentifier("channels.email.confirm")
            }
            Button("notifications.emailDisable", role: .destructive) { Task { await model.removeEmail() } }
                .accessibilityIdentifier("channels.email.remove")
        } else {
            Text("notifications.emailNone").accessibilityIdentifier("channels.email.none")
        }
        let label: LocalizedStringKey = channels.email == nil ? "notifications.emailAddress" : "notifications.emailOther"
        TextField(label, text: $model.email)
            .textContentType(.emailAddress)
            .keyboardType(.emailAddress)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .accessibilityIdentifier("channels.email.field")
        Button("notifications.emailSend") { Task { await model.addEmail() } }
            .disabled(isBlank(model.email))
            .accessibilityIdentifier("channels.email.add")
    }

    private func isBlank(_ text: String) -> Bool { text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
}
