import SwiftUI

@main
struct PatchworkApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @State private var auth = NativeAuth(
        http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL), store: KeychainSessionStore(),
        browser: WebSignInBrowser(), bundleIdentifier: Bundle.main.bundleIdentifier ?? "",
        data: [PostDraftStore.onThisPhone, AccountExportFile.onThisPhone, SavedListings(cache: .onThisPhone)])
    @State private var corrections = CorrectionsKeeper(http: PrivateHTTP(baseURL: AppConfiguration.current.apiBaseURL))
    @State private var left = false

    var body: some Scene {
        WindowGroup {
            ShellView()
                .environment(auth)
                .environment(corrections)
                // A member's reports leave memory as soon as they sign out.
                .onChange(of: auth.member.map(ObjectIdentifier.init)) { corrections.keep(auth.member) }
                .task {
                    // What an app that stopped while sharing left behind.
                    AccountExportFile.onThisPhone.remove()
                    PostDraftStore.onThisPhone.removeExpired()
                    await auth.restore()
                }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { left = true }
            if phase == .active, left {
                left = false
                PostDraftStore.onThisPhone.removeExpired()
                Task { await auth.recheck() }
            }
        }
    }
}
