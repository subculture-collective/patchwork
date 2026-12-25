import SwiftUI

/// On the public card of a request or offer: the way to answer it, or why it cannot be answered.
struct RespondEntry: View {
    let listing: PublicListing
    @Environment(\.locale) private var locale
    @State private var answering = false

    var body: some View {
        let offer = listing.postType == "offer"
        let closed = PostClosed.of(origin: listing.origin, type: listing.postType, status: listing.status)
        Section {
            // The card may be out of date about anything else, so the post is read before saying more.
            if let closed, closed != .unknown {
                Text(OffersCopy.closed(closed, offer: offer)).accessibilityIdentifier("respond.closed")
            } else {
                let title: LocalizedStringKey = offer ? "offers.ask" : "offers.offer"
                Button(title) { answering = true }
                    .accessibilityIdentifier("respond.open")
                    .sheet(isPresented: $answering) {
                        RespondSheet(uri: listing.id).environment(\.locale, locale)
                    }
            }
        }
    }
}

/// The post as the member sees it, or the way to sign in first.
private struct RespondSheet: View {
    let uri: String
    @Environment(NativeAuth.self) private var auth
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                if auth.state.phase == .ready, let member = auth.member {
                    PostOffersView(member: member, uri: uri).id(ObjectIdentifier(member))
                } else {
                    List {
                        Text("offers.signIn").accessibilityIdentifier("offers.signIn")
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
        // A suggested listing opens in this sheet, and only the sheet can put an editor over itself.
        .listingEditorHost()
        .ownListingHost()
        // The app's own questions cannot open above this sheet.
        .safetyQuestions(.sheet)
    }
}
