import SwiftUI

struct BrowseView: View {
    @State private var browser = DiscoveryBrowser(repository: DiscoveryRepository(
        baseURL: AppConfiguration.current.apiBaseURL,
        geographyDirectory: Bundle.main.resourceURL ?? Bundle.main.bundleURL), location: BrowseView.location())
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    var body: some View {
        NavigationStack {
            List {
                Text("shell.welcome")
                DiscoverySearchSection(browser: browser)
                DiscoveryFilterSection(browser: browser)
                DiscoveryResultsSection(browser: browser)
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
            let words = String.LocalizationValue(DiscoveryCopy.problem(problem))
            AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale))).post()
        }
    }

    @MainActor private static func location() -> PositionProvider {
        if let problem = AppConfiguration.current.testLocationProblem { return RefusedPosition(problem: problem) }
        return DeviceLocation()
    }
}
