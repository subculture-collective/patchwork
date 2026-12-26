import SwiftUI

/// A member's screen that the home screen leads to.
enum MemberPage: Hashable {
    case posting, volunteering, organizations
    /// What a link or notification asks for. Each visit is a new one, so that the same tap opens it afresh.
    case arrival(Arrival, visit: Int)
}

struct AccountView: View {
    @Binding var path: NavigationPath
    @Environment(NativeAuth.self) private var auth
    @State private var signup = Signup(api: SignupAPI(baseURL: AppConfiguration.current.apiBaseURL))

    var body: some View {
        // Member screens are open only while this person's session is ready.
        let member = auth.state.phase == .ready ? auth.member : nil
        NavigationStack(path: $path) {
            List {
                if let member {
                    Section {
                        NavigationLink("posting.title") { PostingView(member: member) }
                            .accessibilityIdentifier("account.posting")
                        NavigationLink("posts.title") { MyPostsView(member: member) }
                            .accessibilityIdentifier("account.myPosts")
                        NavigationLink("offers.title") { OffersView(member: member) }
                            .accessibilityIdentifier("offers.open")
                        NavigationLink("inbox.title") { InboxView(member: member) }
                            .accessibilityIdentifier("account.inbox")
                        NavigationLink { NotificationsView(member: member) } label: {
                            Text("notifications.title").badge(member.unread.value ?? 0)
                        }
                        .accessibilityIdentifier("notifications.open")
                        NavigationLink("groups.title") { GroupsView(member: member) }
                            .accessibilityIdentifier("groups.open")
                        NavigationLink("saved.title") { SavedView(member: member) }
                            .accessibilityIdentifier("saved.mine.open")
                        NavigationLink("organizations.title") { OrganizationsView(member: member) }
                            .accessibilityIdentifier("organizations.open")
                        NavigationLink("stewardship.title") { StewardshipView(member: member) }
                            .accessibilityIdentifier("stewardship.open")
                        NavigationLink("verification.title") { VerificationView(member: member) }
                            .accessibilityIdentifier("verification.open")
                        NavigationLink("giving.giftsTitle") { GiftsView(member: member) }
                            .accessibilityIdentifier("gifts.open")
                        NavigationLink("corrections.mine") { MyCorrectionsView() }
                            .accessibilityIdentifier("corrections.mine.open")
                        NavigationLink("profile.title") { VolunteerProfileView(member: member) }
                            .accessibilityIdentifier("profile.open")
                        NavigationLink("preferences.title") { PreferencesView(member: member) }
                            .accessibilityIdentifier("preferences.open")
                        NavigationLink("privacy.title") { AccountPrivacyView(member: member, auth: auth) }
                            .accessibilityIdentifier("privacy.open")
                    }
                    if auth.state.identity?.moderates == true {
                        Section {
                            NavigationLink("moderation.title") { ModerationView(member: member) }
                                .accessibilityIdentifier("moderation.open")
                            NavigationLink("listingReview.title") { ListingReviewView(member: member) }
                                .accessibilityIdentifier("listingReview.open")
                            NavigationLink("donations.title") { DonationsView(member: member) }
                                .accessibilityIdentifier("donations.open")
                            if auth.state.identity?.administers == true {
                                NavigationLink("invites.title") { InvitationsView(member: member) }
                                    .accessibilityIdentifier("invitations.open")
                            }
                        }
                    }
                }
                AuthSections(signup: signup)
                // Signed-in members find this with their reports.
                if member == nil {
                    Section {
                        NavigationLink("corrections.checkTitle") { ReceiptCheckView() }
                            .accessibilityIdentifier("corrections.visitor")
                    }
                }
                Section {
                    NavigationLink("safety.title") { SafetyView() }.accessibilityIdentifier("safety.open")
                }
            }
            .screenTitle("account.title")
            .navigationDestination(for: MemberPage.self) { page in
                destination(page, member)
            }
            .navigationDestination(isPresented: $signup.isOpen) { SignupView(signup: signup) }
        }
        .onChange(of: auth.state.phase, initial: true) { _, phase in
            // Someone has a session, so no account waits for its first sign-in.
            if [.consent, .ready, .unavailable].contains(phase) { signup.close() }
        }
        // A sign-out, an ended session or another person closes every member screen and what it held.
        .id(member.map(ObjectIdentifier.init))
    }

    @ViewBuilder private func arrival(_ arrival: Arrival, _ member: Member) -> some View {
        switch arrival.what {
        case .link(let target): TargetScreen(member: member, target: target)
        case .notification: NotificationsView(member: member, tapped: arrival)
        }
    }

    @ViewBuilder private func destination(_ page: MemberPage, _ member: Member?) -> some View {
        if let member {
            switch page {
            case .posting: PostingView(member: member)
            case .volunteering: VolunteerProfileView(member: member)
            case .organizations: OrganizationsView(member: member)
            case .arrival(let arrival, let visit): self.arrival(arrival, member).id(visit)
            }
        } else {
            List {
                Text("home.signIn").accessibilityIdentifier("home.signIn")
                AuthSections()
            }
        }
    }
}
