import SwiftUI

/// The screen behind a link or notification, for a signed-in member. Each screen reads its content again and decides
/// itself what this member may see.
struct TargetScreen: View {
    let member: Member
    let target: LinkTarget
    private static let repository = DiscoveryRepository.forThisApp()

    var body: some View {
        switch target {
        case .listing(let uri):
            ResourceListingView(uri: uri, dataset: .all, repository: Self.repository)
        case .request(let uri):
            LinkedPostView(uri: uri, repository: Self.repository)
        case .group(let id): GroupsView(member: member, opening: id)
        case .inbox(nil): InboxView(member: member)
        // A connection's screen has its scheduling.
        case .inbox(let id?), .scheduling(let id): LinkedConnectionView(member: member, id: id)
        case .chat(let id): ChatScreen(member: member, target: .conversation(id))
        case .groups: GroupsView(member: member)
        case .verification: VerificationView(member: member)
        case .organizations: OrganizationsView(member: member)
        case .moderation: ModerationView(member: member)
        // The list says itself that giving is on the website.
        case .notifications, .settings: NotificationsView(member: member)
        }
    }
}

/// One connection that was not opened from the inbox, so it has an inbox of its own to read.
private struct LinkedConnectionView: View {
    let member: Member
    let id: String
    @State private var model: InboxModel

    init(member: Member, id: String) {
        self.member = member
        self.id = id
        _model = State(initialValue: InboxModel(api: InboxAPI(api: member.api, did: member.did)))
    }

    var body: some View { ConnectionView(member: member, model: model, id: id) }
}

/// A public request or offer that a link names.
struct LinkedPost: Hashable {
    let uri: String
}

/// It reads the post first, because a link says nothing else about it.
struct LinkedPostView: View {
    let uri: String
    let repository: DiscoveryRepository
    // Not private: that would make the memberwise initializer private too.
    @State var post: PublicListing?
    @State var failure: DiscoveryFailure?
    @State var attempt = 0

    var body: some View {
        Group {
            if let post {
                let kind: DiscoveryKind = post.postType == "offer" ? .offers : .requests
                ListingDetailView(selection: ListingSelection(listing: post, kind: kind, dataset: .all, saved: false),
                                  repository: repository)
            } else {
                List {
                    if let failure {
                        Text(failure == .notFound ? "links.postGone"
                            : failure == .maintenance ? "discovery.maintenance" : "links.postFailed")
                            .accessibilityIdentifier("links.error")
                        Button("links.tryAgain") { attempt += 1 }.accessibilityIdentifier("links.retry")
                    } else {
                        ProgressView { Text("discovery.loading") }
                    }
                }
                .navigationBarTitleDisplayMode(.inline)
            }
        }
        .task(id: attempt) {
            guard post == nil else { return }
            failure = nil
            do { post = try await repository.post(uri: uri) } catch {
                if !Task.isCancelled { failure = error as? DiscoveryFailure ?? .failed }
            }
        }
    }
}
