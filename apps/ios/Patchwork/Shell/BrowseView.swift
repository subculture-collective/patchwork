import SwiftUI

struct BrowseView: View {
    let browser: DiscoveryBrowser
    @Binding var path: NavigationPath
    @Binding var showsMap: Bool
    @State private var map: RequestMapModel
    @State private var places: PlaceMapModel
    @State private var isOnScreen = false

    private enum Mode: CaseIterable { case list, map }
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    init(browser: DiscoveryBrowser, path: Binding<NavigationPath>, showsMap: Binding<Bool>,
         repository: DiscoveryRepository, resources: URL) {
        self.browser = browser
        _path = path
        _showsMap = showsMap
        _places = State(initialValue: PlaceMapModel(repository: repository, site: AppConfiguration.current.webOrigin))
        _map = State(initialValue: RequestMapModel(repository: repository, site: AppConfiguration.current.webOrigin,
                                                   stateBounds: resources.appending(path: "map/state-bounds.json")))
    }

    var body: some View {
        NavigationStack(path: $path) {
            List {
                Text("shell.welcome")
                DiscoverySearchSection(browser: browser)
                DiscoveryFilterSection(browser: browser)
                // Volunteers and organizations have no place on a map.
                if browser.applied.kind.usesArea {
                    ChoiceButtons(choices: Mode.allCases, chosen: showsMap ? .map : .list, identifier: "discovery",
                                  name: { $0 == .map ? "map.view" : "map.listView" }, choose: { showsMap = $0 == .map })
                }
                if mapped != nil {
                    RequestMapSections(browser: browser, model: map) { showsMap = false }
                } else if showsMap && browser.applied.kind == .resources {
                    PlaceMapSections(browser: browser, model: places, showList: { showsMap = false }, open: { path.append($0) })
                } else {
                    if browser.applied.kind == .resources { AddListing(browser: browser) }
                    DiscoveryResultsSection(browser: browser)
                }
                // Below the listings, as on the web's directory.
                CrisisSection()
            }
            .onAppear { isOnScreen = true }
            .onDisappear { isOnScreen = false }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("app.title")
            .toolbar {
                NavigationLink { AboutView() } label: { Label("shell.about", systemImage: "info.circle") }
                    .accessibilityIdentifier("browse.about")
            }
            .listingDestinations(browser.repository)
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
        .onChange(of: placed) { _, query in
            if let query { places.show(query) } else { places.hide() }
        }
        .onChange(of: DiscoveryCopy.placesHeading(places, locale)) { _, heading in
            if let heading { AccessibilityNotification.Announcement(heading).post() }
        }
        .onChange(of: places.placesFailed) { _, failed in
            if failed { announce("places.failed") }
        }
        .onChange(of: places.isUnavailable) { _, isUnavailable in
            if placed != nil && isUnavailable { announce("map.unavailable") }
        }
    }

    /// The search on the map, while the map is what is shown.
    private var mapped: DiscoveryQuery? { showsMap && browser.applied.kind.isPosts ? browser.applied : nil }

    /// The same for places, only while they can be seen: an approval may end before the map comes back.
    private var placed: DiscoveryQuery? {
        let isSeen = showsMap && isOnScreen && scenePhase != .background
        return isSeen && browser.applied.kind == .resources ? browser.applied : nil
    }

    private func announce(_ words: String.LocalizationValue) {
        AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale))).post()
    }
}

extension DiscoveryRepository {
    /// Public discovery against this build's API, with the packaged ZIP and county points.
    static func forThisApp() -> DiscoveryRepository {
        DiscoveryRepository(baseURL: AppConfiguration.current.apiBaseURL,
                            geographyDirectory: Bundle.main.resourceURL ?? Bundle.main.bundleURL)
    }
}

extension View {
    /// The pages that the results of a search lead to.
    func listingDestinations(_ repository: DiscoveryRepository) -> some View {
        navigationDestination(for: ListingSelection.self) { selection in
            if selection.kind == .resources {
                ResourceListingView(uri: selection.listing.id, dataset: selection.dataset,
                                    summary: selection.listing, searchedZip: selection.searchedZip,
                                    repository: repository)
            } else {
                ListingDetailView(selection: selection, repository: repository)
            }
        }
        .navigationDestination(for: LinkedResource.self) { link in
            // Another link can take the place of the last one.
            ResourceListingView(uri: link.uri, dataset: link.dataset, repository: repository).id(link)
        }
        .navigationDestination(for: LinkedPost.self) { link in
            LinkedPostView(uri: link.uri, repository: repository).id(link)
        }
    }
}
