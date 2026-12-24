import SwiftUI

/// "Ask the community for help" on a directory listing, as on the web. It opens the composer over the
/// listing with the listing's name, category and searched ZIP filled in. Nothing is sent by opening it.
struct AskNeighbors: View {
    let listing: ResourceListing
    var searchedZip = ""
    @Environment(\.locale) private var locale
    @State private var asking = false

    var body: some View {
        // A demonstration listing offers no actions, as on the web.
        if !listing.isDemo {
            Section {
                Button("posting.askCommunity") { asking = true }
                    .accessibilityIdentifier("listing.ask")
                    .sheet(isPresented: $asking) {
                        AskSheet(post: post).environment(\.locale, locale)
                    }
            } footer: {
                Text("posting.askContext")
            }
        }
    }

    private var post: PostingDraft {
        let title = String(localized: LocalizedStringResource("posting.listingTitle \(listing.name)", locale: locale))
        return .asking(title: title, category: listing.category, searchedZip: searchedZip)
    }
}

/// The composer, or the way to sign in first. The prefilled post waits until then.
private struct AskSheet: View {
    let post: PostingDraft
    @Environment(NativeAuth.self) private var auth
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                if auth.state.phase == .ready, let member = auth.member {
                    PostingView(member: member, starting: post).id(ObjectIdentifier(member))
                } else {
                    List {
                        Text("posting.signIn").accessibilityIdentifier("posting.signIn")
                        Text("posting.noAccount")
                        AuthSections()
                    }
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("posting.sheetClose") { dismiss() }.accessibilityIdentifier("posting.sheetClose")
                }
            }
        }
    }
}
