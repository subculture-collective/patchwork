import SwiftUI

/// The screens that open from the Account tab once someone is signed in.
private enum MemberPage: Hashable {
    case posting, myPosts
}

struct AccountView: View {
    @Environment(NativeAuth.self) private var auth
    @State private var path: [MemberPage] = []

    var body: some View {
        NavigationStack(path: $path) {
            List {
                AuthSections()
                if auth.state.phase == .ready {
                    Section {
                        NavigationLink("posting.title", value: MemberPage.posting)
                            .accessibilityIdentifier("account.posting")
                        NavigationLink("posts.title", value: MemberPage.myPosts)
                            .accessibilityIdentifier("account.myPosts")
                    }
                }
            }
            .navigationTitle(Text("account.title"))
            .navigationDestination(for: MemberPage.self) { page in
                if auth.state.phase == .ready, let member = auth.member {
                    switch page {
                    case .posting: PostingView(member: member).id(ObjectIdentifier(member))
                    case .myPosts: MyPostsView(member: member).id(ObjectIdentifier(member))
                    }
                }
            }
        }
        // Without a confirmed session no member screen stays open. The list says what happened.
        .onChange(of: auth.state.phase) { _, phase in
            if phase != .ready { path = [] }
        }
    }
}
