import SafariServices
import SwiftUI

/// The form for a new account. The person signs in afterwards in the provider's own page, as everyone does.
struct SignupView: View {
    @Bindable var signup: Signup
    @Environment(NativeAuth.self) private var auth
    @Environment(\.scenePhase) private var scenePhase
    @State private var policy: PolicyPage?
    @AccessibilityFocusState private var problemHasFocus: Bool

    var body: some View {
        Form {
            Group {
                Section { Text("signup.ownership").accessibilityIdentifier("signup.ownership") }
                account
                password
                invitation
                policies
            }
            .disabled(sending)
            outcome
        }
        .scrollDismissesKeyboard(.interactively)
        .screenTitle("signup.title")
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(sending)
        .overlay {
            // iOS keeps a picture of the screen for the app switcher.
            if scenePhase != .active { Color(uiColor: .systemGroupedBackground).ignoresSafeArea() }
        }
        .modifier(HoldsWriting(typed: true))
        .sheet(item: $policy) { WebPage(url: $0.url).ignoresSafeArea() }
        .onDisappear { signup.clearPasswords() }
        .onChange(of: scenePhase) { _, phase in
            // Not when it is only inactive, because a password manager's sheet does that too.
            if phase == .background { signup.clearPasswords() }
        }
        .onChange(of: signup.problem) { _, problem in problemHasFocus = problem != nil }
    }

    private var sending: Bool { signup.step == .sending }

    @ViewBuilder private var account: some View {
        Section {
            TextField("signup.handle", text: $signup.form.label)
                .textContentType(.username)
                .keyboardType(.asciiCapable)
                .privateInput()
                .onChange(of: signup.form.label) { _, text in signup.form.label = SignupForm.label(from: text) }
                .accessibilityIdentifier("signup.handle")
        } header: {
            Text("signup.handle")
        } footer: {
            if signup.form.labelIsValid {
                Text("signup.handleFull \(signup.form.handle)")
            } else {
                Text("signup.handleHelp \(SignupForm.handleSuffix)")
            }
        }
        Section {
            TextField("signup.email", text: $signup.form.email)
                .textContentType(.emailAddress)
                .keyboardType(.emailAddress)
                .privateInput()
                .accessibilityIdentifier("signup.email")
        } header: {
            Text("signup.email")
        } footer: {
            Text("signup.recovery")
        }
    }

    /// There is no way to show the password: a visible field would hand it to VoiceOver, the clipboard,
    /// other keyboards and screenshots, all of which iOS keeps away from a secure one.
    private var password: some View {
        Section {
            SecureField("signup.password", text: $signup.form.password)
                .textContentType(.newPassword)
                .privateInput()
                .accessibilityIdentifier("signup.password")
            SecureField("signup.repeat", text: $signup.form.repeated)
                .textContentType(.newPassword)
                .privateInput()
                .accessibilityIdentifier("signup.repeat")
            if !signup.form.repeated.isEmpty, signup.form.repeated != signup.form.password {
                Text("signup.mismatch").foregroundStyle(.red).accessibilityIdentifier("signup.mismatch")
            }
        } header: {
            Text("signup.password")
        } footer: {
            Text("signup.passwordHelp")
        }
    }

    private var invitation: some View {
        Section {
            TextField("signup.invite", text: $signup.form.invite)
                .keyboardType(.URL)
                .privateInput()
                .accessibilityIdentifier("signup.invite")
        } header: {
            Text("signup.invite")
        } footer: {
            if case .token? = Invite(signup.form.invite) {
                Text("signup.inviteReady")
            } else {
                Text("signup.inviteHelp")
            }
        }
    }

    private var policies: some View {
        Section {
            ForEach(PolicyPage.allCases) { page in
                Button { policy = page } label: { Text("signup.read \(Text(page.name))") }
                    .accessibilityIdentifier("signup.read.\(page.rawValue)")
            }
            Toggle(isOn: $signup.form.documents) { Text("signup.policies \(SignupAPI.policyVersion)") }
                .accessibilityIdentifier("signup.policies")
            Toggle("consent.age", isOn: $signup.form.adult)
                .accessibilityIdentifier("signup.adult")
        }
    }

    private var outcome: some View {
        Section {
            if let problem = signup.problem {
                Text(LocalizedStringKey(problem.rawValue))
                    .foregroundStyle(.red)
                    .accessibilityFocused($problemHasFocus)
                    .accessibilityIdentifier("signup.problem")
            }
            if sending {
                ProgressView("signup.sending").accessibilityIdentifier("signup.sending")
            } else {
                if let handle = signup.handle {
                    Text("signup.uncertain \(handle)").accessibilityIdentifier("signup.uncertain")
                    Button("signup.signInAs \(handle)") { signInInstead(as: handle) }
                        .accessibilityIdentifier("signup.signIn")
                }
                Button(signup.handle == nil ? LocalizedStringKey("signup.create") : LocalizedStringKey("signup.again"),
                       action: create)
                    .disabled(!signup.form.isComplete)
                    .accessibilityIdentifier("signup.submit")
            }
        } footer: {
            if !sending, !signup.form.isComplete { Text("signup.incomplete") }
        }
    }

    private func create() {
        // Not tied to this screen, which closes as soon as the account exists.
        Task {
            guard let handle = await signup.submit() else { return }
            await auth.signIn(handle: handle)
        }
    }

    private func signInInstead(as handle: String) {
        signup.isOpen = false
        Task { await auth.signIn(handle: handle) }
    }
}

/// The way into the form, for someone who is signed out.
struct SignupInvitation: View {
    let signup: Signup

    var body: some View {
        Section {
            Button("signup.create") { signup.open() }.accessibilityIdentifier("signup.open")
        } footer: {
            Text("signup.new")
        }
    }
}

/// In place of the handle field while an account waits for its first sign-in.
struct UnfinishedSignup: View {
    let signup: Signup
    let handle: String
    let waiting: Bool
    @Environment(NativeAuth.self) private var auth

    var body: some View {
        Section {
            Group {
                if signup.certain { Text("signup.created \(handle)") } else { Text("signup.uncertain \(handle)") }
            }
            .accessibilityIdentifier("signup.account")
            if !waiting {
                Group {
                    if signup.certain { Text("signup.unfinished") } else { Text("signup.uncertainHelp") }
                }
                .accessibilityIdentifier("signup.unfinished")
                Button("signup.continue") { Task { await auth.signIn(handle: handle) } }
                    .accessibilityIdentifier("signup.continue")
                if !signup.certain {
                    Button("signup.again") { signup.tryAgain() }.accessibilityIdentifier("signup.again")
                }
                Button("signup.other") { signup.close() }.accessibilityIdentifier("signup.other")
            }
        }
        .disabled(auth.busy)
    }
}

/// The policies that the web app serves on the API's own origin.
private enum PolicyPage: String, CaseIterable, Identifiable {
    case terms, privacy
    case guidelines = "community-guidelines"

    var id: Self { self }

    var name: LocalizedStringKey {
        switch self {
        case .terms: "consent.terms"
        case .privacy: "consent.privacy"
        case .guidelines: "consent.guidelines"
        }
    }

    var url: URL {
        let api = AppConfiguration.current.apiBaseURL
        return URL(string: "/legal/\(rawValue)", relativeTo: api)?.absoluteURL ?? api
    }
}

/// A page inside the app. Leaving for the browser would empty the password fields.
private struct WebPage: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> SFSafariViewController { SFSafariViewController(url: url) }
    func updateUIViewController(_ page: SFSafariViewController, context: Context) {}
}

private extension View {
    /// No correction, suggestions or capitals, and so nothing for the keyboard to learn.
    func privateInput() -> some View {
        autocorrectionDisabled().textInputAutocapitalization(.never)
    }
}
