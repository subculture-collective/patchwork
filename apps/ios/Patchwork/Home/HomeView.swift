import SwiftUI

/// The first screen, as on the web: crisis numbers, what is listed near a ZIP and the main ways in.
/// The numbers and the links are drawn without waiting for anything.
struct HomeView: View {
    @State private var model: HomeModel
    /// Shows a search on the Browse tab, with a listing open on top of it if one is given, as a list or on the map.
    let browse: (DiscoveryQuery, ListingSelection?, Bool) -> Void
    /// Opens a member's screen on the Account tab, which asks for a sign-in first.
    let open: (MemberPage) -> Void

    init(repository: DiscoveryRepository, browse: @escaping (DiscoveryQuery, ListingSelection?, Bool) -> Void,
         open: @escaping (MemberPage) -> Void) {
        let http = PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL)
        _model = State(initialValue: HomeModel(repository: repository,
                                               givingEnabled: { try await GivingAPI.enabled(over: http) }))
        self.browse = browse
        self.open = open
    }

    var body: some View {
        NavigationStack {
            List {
                CrisisSection()
                Section {
                    Text("home.heading").font(.title2).accessibilityAddTraits(.isHeader)
                    Button("home.ask") { open(.posting) }
                        .accessibilityIdentifier("home.ask")
                    Button("home.seeNearby") { browse(HomeModel.requests(model.zip), nil, false) }
                        .accessibilityIdentifier("home.seeNearby")
                }
                NearbySection(model: model, browse: browse)
                Section("home.start") {
                    way("home.needsTitle", "home.needs", "home.needsAction", id: "home.needs") {
                        browse(HomeModel.requests(model.zip), nil, false)
                    }
                    way("home.offerTitle", "home.offer", "home.offerAction", id: "home.offer") {
                        open(.volunteering)
                    }
                    way("home.serviceTitle", "home.service", "home.serviceAction", id: "home.service") {
                        open(.organizations)
                    }
                }
                PolicySection()
                SupportSection(off: model.givingOff)
            }
            .scrollDismissesKeyboard(.interactively)
            .screenTitle("app.title")
        }
        .onAppear { model.refresh() }
    }

    private func way(_ title: LocalizedStringKey, _ about: LocalizedStringKey, _ action: LocalizedStringKey,
                     id: String, open: @escaping () -> Void) -> some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.headline).foregroundStyle(Color.primary)
                Text(about).foregroundStyle(Color.primary)
                Text(action)
            }
        }
        .accessibilityIdentifier(id)
    }
}

/// The safety note, and the pages and contact that open without signing in.
private struct PolicySection: View {
    @Environment(\.openURL) private var openURL
    /// The address to use by hand, on a phone that cannot open it.
    @State private var unopened: String?

    var body: some View {
        Section {
            Text("home.safety")
            page("home.terms", .terms, id: "home.terms")
            page("home.privacy", .privacy, id: "home.privacy")
            page("home.guidelines", .guidelines, id: "home.guidelines")
            Button("home.support") {
                guard let url = URL(string: HomeLinks.support) else { return }
                open(url, or: HomeLinks.supportAddress)
            }
            .accessibilityIdentifier("home.support")
            if let unopened {
                Text("listing.unopened \(unopened)").textSelection(.enabled)
                    .accessibilityIdentifier("home.unopened")
            }
        } header: {
            Text("home.notEmergency")
        }
    }

    private func page(_ title: LocalizedStringKey, _ page: HomeLinks.LegalPage, id: String) -> some View {
        Button(title) {
            let url = HomeLinks.legal(page, on: AppConfiguration.current.webOrigin)
            open(url, or: url.absoluteString)
        }
        .accessibilityIdentifier(id)
    }

    private func open(_ url: URL, or text: String) {
        openURL(url) { unopened = $0 ? nil : text }
    }
}
