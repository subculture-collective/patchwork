import SwiftUI

struct AccountView: View {
    @Environment(NativeAuth.self) private var auth
    @State private var signup = Signup(api: SignupAPI(baseURL: AppConfiguration.current.apiBaseURL))

    var body: some View {
        // Member screens are open only while this person's session is ready.
        let member = auth.state.phase == .ready ? auth.member : nil
        NavigationStack {
            List {
                if let member {
                    Section {
                        NavigationLink("posting.title") { PostingView(member: member) }
                            .accessibilityIdentifier("account.posting")
                        NavigationLink("posts.title") { MyPostsView(member: member) }
                            .accessibilityIdentifier("account.myPosts")
                        NavigationLink("groups.title") { GroupsView(member: member) }
                            .accessibilityIdentifier("groups.open")
                        NavigationLink("organizations.title") { OrganizationsView(member: member) }
                            .accessibilityIdentifier("organizations.open")
                        NavigationLink("profile.title") { VolunteerProfileView(member: member) }
                            .accessibilityIdentifier("profile.open")
                        NavigationLink("preferences.title") { PreferencesView(member: member) }
                            .accessibilityIdentifier("preferences.open")
                    }
                }
                AuthSections(signup: signup)
            }
            .navigationTitle(Text("account.title"))
            .navigationDestination(isPresented: $signup.isOpen) { SignupView(signup: signup) }
        }
        .onChange(of: auth.state.phase, initial: true) { _, phase in
            // Someone has a session, so no account waits for its first sign-in.
            if [.consent, .ready, .unavailable].contains(phase) { signup.close() }
        }
        // A sign-out, an ended session or another person closes every member screen and what it held.
        .id(member.map(ObjectIdentifier.init))
    }
}
