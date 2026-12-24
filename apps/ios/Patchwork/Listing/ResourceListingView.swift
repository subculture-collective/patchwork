import SwiftUI

/// One public resource. It reads the listing again each time it opens.
struct ResourceListingView: View {
    enum Phase: Equatable {
        case loading, loaded(ResourceListing), failed(DiscoveryFailure)
    }

    let uri: String
    let dataset: DiscoveryDataset
    /// The list's card, when the listing was opened from a list.
    var summary: PublicListing?
    /// The ZIP that was searched for, if any.
    var searchedZip = ""
    let repository: DiscoveryRepository
    // Not private: that would make the memberwise initializer private too.
    @State var phase = Phase.loading
    @State var attempt = 0

    var body: some View {
        List {
            switch phase {
            case .loaded(let listing):
                ResourceListingSections(listing: listing)
                AskNeighbors(listing: listing, searchedZip: searchedZip)
            // A listing the server says is gone shows nothing that was saved about it.
            case .failed(let failure) where failure != .notFound:
                Section {
                    Text(failure == .maintenance ? "discovery.maintenance" : "listing.failed")
                        .accessibilityIdentifier("listing.error")
                    if summary != nil { Text("listing.saved").accessibilityIdentifier("listing.saved") }
                    Button("listing.retry") { attempt += 1 }.accessibilityIdentifier("listing.retry")
                }
                if let summary {
                    let listing = ResourceListing(saved: summary)
                    ResourceListingSections(listing: listing, isSaved: true)
                    AskNeighbors(listing: listing, searchedZip: searchedZip)
                }
            default:
                if let summary { Text(summary.title).font(.title2).accessibilityAddTraits(.isHeader) }
                if phase == .loading {
                    ProgressView { Text("listing.loading") }
                } else {
                    Text("listing.missing").accessibilityIdentifier("listing.error")
                }
            }
        }
        .navigationTitle(Text("discovery.resources"))
        .navigationBarTitleDisplayMode(.inline)
        .task(id: attempt) { await read() }
    }

    private func read() async {
        phase = .loading
        do { phase = .loaded(try await repository.listing(uri: uri, dataset: dataset)) }
        catch { if !Task.isCancelled { phase = .failed(error as? DiscoveryFailure ?? .failed) } }
    }
}
