import SwiftUI

/// The Account tab's sign-in, policy and session controls. Without `signup` it says where to create an account.
struct AuthSections: View {
    var signup: Signup?
    @Environment(NativeAuth.self) private var auth

    var body: some View {
        let state = auth.state
        if let message = self.message(for: state) {
            Text(message).accessibilityIdentifier("auth.message")
        }
        switch state.phase {
        case .checking:
            ProgressView("auth.loading").accessibilityIdentifier("auth.loading")
        case .signedOut, .signingIn:
            let waiting = state.phase == .signingIn
            if signup?.step == .sending {
                // Tapping the tab closes the form's screen, even while it waits for the answer.
                ProgressView("signup.sending")
            } else if let signup, signup.step == .account, let handle = signup.handle {
                UnfinishedSignup(signup: signup, handle: handle, waiting: waiting)
            } else {
                SignInForm()
                if let signup {
                    if !waiting { SignupInvitation(signup: signup) }
                } else {
                    Text("auth.noAccount").accessibilityIdentifier("auth.noAccount")
                }
            }
            if waiting {
                ProgressView("auth.waiting").accessibilityIdentifier("auth.waiting")
            }
        case .consent:
            Text("safety.consentHelp").accessibilityIdentifier("auth.consentHelp")
            if let policy = state.policy {
                // Another account or policy version starts with nothing accepted.
                ConsentForm(policy: policy).id([state.identity?.did ?? "", policy.policyVersion])
            }
        case .ready:
            if let identity = state.identity {
                Text("auth.signedIn \(identity.handle ?? identity.did)").accessibilityIdentifier("auth.ready")
            }
        case .unavailable:
            Text("auth.sessionUnavailable").accessibilityIdentifier("auth.unavailable")
        }
        if [.consent, .ready, .unavailable].contains(state.phase) {
            Section {
                Button("auth.refresh") { Task { await auth.restore() } }
                    .accessibilityIdentifier("auth.refresh")
                Button("auth.signOut", role: .destructive) { Task { await auth.signOut() } }
                    .accessibilityIdentifier("auth.logout")
            }
            .disabled(auth.busy)
        }
    }

    private func message(for state: AuthState) -> LocalizedStringKey? {
        guard let code = state.code else { return nil }
        switch code {
        case "SIGN_IN_CANCELLED": return "auth.cancelled"
        case "SIGN_IN_INTERRUPTED", "NATIVE_HANDOFF_INVALID": return "auth.interrupted"
        case "SESSION_EXPIRED": return "auth.expired"
        case "ACCOUNT_DEACTIVATED": return "auth.deactivated"
        case "NATIVE_AUTH_UNAVAILABLE": return "auth.unavailable"
        case "LOCAL_LOGOUT_ONLY": return "auth.localLogout"
        case "SIGN_IN_AGAIN": return "privacy.signInAgain"
        case "SIGN_IN_AGAIN_SERVICE": return "moderation.signInAgain"
        case "CLOSURE_UNCONFIRMED": return "privacy.unconfirmed"
        case CloseAccount.deactivate.notice: return "privacy.deactivated"
        case CloseAccount.delete.notice: return "privacy.deleted"
        case "INVALID_HANDLE": return "auth.invalidHandle"
        case "OFFLINE": return "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": return "member.maintenance"
        case "SESSION_STORAGE_UNAVAILABLE" where state.phase == .signedOut: return "auth.storageUnavailable"
        default:
            // The screen already says that the stored session cannot be checked.
            if state.phase == .unavailable { return nil }
            return state.phase == .consent ? "member.failed" : "auth.failed"
        }
    }
}

private struct SignInForm: View {
    @Environment(NativeAuth.self) private var auth
    @Environment(PushInstallation.self) private var push
    // Kept in memory only, and gone once someone is signed in.
    @State private var handle = ""

    var body: some View {
        Section {
            TextField("auth.handle", text: $handle)
                .textContentType(.username)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.go)
                .onSubmit(signIn)
                .accessibilityIdentifier("auth.handle")
            Button("auth.signIn", action: signIn)
                .disabled(isEmpty)
                .accessibilityIdentifier("auth.start")
        }
        .disabled(auth.busy)
        // A session that ran out does not stop notifications, so the person can do it here.
        if push.listening {
            Section {
                Text("notifications.stillOn").accessibilityIdentifier("notifications.stillOn")
                Button("notifications.phoneTurnOff") { push.forget() }
                    .accessibilityIdentifier("notifications.stop")
            }
        }
    }

    private var isEmpty: Bool { handle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    private func signIn() {
        guard !isEmpty, !auth.busy else { return }
        Task { await auth.signIn(handle: handle) }
    }
}

private struct ConsentForm: View {
    let policy: PolicyStatus
    @Environment(NativeAuth.self) private var auth
    @State private var accepted: Set<String> = []
    @State private var adult = false

    /// The documents this version of the app can name.
    private static let names: [String: LocalizedStringKey] = [
        "terms-of-use": "consent.terms",
        "privacy-notice": "consent.privacy",
        "community-guidelines": "consent.guidelines",
        "synthetic-data-disclosure": "consent.synthetic",
        "location-sharing-consent": "consent.location"
    ]

    var body: some View {
        Section {
            if Set(policy.requiredDocuments) == Set(Self.names.keys) {
                ForEach(policy.requiredDocuments, id: \.self) { document in
                    if let name = Self.names[document] {
                        Toggle(isOn: accepts(document)) {
                            Text("consent.accept \(Text(name))")
                        }
                        .accessibilityIdentifier("consent.\(document)")
                    }
                }
                Toggle("consent.age", isOn: $adult)
                    .accessibilityIdentifier("consent.adult")
                Button("consent.continue") { Task { await auth.accept(adult: adult, documents: accepted) } }
                    .disabled(!adult || accepted != Set(policy.requiredDocuments))
                    .accessibilityIdentifier("auth.accept")
            } else {
                Text("auth.policyUnavailable").accessibilityIdentifier("auth.policyUnavailable")
            }
        } header: {
            Text("consent.title")
        } footer: {
            Text("consent.version \(policy.policyVersion)")
        }
        .disabled(auth.busy)
    }

    private func accepts(_ document: String) -> Binding<Bool> {
        Binding { accepted.contains(document) } set: { on in
            if on { accepted.insert(document) } else { accepted.remove(document) }
        }
    }
}
