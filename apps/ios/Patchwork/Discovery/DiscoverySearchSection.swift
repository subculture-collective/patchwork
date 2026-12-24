import SwiftUI

/// What to look for. ZIP and county work without the location permission, which the app never asks for.
struct DiscoverySearchSection: View {
    @Bindable var browser: DiscoveryBrowser

    var body: some View {
        Section {
            Picker("discovery.listingType", selection: Binding(get: { browser.draft.kind }, set: { browser.choose($0) })) {
                ForEach(DiscoveryKind.allCases, id: \.self) { Text(DiscoveryCopy.kind($0)).tag($0) }
            }
            .accessibilityIdentifier("discovery.kind")

            field("discovery.search", text: $browser.draft.search)
                .accessibilityIdentifier("discovery.search")

            if browser.draft.kind.usesArea {
                Text("discovery.areaHelp").font(.footnote)
                field("discovery.zip", text: $browser.draft.postalCode)
                    .keyboardType(.numbersAndPunctuation)
                    .accessibilityIdentifier("discovery.zip")
                field("discovery.county", text: $browser.draft.county)
                    .accessibilityIdentifier("discovery.county")
                Picker("discovery.category", selection: $browser.draft.category) {
                    Text("discovery.allCategories").tag("")
                    ForEach(browser.draft.kind.categories, id: \.self) {
                        Text(LocalizedStringKey(DiscoveryCopy.category($0))).tag($0)
                    }
                }
                .accessibilityIdentifier("discovery.category")
            }
            if !browser.draft.kind.statuses.isEmpty {
                Picker("discovery.status", selection: $browser.draft.status) {
                    Text("discovery.allStatuses").tag("")
                    ForEach(browser.draft.kind.statuses, id: \.self) {
                        Text(LocalizedStringKey(DiscoveryCopy.status($0))).tag($0)
                    }
                }
                .accessibilityIdentifier("discovery.status")
            }
            Picker("discovery.dataset", selection: $browser.draft.dataset) {
                ForEach(DiscoveryDataset.allCases, id: \.self) { Text(DiscoveryCopy.dataset($0)).tag($0) }
            }
            .accessibilityIdentifier("discovery.dataset")

            Button("discovery.find") { browser.search() }
                .accessibilityIdentifier("discovery.apply")
        }
    }

    private func field(_ title: LocalizedStringKey, text: Binding<String>) -> some View {
        TextField(title, text: text)
            .autocorrectionDisabled()
            .submitLabel(.search)
            .onSubmit { browser.search() }
    }
}
