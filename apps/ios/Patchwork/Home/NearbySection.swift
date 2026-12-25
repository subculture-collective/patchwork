import SwiftUI

/// What is listed near the chosen ZIP, or near downtown Chicago until one is chosen.
struct NearbySection: View {
    let model: HomeModel
    let browse: (DiscoveryQuery, ListingSelection?, Bool) -> Void
    @Environment(\.locale) private var locale
    @State private var zip = ""

    var body: some View {
        Section {
            if model.zip.isEmpty {
                Text("home.preview").font(.footnote).accessibilityIdentifier("home.preview")
            }
            TextField("home.zip", text: $zip)
                .keyboardType(.numbersAndPunctuation)
                .autocorrectionDisabled()
                .submitLabel(.search)
                .onSubmit(find)
                .onChange(of: zip) { model.editZIP() }
                .accessibilityIdentifier("home.zip")
            if model.unknownZIP {
                Text("home.zipError").foregroundStyle(.red).accessibilityIdentifier("home.zipError")
            }
            Button("home.find", action: find)
                .accessibilityIdentifier("home.find")
            switch model.phase {
            case .loading:
                HStack(spacing: 12) {
                    ProgressView()
                    Text("home.loading")
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("home.loading")
            case .failed(let failure):
                let message: LocalizedStringKey = failure == .maintenance ? "discovery.maintenance" : "home.failed"
                Text(message).accessibilityIdentifier("home.error")
                Button("listing.retry") { model.refresh() }
                    .accessibilityIdentifier("home.retry")
            case .loaded(let listings):
                rows(listings)
            }
            Button("home.directory") { browse(HomeModel.places(model.zip), nil, false) }
                .accessibilityIdentifier("home.directory")
            Button("home.map") { browse(HomeModel.places(model.zip), nil, true) }
                .accessibilityIdentifier("home.map")
        } header: {
            let area = model.zip.isEmpty ? Text("home.chicago") : Text("home.zipArea \(model.zip)")
            Text("home.near \(area)").accessibilityIdentifier("home.near")
        }
        .onChange(of: model.unknownZIP) { _, unknown in
            guard unknown else { return }
            // VoiceOver would not otherwise notice a line that appears further down the list.
            let words = LocalizedStringResource("home.zipError", locale: locale)
            AccessibilityNotification.Announcement(String(localized: words)).post()
        }
    }

    private func find() {
        Task { await model.find(zip) }
    }

    @ViewBuilder private func rows(_ listings: NearbyListings) -> some View {
        if let reason = listings.savedBecause {
            Label(reason == .maintenance ? "discovery.maintenanceCached" : "discovery.cached",
                  systemImage: "clock.badge.exclamationmark")
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("home.stale")
        }
        Text("home.checked \(DiscoveryCopy.time(listings.fetchedAt, locale))")
            .font(.footnote)
            .accessibilityIdentifier("home.checked")
        if listings.places.isEmpty && listings.requests?.isEmpty == true {
            Text("home.empty").accessibilityIdentifier("home.empty")
        } else {
            requests(listings)
            places(listings)
        }
    }

    @ViewBuilder private func requests(_ listings: NearbyListings) -> some View {
        if let requests = listings.requests {
            if !requests.isEmpty {
                Text("home.requests").font(.headline).accessibilityAddTraits(.isHeader)
                ForEach(requests) { listing in
                    excerpt(listing, .requests, listings) {
                        Text(LocalizedStringKey(DiscoveryCopy.category(listing.category)))
                        if let updated = PublicTime.date(listing.updatedAt) {
                            Text(verbatim: updated.formatted(.relative(presentation: .named).locale(locale)))
                        }
                    }
                    .accessibilityIdentifier("home.request")
                }
            }
        } else {
            Text("home.requestsFailed").accessibilityIdentifier("home.requestsError")
        }
    }

    @ViewBuilder private func places(_ listings: NearbyListings) -> some View {
        if !listings.places.isEmpty {
            Text("home.places").font(.headline).accessibilityAddTraits(.isHeader)
            ForEach(listings.places) { listing in
                excerpt(listing, .resources, listings) {
                    if !listing.area.isEmpty { Text(listing.area) }
                    if let day = sourceDay(listing) { Text("home.sourceChecked \(day)") }
                    if let kilometers = listing.distanceKm {
                        Text("home.distance \(DiscoveryCopy.miles(kilometers, locale))")
                    }
                }
                .accessibilityIdentifier("home.place")
            }
            let reach = DiscoveryCopy.miles(Double(DiscoveryQuery.defaultDistanceKm), locale)
            Text("home.placeCount \(listings.placeTotal) \(reach)")
                .font(.footnote)
                .accessibilityIdentifier("home.count")
        }
    }

    /// The day the source was last read, in UTC as the source gives it.
    private func sourceDay(_ listing: PublicListing) -> String? {
        let time = listing.retrievedAt.isEmpty ? listing.verifiedAt : listing.retrievedAt
        var style = Date.FormatStyle(date: .abbreviated, time: .omitted).locale(locale)
        style.timeZone = .gmt
        return PublicTime.date(time)?.formatted(style)
    }

    private func excerpt<About: View>(_ listing: PublicListing, _ kind: DiscoveryKind, _ listings: NearbyListings,
                                      @ViewBuilder about: () -> About) -> some View {
        Button {
            browse(kind == .resources ? HomeModel.places(model.zip) : HomeModel.requests(model.zip),
                   ListingSelection(listing: listing, kind: kind, dataset: .all,
                                    saved: listings.savedBecause != nil, searchedZip: model.zip), false)
        } label: {
            VStack(alignment: .leading, spacing: 4) {
                Text(listing.title).font(.headline)
                about().font(.footnote)
                origin(listing.origin)
            }
            .foregroundStyle(Color.primary)
        }
    }

    /// A member's listing has no label. An origin this app does not know must not pass for one.
    @ViewBuilder private func origin(_ value: String) -> some View {
        switch value {
        case "synthetic": Text("home.example").font(.footnote).bold()
        case "sourced-public": Text("home.publicSource").font(.footnote).bold()
        case "visitor-created", "member-created": EmptyView()
        default: Text("discovery.originUnknown").font(.footnote).bold()
        }
    }
}
