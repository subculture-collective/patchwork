import SwiftUI

struct ShellView: View {
    @AppStorage(AppLanguage.storageKey) private var language = AppLanguage.system
    @Environment(\.locale) private var device
    private let languages = AppLanguage.available(in: Bundle.main.localizations)

    var body: some View {
        TabView {
            BrowseView()
                .tabItem { Label("shell.browse", systemImage: "map") }
            // A sign-in or sign-out gives the account view another identity. Without a container that stays, the tab
            // bar takes that for another tab and goes back to its first one.
            ZStack { AccountView() }
                .tabItem { Label("account.title", systemImage: "person.crop.circle") }
            SettingsView(language: $language, languages: languages)
                .tabItem { Label("shell.settings", systemImage: "gearshape") }
        }
        .tint(Color("PatchworkAccent"))
        .environment(\.locale, AppLanguage.locale(for: language, available: languages, device: device))
    }
}
