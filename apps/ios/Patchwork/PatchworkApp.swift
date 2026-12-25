import SwiftUI

@main
struct PatchworkApp: App {
    @UIApplicationDelegateAdaptor private var app: AppDelegate
    @Environment(\.scenePhase) private var scenePhase
    @State private var auth = NativeAuth(
        http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL), store: PatchworkApp.sessions,
        browser: WebSignInBrowser(), bundleIdentifier: Bundle.main.bundleIdentifier ?? "",
        data: [PostDraftStore.onThisPhone, AccountExportFile.onThisPhone, SavedListings(cache: .onThisPhone),
               PushInstallation.onThisPhone])
    @State private var corrections = CorrectionsKeeper(http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL))
    @State private var service = ServiceMonitor(http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL))
    @State private var left = false
    /// Goes up to close everything that is open and start with fresh screens.
    @State private var shell = 0

    var body: some Scene {
        WindowGroup {
            ZStack { ShellView { shell += 1 }.id(shell) }
                .environment(auth)
                .environment(corrections)
                .environment(service)
                .environment(Arrivals.onThisPhone)
                .environment(PushInstallation.onThisPhone)
                .onOpenURL(perform: open)
                // A member's reports leave memory as soon as they sign out.
                .onChange(of: auth.member.map(ObjectIdentifier.init)) { corrections.keep(auth.member) }
                .task {
                    if let link = AppConfiguration.current.testLink { open(link) }
                    // What an app that stopped while sharing left behind.
                    AccountExportFile.onThisPhone.remove()
                    PostDraftStore.onThisPhone.removeExpired()
                    PickerCopies.delete()
                    // A photo that was in memory when the app stopped is gone, and the person is told.
                    CameraNote.onThisPhone.launched()
                    await auth.restore()
                }
                .task { await service.check() }
                // A refused change may be the first sign of a pause.
                .onChange(of: auth.pauses) { Task { await service.check() } }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { left = true }
            if phase == .active, left {
                left = false
                PostDraftStore.onThisPhone.removeExpired()
                Task { await auth.recheck() }
                Task { await service.check() }
            }
        }
    }

    /// A link of the website. What is no screen of the app goes on to the browser. iOS does not send it back here then.
    private func open(_ url: URL) {
        let origin = AppConfiguration.current.webOrigin
        if let page = Arrivals.onThisPhone.opened(url, on: origin, member: auth.member?.did) {
            UIApplication.shared.open(page)
        }
    }

    /// Interface tests start a development build with a member signed in. Nothing is stored then, and other builds
    /// do not have this.
    private static var sessions: SessionStore {
        #if DEBUG
        if let token = UserDefaults.standard.string(forKey: "PatchworkSession") {
            // The app refuses a session that the server says ends at another time.
            let end = Date(timeIntervalSince1970: UserDefaults.standard.double(forKey: "PatchworkSessionEnd"))
            return SessionInMemory(NativeSession(token: token, expiresAt: end,
                                                 apiBase: AppConfiguration.current.apiBaseURL.absoluteString))
        }
        #endif
        return KeychainSessionStore()
    }
}

#if DEBUG
private final class SessionInMemory: SessionStore {
    private var session: NativeSession?

    init(_ session: NativeSession) { self.session = session }

    func read() -> NativeSession? { session }
    func write(_ session: NativeSession) { self.session = session }
    func clear() { session = nil }
}
#endif
