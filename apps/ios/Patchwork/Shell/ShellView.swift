import SwiftUI

/// The app's tabs. Home comes first and can send the person on to Browse or Account.
struct ShellView: View {
    enum Page: String { case home, browse, account, settings }

    @AppStorage(AppLanguage.storageKey) private var language = AppLanguage.system
    @Environment(\.locale) private var device
    @Environment(NativeAuth.self) private var auth
    private let languages = AppLanguage.available(in: Bundle.main.localizations)
    private static let resources = Bundle.main.resourceURL ?? Bundle.main.bundleURL
    private static let repository = DiscoveryRepository.forThisApp()

    @State private var page = AppConfiguration.current.testStartTab.flatMap(Page.init(rawValue:)) ?? .home
    @State private var browser = DiscoveryBrowser(repository: ShellView.repository, location: devicePosition())
    @State private var showsMap = false
    @State private var browsePath = NavigationPath()
    @State private var accountPath = NavigationPath()

    var body: some View {
        VStack(spacing: 0) {
            // The Account tab asks for the consent itself.
            RestrictionNotices(openAccount: page == .account ? nil : { page = .account })
            TabView(selection: $page) {
                HomeView(repository: Self.repository, browse: browse, open: open)
                    .tabItem { Label("home.tab", systemImage: "house") }
                    .tag(Page.home)
                BrowseView(browser: browser, path: $browsePath, showsMap: $showsMap, repository: Self.repository,
                           resources: Self.resources)
                    .tabItem { Label("shell.browse", systemImage: "map") }
                    .tag(Page.browse)
                // A sign-in or sign-out gives the account view another identity. Without a container that stays, the tab
                // bar takes that for another tab and goes back to its first one.
                ZStack { AccountView(path: $accountPath) }
                    .tabItem { Label("account.title", systemImage: "person.crop.circle") }
                    .tag(Page.account)
                SettingsView(language: $language, languages: languages)
                    .tabItem { Label("shell.settings", systemImage: "gearshape") }
                    .tag(Page.settings)
            }
        }
        .listingEditorHost()
        .safetyQuestions(.shell)
        .tint(Color("PatchworkAccent"))
        .environment(\.locale, AppLanguage.locale(for: language, available: languages, device: device))
        // What one person opened is not left for the next.
        .onChange(of: auth.member.map(ObjectIdentifier.init)) { old, _ in
            if old != nil { accountPath = NavigationPath() }
        }
    }

    private func browse(_ query: DiscoveryQuery, _ listing: ListingSelection?, onMap: Bool) {
        browser.show(query)
        showsMap = onMap
        browsePath = listing.map { NavigationPath([$0]) } ?? NavigationPath()
        page = .browse
    }

    private func open(_ member: MemberPage) {
        accountPath = NavigationPath([member])
        page = .account
    }
}
