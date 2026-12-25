import SwiftUI

/// The member's listing being added, edited or deleted, if any.
@MainActor @Observable
final class OwnListings {
    var form: OwnListingModel?
    /// Listings deleted here, which their pages may still be showing.
    private(set) var removed: Set<String> = []

    func open(_ model: OwnListingModel) {
        if form == nil { form = model }
    }

    func close() {
        if let form, form.done == .deleted, case .delete(let uri) = form.task { removed.insert(uri) }
        form = nil
    }

    /// Nothing of one person is left for the next.
    func forget() {
        form = nil
        removed = []
    }
}

extension View {
    /// Puts the form over everything under this view. No swipe or tab leads away from it, so only its own
    /// buttons leave it, and they ask about unsaved text. A page rebuilt underneath does not take it along.
    func ownListingHost() -> some View { modifier(OwnListingHost()) }
}

private struct OwnListingHost: ViewModifier {
    @State private var listings = OwnListings()
    @Environment(NativeAuth.self) private var auth
    @Environment(\.locale) private var locale

    func body(content: Content) -> some View {
        content
            .environment(listings)
            .fullScreenCover(item: $listings.form) { model in
                OwnListingView(model: model) { listings.close() }
                    .environment(\.locale, locale)
            }
            // A sign-out, an ended session or another person. A session that cannot be checked right now keeps
            // the same person, and so the text.
            .onChange(of: auth.member.map(ObjectIdentifier.init)) { listings.forget() }
    }
}

/// Above the list of places, where the web has its form.
struct AddListing: View {
    let browser: DiscoveryBrowser
    @Environment(NativeAuth.self) private var auth
    @Environment(OwnListings.self) private var listings

    var body: some View {
        Section {
            if auth.state.phase == .ready, let member = auth.member {
                Button("ownListings.add") {
                    closeKeyboard()
                    let (query, repository) = (browser.applied, browser.repository)
                    listings.open(OwnListingModel(member: member, task: .add, postalCode: query.postalCode,
                                                  county: query.county) { try? await repository.places() })
                }
                .accessibilityIdentifier("ownListing.add")
            } else {
                Text("ownListings.signIn").accessibilityIdentifier("ownListing.signIn")
            }
        }
    }
}

/// On a listing's page, for the account that published it. Anyone else sees nothing.
struct OwnListingEntry: View {
    let uri: String
    @Environment(NativeAuth.self) private var auth
    @Environment(OwnListings.self) private var listings

    var body: some View {
        if auth.state.phase == .ready, let member = auth.member, OwnListingsAPI.owns(uri, by: member.did) {
            Section {
                if listings.removed.contains(uri) {
                    Text("ownListings.deleted").accessibilityIdentifier("ownListing.removed")
                } else {
                    Text("ownListings.yours")
                    Button("ownListings.edit") { open(.edit(uri), member) }
                        .accessibilityIdentifier("ownListing.edit")
                    Button("ownListings.delete", role: .destructive) { open(.delete(uri), member) }
                        .accessibilityIdentifier("ownListing.delete")
                }
            }
        }
    }

    private func open(_ task: OwnTask, _ member: Member) {
        closeKeyboard()
        listings.open(OwnListingModel(member: member, task: task))
    }
}
