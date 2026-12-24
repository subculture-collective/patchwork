import SwiftUI

/// An opened saved search: the same search as on Browse, run afresh, after whatever of it could not
/// be carried over.
struct SavedSearchView: View {
    private let search: OpenedSearch
    @State private var browser: DiscoveryBrowser

    init(search: OpenedSearch, repository: DiscoveryRepository) {
        self.search = search
        _browser = State(initialValue: DiscoveryBrowser(repository: repository, location: devicePosition(),
                                                        query: search.query))
    }

    var body: some View {
        List {
            if !search.leftOut.isEmpty {
                Section {
                    Text("saved.leftOut").accessibilityIdentifier("saved.leftOut")
                    ForEach(search.leftOut, id: \.self) { name($0).accessibilityIdentifier("saved.leftOut.name") }
                }
            }
            if search.rounded {
                Section { Text("saved.rounded").accessibilityIdentifier("saved.rounded") }
            }
            DiscoverySearchSection(browser: browser)
            DiscoveryFilterSection(browser: browser)
            DiscoveryResultsSection(browser: browser)
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(Text("saved.search"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        .listingDestinations(browser.repository)
        .task { browser.start() }
    }

    /// The filter in the app's words, or as the server names it when the app has none.
    private func name(_ left: LeftOut) -> Text {
        let known: LocalizedStringKey? = switch left.field {
        case "text": "discovery.search"
        case "postalCode": "discovery.zip"
        case "center": "saved.area"
        case "radiusMeters": "filters.distance"
        case "postType": "discovery.listingType"
        case "category", "resourceCategory": "discovery.category"
        case "resourceService": "filters.service"
        case "resourceProgram": "filters.program"
        case "includeLibraries": "filters.includeLibraries"
        case "status": "discovery.status"
        case "minUrgency": "filters.urgency"
        default: nil
        }
        guard let known else { return Text("saved.unknownFilter \(left.field)") }
        return left.value.isEmpty ? Text(known) : Text("saved.filterValue \(Text(known)) \(left.value)")
    }
}
