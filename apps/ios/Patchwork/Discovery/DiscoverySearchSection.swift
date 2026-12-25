import SwiftUI

/// What to look for. ZIP and county need no permission; the phone's position is asked for only
/// by its own button.
struct DiscoverySearchSection: View {
    @Bindable var browser: DiscoveryBrowser
    @State private var showsFilters = false
    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL

    var body: some View {
        Section {
            Picker("discovery.listingType", selection: Binding(get: { browser.draft.kind }, set: { browser.choose($0) })) {
                ForEach(DiscoveryKind.allCases, id: \.self) { Text(DiscoveryCopy.kind($0)).tag($0) }
            }
            .accessibilityIdentifier("discovery.kind")

            field(browser.draft.kind == .resources ? "filters.searchResources" : "discovery.search",
                  text: $browser.draft.search)
                .onChange(of: browser.draft.search) { browser.limitSearch() }
                .accessibilityIdentifier("discovery.search")
            if browser.searchWasCut {
                Text("filters.searchTooLong").font(.footnote)
                    .accessibilityIdentifier("discovery.searchLimit")
            }

            if browser.draft.kind.usesArea { area }

            DisclosureGroup(isExpanded: $showsFilters) {
                filters
            } label: {
                Text("filters.more").accessibilityIdentifier("discovery.moreFilters")
            }

            Button("discovery.find") { browser.search() }
                .accessibilityIdentifier("discovery.apply")
        }
    }

    @ViewBuilder private var area: some View {
        Text("discovery.areaHelp").font(.footnote)
        field("discovery.zip", text: $browser.draft.postalCode)
            .keyboardType(.numbersAndPunctuation)
            .accessibilityIdentifier("discovery.zip")
        field("discovery.county", text: $browser.draft.county)
            .accessibilityIdentifier("discovery.county")

        Button(browser.position == nil ? "filters.useLocation" : "filters.updateLocation") { browser.searchNearby() }
            .disabled(browser.isLocating)
            .accessibilityIdentifier("discovery.near")
        if browser.isLocating {
            HStack(spacing: 12) {
                ProgressView()
                Text("filters.locating")
            }
            .accessibilityElement(children: .combine)
        }
        if let problem = browser.locationProblem {
            Text(LocalizedStringKey(DiscoveryCopy.problem(problem)))
                .accessibilityIdentifier("discovery.locationProblem")
            if problem.canChangeInSettings {
                Button("filters.openSettings") {
                    if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
                }
                .accessibilityIdentifier("discovery.openSettings")
            }
        }
        if browser.position != nil {
            Text("filters.nearYou").font(.footnote)
                .accessibilityIdentifier("discovery.locationActive")
        }
        if browser.applied.savedCenter != nil {
            Text("saved.areaActive").font(.footnote)
                .accessibilityIdentifier("discovery.savedArea")
        }
        if browser.applied.mapCircle != nil {
            Text("places.areaActive").font(.footnote)
                .accessibilityIdentifier("places.areaActive")
        }
        if browser.hasArea {
            Button("filters.clearArea") { browser.clearArea() }
                .accessibilityIdentifier("discovery.clearArea")
        }
    }

    @ViewBuilder private var filters: some View {
        let kind = browser.draft.kind
        if kind == .resources {
            Picker("filters.service", selection: $browser.draft.service) {
                Text("filters.allServices").tag("")
                ForEach(DiscoveryQuery.services, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.service($0))).tag($0)
                }
            }
            .accessibilityIdentifier("discovery.service")
            Picker("filters.program", selection: $browser.draft.program) {
                Text("filters.allPrograms").tag("")
                ForEach(DiscoveryQuery.programs, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.program($0))).tag($0)
                }
            }
            .accessibilityIdentifier("discovery.program")
            Text("filters.programHelp").font(.footnote)
        }
        if kind.usesArea {
            Picker("discovery.category", selection: $browser.draft.category) {
                Text("discovery.allCategories").tag("")
                ForEach(kind.categories, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.category($0))).tag($0)
                }
            }
            .accessibilityIdentifier("discovery.category")
        }
        if kind == .resources {
            Toggle("filters.includeLibraries", isOn: $browser.draft.includeLibraries)
                .accessibilityIdentifier("discovery.libraries")
            // Only a ZIP or a point has a distance to choose; a county covers itself.
            if browser.draft.county.isEmpty
                && (browser.position != nil || browser.draft.savedCenter != nil || !browser.draft.postalCode.isEmpty) {
                Picker("filters.distance", selection: distance) {
                    ForEach(distanceChoices, id: \.self) {
                        Text("filters.within \(DiscoveryCopy.miles(Double($0), locale))").tag($0)
                    }
                }
                .accessibilityIdentifier("discovery.distanceFilter")
            }
        }
        if kind.isPosts {
            Picker("filters.urgency", selection: $browser.draft.urgency) {
                Text("filters.anyUrgency").tag(0)
                ForEach(1...5, id: \.self) { Text("filters.urgencyAtLeast \($0)").tag($0) }
            }
            .accessibilityIdentifier("discovery.urgency")
            Picker("filters.updated", selection: $browser.draft.maxAgeHours) {
                Text(DiscoveryCopy.age(0)).tag(0)
                ForEach(DiscoveryQuery.ageChoicesHours, id: \.self) { Text(DiscoveryCopy.age($0)).tag($0) }
            }
            .accessibilityIdentifier("discovery.age")
        }
        if !kind.statuses.isEmpty {
            Picker("discovery.status", selection: $browser.draft.status) {
                Text("discovery.allStatuses").tag("")
                ForEach(kind.statuses, id: \.self) {
                    Text(LocalizedStringKey(DiscoveryCopy.status($0))).tag($0)
                }
            }
            .accessibilityIdentifier("discovery.status")
        }
        Picker("discovery.dataset", selection: $browser.draft.dataset) {
            ForEach(DiscoveryDataset.allCases, id: \.self) { Text(DiscoveryCopy.dataset($0)).tag($0) }
        }
        .accessibilityIdentifier("discovery.dataset")
    }

    /// A saved search can hold a distance that is not on the list.
    private var distanceChoices: [Int] {
        Set(DiscoveryQuery.distanceChoicesKm + [distance.wrappedValue]).sorted()
    }

    /// The default distance is stored as no choice, so that it does not show as a filter.
    private var distance: Binding<Int> {
        Binding(
            get: { browser.draft.radiusKm == 0 ? DiscoveryQuery.defaultDistanceKm : browser.draft.radiusKm },
            set: { browser.draft.radiusKm = $0 == DiscoveryQuery.defaultDistanceKm ? 0 : $0 })
    }

    private func field(_ title: LocalizedStringKey, text: Binding<String>) -> some View {
        TextField(title, text: text)
            .autocorrectionDisabled()
            .submitLabel(.search)
            .onSubmit { browser.search() }
    }
}
