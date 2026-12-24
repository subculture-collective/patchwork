import SwiftUI

/// The filters on the results shown, each with its own button to take it off.
struct DiscoveryFilterSection: View {
    let browser: DiscoveryBrowser
    @Environment(\.locale) private var locale

    var body: some View {
        let filters = browser.applied.activeFilters
        if !filters.isEmpty {
            Section("filters.active") {
                ForEach(filters, id: \.self) { filter in
                    Button { browser.remove(filter) } label: {
                        HStack {
                            name(filter)
                            Spacer()
                            Image(systemName: "xmark.circle.fill")
                        }
                    }
                    .accessibilityLabel(Text("filters.remove \(name(filter))"))
                    .accessibilityIdentifier("discovery.chip.\(filter.rawValue)")
                }
                Button("filters.clearAll") { browser.clearFilters() }
                    .accessibilityIdentifier("discovery.clearFilters")
            }
        }
    }

    private func name(_ filter: DiscoveryFilter) -> Text {
        let query = browser.applied
        return switch filter {
        case .type: Text(DiscoveryCopy.kind(query.kind))
        case .category: Text(LocalizedStringKey(DiscoveryCopy.category(query.category)))
        case .service: Text(LocalizedStringKey(DiscoveryCopy.service(query.service)))
        case .program: Text(LocalizedStringKey(DiscoveryCopy.program(query.program)))
        case .libraries: Text("filters.includeLibraries")
        case .distance: Text("filters.within \(DiscoveryCopy.miles(Double(query.radiusKm), locale))")
        case .urgency: Text("filters.urgencyAtLeast \(query.urgency)")
        case .age: Text(DiscoveryCopy.age(query.maxAgeHours))
        case .status: Text(LocalizedStringKey(DiscoveryCopy.status(query.status)))
        case .dataset: Text(DiscoveryCopy.dataset(query.dataset))
        }
    }
}
