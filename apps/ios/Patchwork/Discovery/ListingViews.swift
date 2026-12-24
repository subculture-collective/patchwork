import SwiftUI

/// A card the person opened, with what the list knew about it.
struct ListingSelection: Hashable {
    let listing: PublicListing
    let kind: DiscoveryKind
    let dataset: DiscoveryDataset
    /// The list was a saved copy.
    let saved: Bool
    /// The ZIP that was searched for, if any.
    var searchedZip = ""
}

/// A public resource that an organization links to.
struct LinkedResource: Hashable {
    let uri: String
    let dataset: DiscoveryDataset
}

/// Where a listing comes from. Demo data says so wherever it is shown.
struct ProvenanceLabels: View {
    let listing: PublicListing

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(DiscoveryCopy.provenance(listing.origin)).bold()
            if listing.origin == "sourced-public" { Text("discovery.nonParticipation") }
            // The server's own wording, shown as it is.
            if !listing.nonEndorsement.isEmpty { Text(listing.nonEndorsement) }
        }
        .font(.footnote)
    }
}

/// The public details of one card. An organization's profile is read again for its linked resources.
struct ListingDetailView: View {
    let selection: ListingSelection
    let repository: DiscoveryRepository
    // Not private: that would make the memberwise initializer private too.
    @State var profile: PublicListing?
    @State var failed = false

    var body: some View {
        List {
            if selection.saved && profile == nil { Text("discovery.cached") }
            ListingFields(listing: profile ?? selection.listing)
            if selection.kind == .resources {
                AskNeighbors(listing: selection.listing, searchedZip: selection.searchedZip)
            }
            if selection.kind == .organizations {
                if failed {
                    Text("discovery.detailUnavailable").accessibilityIdentifier("discovery.error")
                } else if profile == nil {
                    ProgressView { Text("discovery.loading") }
                }
                ForEach(Array((profile?.resourceURIs ?? []).enumerated()), id: \.offset) { index, uri in
                    NavigationLink(value: LinkedResource(uri: uri, dataset: selection.dataset)) {
                        Text("discovery.linkedResource \(index + 1)")
                    }
                    .accessibilityIdentifier("discovery.linked")
                }
            }
        }
        .navigationTitle(Text(DiscoveryCopy.kind(selection.kind)))
        .navigationBarTitleDisplayMode(.inline)
        .task {
            guard selection.kind == .organizations, profile == nil else { return }
            failed = false
            do { profile = try await repository.organization(id: selection.listing.id) }
            catch { failed = !Task.isCancelled }
        }
    }
}

struct LinkedResourceView: View {
    let link: LinkedResource
    let repository: DiscoveryRepository
    @State var listing: PublicListing?
    @State var failure: DiscoveryFailure?

    var body: some View {
        List {
            if let listing {
                ListingFields(listing: listing)
                AskNeighbors(listing: listing)
            } else if failure == .notFound {
                Text("discovery.resourceUnavailable").accessibilityIdentifier("discovery.error")
            } else if let failure {
                Text(DiscoveryCopy.failure(failure)).accessibilityIdentifier("discovery.error")
            } else {
                ProgressView { Text("discovery.loading") }
            }
        }
        .navigationTitle(Text("discovery.resources"))
        .navigationBarTitleDisplayMode(.inline)
        .task {
            guard listing == nil else { return }
            failure = nil
            do { listing = try await repository.resource(uri: link.uri, dataset: link.dataset) }
            catch { if !Task.isCancelled { failure = error as? DiscoveryFailure ?? .failed } }
        }
    }
}

/// Every public field the app reads, one row each.
private struct ListingFields: View {
    let listing: PublicListing
    @Environment(\.locale) private var locale

    var body: some View {
        Text(listing.title).font(.title2).accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("discovery.detailTitle")
        ProvenanceLabels(listing: listing)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("discovery.provenance")
        if !listing.postType.isEmpty { Text(DiscoveryCopy.postType(listing.postType)) }
        if !listing.status.isEmpty { Text(LocalizedStringKey(DiscoveryCopy.status(listing.status))) }
        if !listing.category.isEmpty { Text(LocalizedStringKey(DiscoveryCopy.category(listing.category))) }
        if !listing.summary.isEmpty { Text(listing.summary) }
        if !listing.area.isEmpty { Text("discovery.serviceArea \(listing.area)") }
        if !listing.hours.isEmpty { Text("discovery.hours \(listing.hours)") }
        if !listing.eligibility.isEmpty { Text("discovery.eligibility \(listing.eligibility)") }
        if !listing.phone.isEmpty { Text("discovery.phone \(listing.phone)").textSelection(.enabled).accessibilityIdentifier("discovery.phone") }
        if !listing.website.isEmpty { Text("discovery.website \(listing.website)").textSelection(.enabled) }
        if !listing.sourceName.isEmpty { Text("discovery.source \(listing.sourceName)") }
        if !listing.sourceURL.isEmpty { Text("discovery.sourceAddress \(listing.sourceURL)").textSelection(.enabled) }
        if !listing.retrievedAt.isEmpty { Text("discovery.retrieved \(DiscoveryCopy.time(listing.retrievedAt, locale))") }
        if !listing.verifiedAt.isEmpty { Text("discovery.verified \(DiscoveryCopy.time(listing.verifiedAt, locale))") }
        if !listing.capabilities.isEmpty {
            VStack(alignment: .leading) {
                Text("discovery.capabilities").bold()
                // A capability the app does not know is still help of some other kind.
                ForEach(Array(listing.capabilities.enumerated()), id: \.offset) { _, value in
                    let key = DiscoveryCopy.category(value)
                    Text(LocalizedStringKey(key == "category.unknown" ? "category.other" : key))
                }
            }
            .accessibilityElement(children: .combine)
        }
        if !listing.languages.isEmpty {
            let names: [String] = listing.languages.map { AppLanguage.name(of: $0) }
            Text("discovery.languages \(names.joined(separator: ", "))")
        }
    }
}
