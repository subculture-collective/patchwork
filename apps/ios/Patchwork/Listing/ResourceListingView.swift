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
    @Environment(NativeAuth.self) private var auth
    // Not private: that would make the memberwise initializer private too.
    @State var phase = Phase.loading
    @State var attempt = 0
    /// The eligibility answers. They live as long as this screen and go nowhere else.
    @State var check = EligibilityCheck()
    @State var reporting = false
    /// The chosen trip options and the trips found. The starting point is in neither.
    @State var planner = TripPlanner(api: ResourceListingView.travel, position: devicePosition())
    private static let travel = TravelAPI(http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL))
    /// Moves on each minute, so that "open now" stays true while the screen is open.
    @State var now = Date()

    var body: some View {
        List {
            switch phase {
            case .loaded(let listing):
                ResourceListingSections(listing: listing, now: now, check: $check)
                Section { SaveListing(uri: listing.uri) }
                AskNeighbors(listing: listing, searchedZip: searchedZip)
                if let address = listing.address, let directions = listing.directions {
                    TripPlannerSections(planner: planner, uri: listing.uri, address: address, directions: directions)
                }
                // A demonstration listing takes no reports, as on the web.
                if !listing.isDemo { ListingReport(uri: listing.uri, open: $reporting) }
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
                    ResourceListingSections(listing: listing, isSaved: true, check: $check)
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
        .scrollDismissesKeyboard(.immediately)
        .navigationTitle(Text("discovery.resources"))
        .coveredInAppSwitcher(check.shown || reporting || planner.showsPosition)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: attempt) { await read() }
        .task { await keepTime() }
        // A position that arrives after the screen was left is not sent.
        .onDisappear { planner.cancel() }
        // As on the web, someone else who signs in does not see what was answered.
        .onChange(of: auth.state.identity?.did) { check = EligibilityCheck() }
    }

    private func keepTime() async {
        while !Task.isCancelled {
            now = Date()
            try? await Task.sleep(for: .seconds(60 - now.timeIntervalSince1970.truncatingRemainder(dividingBy: 60)))
        }
    }

    private func read() async {
        phase = .loading
        do {
            let listing = try await repository.listing(uri: uri, dataset: dataset)
            now = Date()
            phase = .loaded(listing)
        } catch {
            if !Task.isCancelled { phase = .failed(error as? DiscoveryFailure ?? .failed) }
        }
    }
}
