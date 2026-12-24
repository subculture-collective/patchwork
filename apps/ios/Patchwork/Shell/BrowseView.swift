import SwiftUI

struct BrowseView: View {
    @State private var browser = DiscoveryBrowser(repository: DiscoveryRepository(
        baseURL: AppConfiguration.current.apiBaseURL,
        geographyDirectory: Bundle.main.resourceURL ?? Bundle.main.bundleURL))
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        NavigationStack {
            List {
                Text("shell.welcome")
                DiscoverySearchSection(browser: browser)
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
                                        summary: selection.listing, repository: browser.repository)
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
    }
}
