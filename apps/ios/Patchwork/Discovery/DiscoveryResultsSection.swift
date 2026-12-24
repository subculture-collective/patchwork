import SwiftUI

/// The listings for the last search, with when they were fetched and which page they are.
struct DiscoveryResultsSection: View {
    let browser: DiscoveryBrowser
    @Environment(\.locale) private var locale

    var body: some View {
        Section {
            switch browser.phase {
            case .loading:
                HStack(spacing: 12) {
                    ProgressView()
                    Text("discovery.loading")
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("discovery.loading")
            case .failed(let failure):
                Text(DiscoveryCopy.failure(failure))
                    .accessibilityIdentifier("discovery.error")
            case .loaded(let result):
                list(result)
            }
        }
    }

    @ViewBuilder private func list(_ result: DiscoveryResult) -> some View {
        let page = result.page
        if let reason = result.savedBecause {
            Label(reason == .maintenance ? "discovery.maintenanceCached" : "discovery.cached",
                  systemImage: "clock.badge.exclamationmark")
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("discovery.stale")
        }
        VStack(alignment: .leading) {
            Text("discovery.fetched \(DiscoveryCopy.time(page.fetchedAt, locale))")
            if let projected = page.projectedAt {
                Text("discovery.projected \(DiscoveryCopy.time(projected, locale))")
            }
        }
        .font(.footnote)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("discovery.fetched")

        if page.listings.isEmpty {
            Text("discovery.empty").accessibilityIdentifier("discovery.empty")
        } else {
            Text("discovery.resultCount \(page.total)").accessibilityIdentifier("discovery.count")
            // The server's order for resources near a place.
            if browser.applied.kind == .resources && browser.hasArea {
                Text("filters.nearestFirst").font(.footnote).accessibilityIdentifier("discovery.order")
            }
        }
        // The web app saves searches for public resources only.
        if browser.applied.kind == .resources && result.savedBecause == nil { SaveSearch(browser: browser) }
        ForEach(page.listings) { listing in
            NavigationLink(value: ListingSelection(listing: listing, kind: browser.applied.kind,
                                                   dataset: browser.applied.dataset, saved: result.savedBecause != nil,
                                                   searchedZip: browser.applied.postalCode)) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(listing.title).font(.headline)
                    if browser.applied.kind == .posts {
                        Text(DiscoveryCopy.postType(listing.postType)).font(.footnote)
                    }
                    if let kilometers = listing.distanceKm, browser.hasArea {
                        distance(DiscoveryCopy.miles(kilometers, locale)).font(.footnote)
                    }
                    ProvenanceLabels(listing: listing)
                    if !listing.summary.isEmpty { Text(listing.summary).lineLimit(3) }
                }
            }
            .accessibilityIdentifier("discovery.card")
        }
        if page.page > 1 {
            Button("discovery.previous") { browser.show(page: page.page - 1) }
                .accessibilityIdentifier("discovery.previous")
        }
        if page.hasNextPage {
            Button("discovery.next") { browser.show(page: page.page + 1) }
                .accessibilityIdentifier("discovery.next")
        }
        if page.page > 1 || page.hasNextPage {
            Text("discovery.page \(page.page)").font(.footnote).accessibilityIdentifier("discovery.page")
        }
    }

    /// Always "about", and from where: the server rounds the places of listings.
    private func distance(_ miles: String) -> Text {
        if browser.position != nil { return Text("filters.distanceYou \(miles)") }
        if browser.applied.mapCircle != nil { return Text("places.distance \(miles)") }
        if !browser.applied.county.isEmpty { return Text("filters.distanceCounty \(miles)") }
        if browser.applied.savedCenter != nil { return Text("saved.distanceArea \(miles)") }
        return Text("filters.distanceZip \(miles) \(browser.applied.postalCode)")
    }
}
