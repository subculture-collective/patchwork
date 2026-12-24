import SwiftUI

struct AccountView: View {
    @Environment(NativeAuth.self) private var auth
    @State private var signup = Signup(api: SignupAPI(baseURL: AppConfiguration.current.apiBaseURL))

    var body: some View {
        NavigationStack {
            List { AuthSections(signup: signup) }
                .navigationTitle(Text("account.title"))
                .navigationDestination(isPresented: $signup.isOpen) { SignupView(signup: signup) }
        }
        .onChange(of: auth.state.phase, initial: true) { _, phase in
            // Someone has a session, so no account waits for its first sign-in.
            if [.consent, .ready, .unavailable].contains(phase) { signup.close() }
        }
    }
}
