import SwiftUI

struct AccountView: View {
    @Environment(NativeAuth.self) private var auth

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
                        NavigationLink("offers.title") { OffersView(member: member) }
                            .accessibilityIdentifier("offers.open")
                        NavigationLink("groups.title") { GroupsView(member: member) }
                            .accessibilityIdentifier("groups.open")
                        NavigationLink("organizations.title") { OrganizationsView(member: member) }
                            .accessibilityIdentifier("organizations.open")
                        NavigationLink("stewardship.title") { StewardshipView(member: member) }
                            .accessibilityIdentifier("stewardship.open")
                        NavigationLink("corrections.mine") { MyCorrectionsView() }
                            .accessibilityIdentifier("corrections.mine.open")
                        NavigationLink("profile.title") { VolunteerProfileView(member: member) }
                            .accessibilityIdentifier("profile.open")
                        NavigationLink("preferences.title") { PreferencesView(member: member) }
                            .accessibilityIdentifier("preferences.open")
                    }
                }
                AuthSections()
                // Signed-in members find this with their reports.
                if member == nil {
                    Section {
                        NavigationLink("corrections.checkTitle") { ReceiptCheckView() }
                            .accessibilityIdentifier("corrections.visitor")
                    }
                }
            }
            .navigationTitle(Text("account.title"))
        }
        // A sign-out, an ended session or another person closes every member screen and what it held.
        .id(member.map(ObjectIdentifier.init))
    }
}
