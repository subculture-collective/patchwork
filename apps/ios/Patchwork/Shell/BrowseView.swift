import SwiftUI

struct BrowseView: View {
    private static let resources = Bundle.main.resourceURL ?? Bundle.main.bundleURL
    @State private var browser: DiscoveryBrowser
    @State private var map: RequestMapModel
    @State private var mode = Mode.list

    private enum Mode: CaseIterable { case list, map }
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    init() {
        let repository = DiscoveryRepository(baseURL: AppConfiguration.current.apiBaseURL,
                                             geographyDirectory: Self.resources)
        _browser = State(initialValue: DiscoveryBrowser(repository: repository, location: Self.location()))
        _map = State(initialValue: RequestMapModel(repository: repository, site: AppConfiguration.current.webOrigin,
                                                   stateBounds: Self.resources.appending(path: "map/state-bounds.json")))
    }

    var body: some View {
        NavigationStack {
            List {
                Text("shell.welcome")
                DiscoverySearchSection(browser: browser)
                DiscoveryFilterSection(browser: browser)
                // The server counts only requests and offers for the map.
                if browser.applied.kind.isPosts {
                    ChoiceButtons(choices: Mode.allCases, chosen: mode, identifier: "discovery",
                                  name: { $0 == .map ? "map.view" : "map.listView" }, choose: { mode = $0 })
                }
                if mapped != nil {
                    RequestMapSections(browser: browser, model: map) { mode = .list }
                } else {
                    DiscoveryResultsSection(browser: browser)
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle(Text("app.title"))
            .toolbar {
                NavigationLink { AboutView() } label: { Label("shell.about", systemImage: "info.circle") }
                    .accessibilityIdentifier("browse.about")
            }
            .navigationDestination(for: ListingSelection.self) { selection in
                if selection.kind == .resources {
                    ResourceListingView(uri: selection.listing.id, dataset: selection.dataset,
                                        summary: selection.listing, searchedZip: selection.searchedZip,
                                        repository: browser.repository)
                } else {
                    ListingDetailView(selection: selection, repository: browser.repository)
                }
            }
            .navigationDestination(for: LinkedResource.self) { link in
                ResourceListingView(uri: link.uri, dataset: link.dataset, repository: browser.repository)
            }
        }
        .task { browser.start() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { browser.refreshIfExpired() }
        }
        .onChange(of: browser.locationProblem) { _, problem in
            guard let problem else { return }
            // VoiceOver would not otherwise notice a line that appears further down the list.
            announce(String.LocalizationValue(DiscoveryCopy.problem(problem)))
        }
        .onChange(of: mapped) { _, query in
            if let query { map.open(query) }
        }
        .onChange(of: DiscoveryCopy.mapHeading(map, locale)) { _, heading in
            if mapped != nil { AccessibilityNotification.Announcement(heading).post() }
        }
        .onChange(of: map.isUnavailable) { _, isUnavailable in
            if mapped != nil && isUnavailable { announce("map.unavailable") }
        }
    }

    /// The search on the map, while the map is what is shown.
    private var mapped: DiscoveryQuery? { mode == .map && browser.applied.kind.isPosts ? browser.applied : nil }

    private func announce(_ words: String.LocalizationValue) {
        AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale))).post()
    }

    @MainActor private static func location() -> PositionProvider {
        if let problem = AppConfiguration.current.testLocationProblem { return RefusedPosition(problem: problem) }
        return DeviceLocation()
    }
}
