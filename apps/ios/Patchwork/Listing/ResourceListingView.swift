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
    @Environment(ListingEditing.self) private var editing
    // Not private: that would make the memberwise initializer private too.
    @State var phase = Phase.loading
    @State var attempt = 0
    /// The eligibility answers. They live as long as this screen and go nowhere else.
    @State var check = EligibilityCheck()
    @State var reporting = false
    /// The signed-in person's claim on this listing.
    @State var claim: ClaimModel?
    /// A moderator's links for the provider, once they were opened.
    @State var links: AdminToolModel<ProviderLink>?
    /// The chosen trip options and the trips found. The starting point is in neither.
    @State var planner = TripPlanner(api: ResourceListingView.travel, position: devicePosition())
    private static let travel = TravelAPI(http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL))
    /// Moves on each minute, so that "open now" stays true while the screen is open.
    @State var now = Date()

    var body: some View {
        ScrollViewReader { list in page(list) }
    }

    private func page(_ list: ScrollViewProxy) -> some View {
        List {
            switch phase {
            case .loaded(let listing):
                ResourceListingSections(listing: listing, now: now, check: $check)
                Section { SaveListing(uri: listing.uri) }
                OwnListingEntry(uri: listing.uri)
                AskNeighbors(listing: listing, searchedZip: searchedZip)
                if let address = listing.address, let directions = listing.directions {
                    TripPlannerSections(planner: planner, uri: listing.uri, address: address, directions: directions)
                }
                // Only an imported public listing can be claimed. The page already says when it is.
                if !listing.isDemo, let source = listing.source, ownClaim != nil || source.claimStatus != "claimed" {
                    ListingClaimSections(status: source.claimStatus, model: ownClaim)
                }
                if takesProviderLinks(listing), let reviewer {
                    if let ownLinks {
                        ProviderLinkSections(model: ownLinks, listing: listing.uri)
                    } else {
                        Section {
                            Button("provider.title") { openLinks(reviewer, listing) }
                                .accessibilityIdentifier("provider.open")
                        }
                    }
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
                    OwnListingEntry(uri: listing.uri)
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
        .screenTitle("discovery.resources")
        .coveredInAppSwitcher(check.shown || reporting || planner.showsPosition
            || ownClaim?.formOpen == true || ownClaim?.claims?.isEmpty == false
            || links != nil)
        .modifier(AdminTool(model: ownLinks, allowed: reviewer != nil, tag: "provider",
                            created: "provider.created", list: list))
        .navigationBarTitleDisplayMode(.inline)
        .task(id: attempt) { await read() }
        // What was saved, or refused, in the editor is read again.
        .onChange(of: editing.changes[uri]) { attempt += 1 }
        .task { await keepTime() }
        .task(id: claimSubject) { await readClaim() }
        // A position that arrives after the screen was left is not sent.
        .onDisappear {
            planner.cancel()
            closeLinks()
        }
        .task(id: ownLinks.map(ObjectIdentifier.init)) { await ownLinks?.start() }
        .onChange(of: reviewer.map(ObjectIdentifier.init)) { closeLinks() }
        .onChange(of: phase) {
            if case .loaded(let listing) = phase, !takesProviderLinks(listing) { closeLinks() }
        }
        // As on the web, someone else who signs in does not see what was answered.
        .onChange(of: auth.state.identity?.did) { check = EligibilityCheck() }
    }

    private var member: Member? { auth.state.phase == .ready ? auth.member : nil }

    /// Nil when nobody is signed in, and never another session's.
    private var ownClaim: ClaimModel? { claim?.member === member ? claim : nil }

    /// The signed-in person when the app offers them links for a provider.
    private var reviewer: Member? { auth.state.identity?.moderates == true ? member : nil }

    /// Nil until they were opened, and never another session's.
    private var ownLinks: AdminToolModel<ProviderLink>? { links?.member === reviewer ? links : nil }

    /// An organization that manages a listing keeps it right itself.
    private func takesProviderLinks(_ listing: ResourceListing) -> Bool {
        !listing.isDemo && listing.source?.claimStatus == "unclaimed"
    }

    private func openLinks(_ reviewer: Member, _ listing: ResourceListing) {
        links = AdminToolModel(member: reviewer, web: AppConfiguration.current.webOrigin,
                               gate: UnlockGate(lock: PhoneLock.standard())) { [uri = listing.uri] in
            try await $0.links(uri)
        }
    }

    private func closeLinks() {
        links?.leave()
        links = nil
    }

    private struct ClaimSubject: Equatable {
        let session: ObjectIdentifier?
        let claimable: Bool
    }

    /// Who is signed in, and whether there is a public listing to claim.
    private var claimSubject: ClaimSubject {
        var claimable = false
        if case .loaded(let listing) = phase { claimable = !listing.isDemo && listing.source != nil }
        return ClaimSubject(session: member.map(ObjectIdentifier.init), claimable: claimable)
    }

    /// Another session starts with nothing of the last one's.
    private func readClaim() async {
        if claim?.member !== member { claim = member.map { ClaimModel(member: $0, uri: uri) } }
        if claimSubject.claimable { await claim?.load() }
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
