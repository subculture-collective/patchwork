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
            .navigationDestination(for: ListingSelection.self) {
                ListingDetailView(selection: $0, repository: browser.repository)
            }
            .navigationDestination(for: LinkedResource.self) {
                LinkedResourceView(link: $0, repository: browser.repository)
            }
        }
        .task { browser.start() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { browser.refreshIfExpired() }
        }
    }
}
