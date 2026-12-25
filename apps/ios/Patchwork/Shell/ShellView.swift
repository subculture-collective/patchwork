import SwiftUI

/// The app's tabs. Home comes first and can send the person on to Browse or Account.
struct ShellView: View {
    enum Page: String { case home, browse, account, settings }

    /// Replaces this view with a new one, which closes everything that is open.
    let reopen: () -> Void

    @AppStorage(AppLanguage.storageKey) private var language = AppLanguage.system
    @Environment(\.locale) private var device
    @Environment(NativeAuth.self) private var auth
    @Environment(Arrivals.self) private var arrivals
    @Environment(PushInstallation.self) private var push
    @Environment(\.scenePhase) private var scenePhase
    private let languages = AppLanguage.available(in: Bundle.main.localizations)
    private static let resources = Bundle.main.resourceURL ?? Bundle.main.bundleURL
    private static let repository = DiscoveryRepository.forThisApp()

    @State private var page = AppConfiguration.current.testStartTab.flatMap(Page.init(rawValue:)) ?? .home
    @State private var browser = DiscoveryBrowser(repository: ShellView.repository, location: devicePosition())
    @State private var showsMap = false
    @State private var browsePath = NavigationPath()
    @State private var accountPath = NavigationPath()
    /// What a link or notification opened on the Account tab. It waits there for at most one sign-in.
    @State private var opened: Arrival?
    @State private var visits = 0

    var body: some View {
        VStack(spacing: 0) {
            ServiceNotice()
            TabView(selection: $page) {
                noticing { HomeView(repository: Self.repository, browse: browse, open: open) }
                    .tabItem { Label("home.tab", systemImage: "house") }
                    .tag(Page.home)
                noticing {
                    BrowseView(browser: browser, path: $browsePath, showsMap: $showsMap, repository: Self.repository,
                               resources: Self.resources)
                }
                .tabItem { Label("shell.browse", systemImage: "map") }
                .tag(Page.browse)
                // A sign-in or sign-out gives the account view another identity. Without a container that stays, the tab
                // bar takes that for another tab and goes back to its first one.
                ZStack { AccountView(path: $accountPath) }
                    .tabItem { Label("account.title", systemImage: "person.crop.circle") }
                    .badge(auth.member?.unread.value ?? 0)
                    .tag(Page.account)
                noticing { SettingsView(language: $language, languages: languages) }
                    .tabItem { Label("shell.settings", systemImage: "gearshape") }
                    .tag(Page.settings)
            }
        }
        .listingEditorHost()
        .ownListingHost()
        .safetyQuestions(.shell)
        .tint(Color("PatchworkAccent"))
        .environment(\.locale, locale)
        // What one person opened is not left for the next.
        .onChange(of: auth.member.map(ObjectIdentifier.init)) { old, _ in personChanged(left: old != nil) }
        .onChange(of: arrivals.next, initial: true) { arrive() }
        .task(id: signedIn) {
            guard let member else { return }
            await member.unread.load(NotificationsAPI(api: member.api))
            await registerPhone()
        }
        // Apple sent another token.
        .onChange(of: push.renewals) { Task { await registerPhone() } }
        // A notification came in while the app was open.
        .onChange(of: push.arrivals) { countUnread() }
        .onChange(of: scenePhase) { _, phase in if phase == .active { countUnread() } }
    }

    /// A tab with the notice about the policies above it. The Account tab asks for the consent itself. The notice is
    /// not above the whole tab view, because that would then change its size while it changes tabs. The new tab
    /// keeps the old size on iOS 26, and what is below its edge shows but takes no taps.
    private func noticing(@ViewBuilder _ content: () -> some View) -> some View {
        VStack(spacing: 0) {
            ConsentNotice { page = .account }
            content()
        }
    }

    private var locale: Locale { AppLanguage.locale(for: language, available: languages, device: device) }
    private var member: Member? { auth.state.phase == .ready ? auth.member : nil }
    private var signedIn: ObjectIdentifier? { member.map(ObjectIdentifier.init) }

    private func countUnread() {
        guard let member else { return }
        Task { await member.unread.load(NotificationsAPI(api: member.api)) }
    }

    /// Does nothing unless this member turned notifications on. The screen for them says when it did not work.
    private func registerPhone() async {
        guard let member else { return }
        try? await push.register(member.did, NotificationsAPI(api: member.api))
    }

    /// Opens the screen a link or notification asks for. When something typed could be lost, the person is asked first.
    private func arrive() {
        guard arrivals.next != nil else { return }
        if !arrivals.agreed, OpenWriting.any {
            LeaveQuestion.ask(locale, open: {
                // A question about a report belongs to the member, not to a screen.
                auth.safety?.close()
                arrivals.agree()
                reopen()
            }, stay: { _ = arrivals.take() })
            return
        }
        guard let arrival = arrivals.take() else { return }
        switch arrival.publicTarget {
        case .listing(let uri)?: browsePath = NavigationPath([LinkedResource(uri: uri, dataset: .all)])
        case .request(let uri)?: browsePath = NavigationPath([LinkedPost(uri: uri)])
        default: return openForMember(arrival)
        }
        page = .browse
    }

    /// Without a session the Account tab asks for the sign-in there, and the member then lands on the screen.
    private func openForMember(_ arrival: Arrival) {
        let arrival = Arrival(what: arrival.what, did: arrival.did ?? auth.member?.did)
        opened = arrival
        visits += 1
        accountPath = NavigationPath([MemberPage.arrival(arrival, visit: visits)])
        page = .account
    }

    private func personChanged(left: Bool) {
        let waiting = opened
        opened = nil
        if left {
            // The session can end just when the tap brings the app back. Then the same person still gets there.
            let ended = auth.member == nil && auth.state.code == "SESSION_EXPIRED" && accountPath.count == 1
            accountPath = NavigationPath()
            if ended, let waiting { openForMember(waiting) }
        } else if let waiting, let member = auth.member, !waiting.isFor(member.did) {
            accountPath = NavigationPath()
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
